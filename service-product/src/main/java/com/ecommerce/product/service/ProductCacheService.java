package com.ecommerce.product.service;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.json.JSONUtil;
import com.ecommerce.common.BusinessException;
import com.ecommerce.common.ResultCode;
import com.ecommerce.product.dto.SpuVO;
import com.ecommerce.product.entity.Spu;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.stereotype.Service;

import java.util.concurrent.TimeUnit;

/**
 * 商品缓存服务 - Cache Aside + 防击穿/穿透/雪崩
 */
@Service
public class ProductCacheService {

    /**
     * 缓存查询三态结果：必须显式区分「命中空值缓存」与「缓存未命中」，
     * 否则命中空值标记返回 Java null 会继续加分布式锁并回源查库，防穿透失效。
     */
    public record CacheResult(boolean nullMarker, SpuVO value) {
        public static CacheResult hit(SpuVO value) {
            return new CacheResult(false, value);
        }

        public static CacheResult nullHit() {
            return new CacheResult(true, null);
        }

        public static CacheResult miss() {
            return new CacheResult(false, null);
        }

        public boolean isHit() {
            return !nullMarker && value != null;
        }

        public boolean isNullHit() {
            return nullMarker;
        }

        public boolean isMiss() {
            return !nullMarker && value == null;
        }
    }

    private final RedisTemplate<String, Object> redisTemplate;
    private final RedissonClient redissonClient;
    private final ProductService productService;

    public ProductCacheService(RedisTemplate<String, Object> redisTemplate,
                               RedissonClient redissonClient,
                               @Lazy ProductService productService) {
        this.redisTemplate = redisTemplate;
        this.redissonClient = redissonClient;
        this.productService = productService;
    }

    private static final String CACHE_PREFIX = "product:spu:";
    private static final String LOCK_PREFIX = "lock:product:spu:";

    /** 缓存过期时间基数（秒），加随机偏移防雪崩 */
    private static final long CACHE_TTL_BASE = 3600; // 1小时

    /**
     * 从缓存查询 SPU 详情（区分命中 / 空值命中 / 未命中）
     */
    public CacheResult lookupSpuCache(Long spuId) {
        String key = CACHE_PREFIX + spuId;
        Object val = redisTemplate.opsForValue().get(key);
        if (val == null) {
            return CacheResult.miss();
        }
        // 空值标记（防穿透）：直接返回 nullHit，不再加锁回源查库
        if ("null".equals(val)) {
            return CacheResult.nullHit();
        }
        // 类型安全转换，防止其他模块写入非 SpuVO 数据导致 ClassCastException
        if (val instanceof SpuVO spuVO) {
            return CacheResult.hit(spuVO);
        }
        // Jackson2JsonRedisSerializer<Object> 反序列化不带类型信息：
        // 写进去是 JSON，读出来可能是 String 或 LinkedHashMap。
        try {
            if (val instanceof String str) {
                return CacheResult.hit(JSONUtil.toBean(str, SpuVO.class));
            }
            if (val instanceof java.util.Map<?, ?> map) {
                return CacheResult.hit(BeanUtil.toBean(map, SpuVO.class));
            }
        } catch (Exception e) {
            redisTemplate.delete(key);
            return CacheResult.miss();
        }
        // 其他无法识别的脏数据 → 清除
        redisTemplate.delete(key);
        return CacheResult.miss();
    }

    /**
     * 兼容方法：直接返回缓存中的 SpuVO（空值或未命中返回 null）
     */
    public SpuVO getSpuCache(Long spuId) {
        return lookupSpuCache(spuId).value();
    }

    /**
     * 设置缓存（含随机过期时间防雪崩）
     */
    public void setSpuCache(Long spuId, SpuVO spuVO) {
        String key = CACHE_PREFIX + spuId;
        // 基础 TTL + 随机 0~300 秒，防止大量缓存同时过期
        long ttl = CACHE_TTL_BASE + (long) (Math.random() * 300);
        redisTemplate.opsForValue().set(key, spuVO, ttl, TimeUnit.SECONDS);
    }

    /**
     * 双重检测 + 分布式锁，防缓存击穿
     * 调用方先 lookupSpuCache，未命中时调此方法
     */
    public CacheResult loadWithLock(Long spuId) {
        String lockKey = LOCK_PREFIX + spuId;
        RLock lock = redissonClient.getLock(lockKey);
        try {
            // 尝试加锁，最多等待 3 秒，锁 10 秒自动释放
            if (lock.tryLock(3, 10, TimeUnit.SECONDS)) {
                try {
                    // 双重检测：拿到锁后再次检查缓存（命中数据或命中空值都直接返回）
                    CacheResult cached = lookupSpuCache(spuId);
                    if (!cached.isMiss()) {
                        return cached;
                    }
                    // 查数据库构建缓存
                    Spu spu = productService.getSpuDetailInternal(spuId);
                    if (spu == null) {
                        setNullCache(spuId);
                        return CacheResult.nullHit();
                    }
                    // 下架商品不能写入正常缓存，防止穿透返回已下架商品
                    if (Integer.valueOf(0).equals(spu.getStatus())) {
                        throw new BusinessException(ResultCode.PRODUCT_SOLD_OUT);
                    }
                    SpuVO vo = productService.buildSpuVO(spu);
                    setSpuCache(spuId, vo);
                    return CacheResult.hit(vo);
                } finally {
                    if (lock.isHeldByCurrentThread()) {
                        lock.unlock();
                    }
                }
            } else {
                // 没拿到锁 → 自旋等待（最多 5 次，每次 100ms）
                for (int i = 0; i < 5; i++) {
                    Thread.sleep(100);
                    CacheResult cached = lookupSpuCache(spuId);
                    if (!cached.isMiss()) {
                        return cached;
                    }
                }
                // 自旋超时后降级由调用方直查 DB
                return CacheResult.miss();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return CacheResult.miss();
        }
    }

    /**
     * 清除缓存
     */
    public void evictSpuCache(Long spuId) {
        redisTemplate.delete(CACHE_PREFIX + spuId);
    }

    /**
     * 设置空值缓存防穿透（TTL 较短，60秒）
     */
    public void setNullCache(Long spuId) {
        String key = CACHE_PREFIX + spuId;
        redisTemplate.opsForValue().set(key, "null", 60, TimeUnit.SECONDS);
    }
}
