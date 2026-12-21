package com.ecommerce.seckill.service;

import com.ecommerce.common.BusinessException;
import com.ecommerce.common.ResultCode;
import com.ecommerce.seckill.config.SeckillRedisScripts;
import com.ecommerce.seckill.dto.SeckillRequest;
import com.ecommerce.seckill.dto.SeckillResponse;
import com.ecommerce.seckill.entity.SeckillActivity;
import com.ecommerce.seckill.entity.SeckillOutbox;
import com.ecommerce.seckill.entity.SeckillProduct;
import com.ecommerce.seckill.feign.ProductFeignClient;
import com.ecommerce.seckill.mapper.SeckillActivityMapper;
import com.ecommerce.seckill.mapper.SeckillOrderMapper;
import com.ecommerce.seckill.mapper.SeckillOutboxMapper;
import com.ecommerce.seckill.mapper.SeckillProductMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 秒杀核心服务
 *
 * 架构流程：
 * 请求 → Sentinel 限流 → 验证活动时间/用户限购
 *     → Redis Lua 原子扣库存 → Redisson 防重复 → MQ 异步下单
 *     → 返回"排队中"
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SeckillService {

    /**
     * 用 StringRedisTemplate（String 序列化）：Lua 脚本与预热库存的 key/value 都必须是明文可被 tonumber 解析。
     * 若用 Redisson 默认 codec 的 RedisTemplate，ARGS 会被序列化导致 Lua tonumber 拿到 nil。
     */
    private final StringRedisTemplate redisTemplate;
    private final RedissonClient redissonClient;
    private final RocketMQTemplate rocketMQTemplate;
    private final SeckillActivityMapper activityMapper;
    private final SeckillProductMapper productMapper;
    private final SeckillOrderMapper orderMapper;
    private final ProductFeignClient productFeignClient;
    private final com.ecommerce.seckill.config.SeckillConfigCache configCache;
    private final SeckillOutboxMapper outboxMapper;

    /** 是否走本地消息表（Outbox）异步投递；false 时退回原来的同步 syncSend */
    @Value("${seckill.outbox.enabled:true}")
    private boolean outboxEnabled = true;

    /** Lua 脚本缓存 */
    private DefaultRedisScript<Long> stockLuaScript;

    /** 库存缓存前缀 */
    private static final String STOCK_PREFIX = "seckill:stock:";
    /** 用户限购前缀（Lua KEYS[2]，唯一的 Redis 限购事实源，支持 limit_per_user >= 1） */
    private static final String LIMIT_PREFIX = "seckill:limit:";
    /** 分布式锁前缀 */
    private static final String LOCK_PREFIX = "seckill:lock:";

    /** 是否启用每用户分布式锁（限购已由 Lua KEYS[2] 原子保证，可用 -Dseckill.lock.enabled=false 关闭做压测对比） */
    @Value("${seckill.lock.enabled:true}")
    private boolean lockEnabled = true;

    @PostConstruct
    public void init() {
        stockLuaScript = loadStockLuaScript();
    }

    private DefaultRedisScript<Long> stockLuaScript() {
        if (stockLuaScript == null) {
            stockLuaScript = loadStockLuaScript();
        }
        return stockLuaScript;
    }

    private DefaultRedisScript<Long> loadStockLuaScript() {
        DefaultRedisScript<Long> script = new DefaultRedisScript<>();
        script.setLocation(new ClassPathResource("lua/seckill_stock.lua"));
        script.setResultType(Long.class);
        return script;
    }

    // ==================== 库存预热 ====================

    /**
     * 活动开始前，将秒杀库存从 DB 加载到 Redis
     */
    public void warmUpStock(Long activityId) {
        SeckillActivity activity = activityMapper.selectById(activityId);
        if (activity == null) {
            throw new BusinessException(400, "活动不存在");
        }

        // 计算活动剩余时长（用于 Redis key 过期）
        long expireSec = java.time.Duration.between(LocalDateTime.now(), activity.getEndTime()).getSeconds();
        if (expireSec <= 0) {
            // 已结束的活动不允许再预热：否则会把库存重置成剩余值，配合仍可访问的下单接口造成超卖
            throw new BusinessException(ResultCode.SECKILL_ENDED);
        }

        List<SeckillProduct> products = productMapper.findByActivityId(activityId);
        for (SeckillProduct p : products) {
            String stockKey = STOCK_PREFIX + activityId + ":" + p.getSkuId();
            // 用「配置库存 - 已落单已售 - Outbox 在途消息数」计算剩余库存：
            // 活动进行中重复预热时，Outbox 中尚未消费落库的在途占位也必须扣除，防止超卖
            int sold = orderMapper.countByActivityAndSku(activityId, p.getSkuId());
            int inFlight = outboxMapper.countInFlightByActivityAndSku(activityId, p.getSkuId());
            int remaining = Math.max(0, p.getSeckillStock() - sold - inFlight);
            redisTemplate.opsForValue().set(stockKey, String.valueOf(remaining), expireSec, TimeUnit.SECONDS);
            log.info("秒杀库存预热: key={}, configured={}, sold={}, inFlight={}, remaining={}, ttl={}s",
                    stockKey, p.getSeckillStock(), sold, inFlight, remaining, expireSec);
        }
        // 预热读完 DB 的最新配置，让进程内缓存立即失效，避免继续用旧的活动时间/价格
        configCache.invalidateAll();
    }

    // ==================== 秒杀核心 ====================

    /**
     * 秒杀请求入口
     */
    public SeckillResponse seckill(Long userId, SeckillRequest request) {
        Long activityId = request.getActivityId();
        Long skuId = request.getSkuId();

        // 1. 校验活动有效性（走进程内缓存，3 秒 TTL；warm-up 会主动失效）
        SeckillActivity activity = configCache.getActivity(activityId, activityMapper::selectById);
        if (activity == null || activity.getStatus() != 1) {
            throw new BusinessException(ResultCode.SECKILL_NOT_START);
        }
        LocalDateTime now = LocalDateTime.now();
        if (now.isBefore(activity.getStartTime())) {
            throw new BusinessException(ResultCode.SECKILL_NOT_START);
        }
        if (now.isAfter(activity.getEndTime())) {
            throw new BusinessException(ResultCode.SECKILL_ENDED);
        }

        // 2. 获取秒杀商品配置（走进程内缓存）
        SeckillProduct seckillProduct = configCache.getProduct(activityId, skuId, () ->
                productMapper.selectOne(
                        new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<SeckillProduct>()
                                .eq(SeckillProduct::getActivityId, activityId)
                                .eq(SeckillProduct::getSkuId, skuId)));
        if (seckillProduct == null) {
            throw new BusinessException(ResultCode.PRODUCT_NOT_FOUND);
        }

        // 3. 分布式锁：防止同一个用户重复提交（key 粒度 = 用户 + 活动 + SKU）
        // 注意 lockKey 前缀必须与 orderedKey 不同，否则锁 key 会被下面的 hasKey 误判为已下单
        // 每请求一次 tryLock + 一次 unlock = 至少两次 Redis 往返，压测中是仅次于日志的瓶颈；
        // 一人一单其实已由 Lua 的 KEYS[2] 限购 key 原子保证，可用 seckill.lock.enabled=false 关掉做对比。
        String lockKey = LOCK_PREFIX + activityId + ":" + skuId + ":" + userId;
        RLock lock = null;
        if (lockEnabled) {
            lock = redissonClient.getLock(lockKey);
            try {
                if (!lock.tryLock(0, 5, TimeUnit.SECONDS)) {
                    // 没拿到锁说明正在处理，视为重复
                    log.warn("[seckill] REPEAT@tryLock: lockKey={}", lockKey);
                    throw new BusinessException(ResultCode.SECKILL_REPEAT);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("[seckill] REPEAT@Interrupted: lockKey={}", lockKey);
                throw new BusinessException(ResultCode.SECKILL_REPEAT);
            }
        }

        try {
            // 4. Lua 原子扣库存 + 限购计数（KEYS[2] 作为唯一 Redis 限购事实源，支持 limit_per_user >= 1）
            //    Lua 参数: KEYS[1]=库存key KEYS[2]=限购key ARGV[1]=扣减数量 ARGV[2]=每人限购 ARGV[3]=限购过期秒数
            String stockKey = STOCK_PREFIX + activityId + ":" + skuId;
            String limitKey = LIMIT_PREFIX + activityId + ":" + skuId + ":" + userId;
            long expireSec = Math.max(1,
                    java.time.Duration.between(now, activity.getEndTime()).getSeconds());

            Long result = redisTemplate.execute(stockLuaScript(),
                    Arrays.asList(stockKey, limitKey),
                    "1",  // ARGV[1] 扣减数量
                    String.valueOf(seckillProduct.getLimitPerUser()),  // ARGV[2] 每人限购
                    String.valueOf(expireSec));  // ARGV[3] 过期时间

            if (result == null || result <= 0) {
                if (result != null && result == -1) {
                    log.warn("[seckill] REPEAT@luaLimit: limitKey={}, stockKey={}", limitKey, stockKey);
                    throw new BusinessException(ResultCode.SECKILL_REPEAT);
                }
                log.warn("[seckill] STOCK_EMPTY@lua: result={}, stockKey={}", result, stockKey);
                throw new BusinessException(ResultCode.SECKILL_STOCK_EMPTY);
            }

            // 5. 异步建单：写本地消息表（Outbox），由 SeckillOutboxPublisher 异步投递 MQ。
            //    请求线程不再等 MQ 回执；写库或同步发送失败都会原子回补 Redis 库存与限购计数。
            String msgBody = activityId + ":" + skuId + ":" + userId + ":" + seckillProduct.getSeckillPrice();
            if (outboxEnabled) {
                try {
                    SeckillOutbox outbox = new SeckillOutbox();
                    outbox.setActivityId(activityId);
                    outbox.setSkuId(skuId);
                    outbox.setUserId(userId);
                    outbox.setPayload(msgBody);
                    outbox.setStatus(SeckillOutbox.PENDING);
                    outbox.setRetryCount(0);
                    outbox.setCreatedAt(LocalDateTime.now());
                    outbox.setUpdatedAt(LocalDateTime.now());
                    outboxMapper.insert(outbox);
                } catch (Exception e) {
                    // 本地消息都没写进去：撤销 Redis 侧的扣减与限购计数，让用户还能重试
                    compensateRedis(stockKey, limitKey);
                    log.error("[seckill] 写本地消息表失败, 已回补库存: userId={}, activityId={}, skuId={}",
                            userId, activityId, skuId, e);
                    throw new BusinessException(ResultCode.FAILED);
                }
            } else {
                try {
                    rocketMQTemplate.syncSend("seckill-order-topic",
                            MessageBuilder.withPayload(msgBody).build());
                } catch (Exception e) {
                    compensateRedis(stockKey, limitKey);
                    log.error("[seckill] 同步发送 MQ 失败, 已回补库存: userId={}, activityId={}, skuId={}",
                            userId, activityId, skuId, e);
                    throw new BusinessException(ResultCode.FAILED);
                }
            }

            // 返回排队成功
            return SeckillResponse.builder()
                    .code(SeckillResponse.QUEUED)
                    .msg("正在排队，请稍后查看订单结果")
                    .build();

        } finally {
            if (lock != null && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    /**
     * Redis 侧原子回滚：仅当 stock key 仍存在时 +1，并按次扣回限购计数，
     * 保证「扣了库存但没建单」不会把用户卡死，也不会在活动过期后残留无 TTL 的僵尸 key。
     */
    private void compensateRedis(String stockKey, String limitKey) {
        try {
            redisTemplate.execute(SeckillRedisScripts.RESTORE_STOCK_SCRIPT,
                    Collections.singletonList(stockKey), "1");
            redisTemplate.execute(SeckillRedisScripts.ROLLBACK_LIMIT_SCRIPT,
                    Collections.singletonList(limitKey), "1");
        } catch (Exception e) {
            log.error("[seckill] Redis 回补失败，需人工核对: stockKey={}", stockKey, e);
        }
    }

    // ==================== 查询秒杀活动 ====================
    public List<SeckillActivity> getActiveActivities() {
        return activityMapper.findActiveActivities(LocalDateTime.now());
    }

    public List<SeckillProduct> getActivityProducts(Long activityId) {
        return productMapper.findByActivityId(activityId);
    }

    /**
     * 查询秒杀库存（Redis + DB 兜底）
     */
    public int getStock(Long activityId, Long skuId) {
        String key = STOCK_PREFIX + activityId + ":" + skuId;
        String val = redisTemplate.opsForValue().get(key);
        if (val != null) {
            try {
                return Integer.parseInt(val);
            } catch (NumberFormatException ignore) {
                // 值异常按无缓存处理，走 DB 兜底
            }
        }
        // Redis 无数据则查 DB：返回「配置库存 - 已售」，而不是配置库存本身，
        // 否则 key 过期后接口会一直显示还有货
        SeckillProduct product = productMapper.selectOne(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<SeckillProduct>()
                        .eq(SeckillProduct::getActivityId, activityId)
                        .eq(SeckillProduct::getSkuId, skuId));
        if (product == null) {
            return 0;
        }
        int sold = orderMapper.countByActivityAndSku(activityId, skuId);
        int inFlight = outboxMapper.countInFlightByActivityAndSku(activityId, skuId);
        return Math.max(0, product.getSeckillStock() - sold - inFlight);
    }
}
