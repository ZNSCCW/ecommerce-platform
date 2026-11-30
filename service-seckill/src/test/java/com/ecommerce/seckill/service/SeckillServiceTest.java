package com.ecommerce.seckill.service;

import com.ecommerce.seckill.config.SeckillConfigCache;
import com.ecommerce.seckill.entity.SeckillActivity;
import com.ecommerce.seckill.entity.SeckillProduct;
import com.ecommerce.seckill.feign.ProductFeignClient;
import com.ecommerce.seckill.mapper.SeckillActivityMapper;
import com.ecommerce.seckill.mapper.SeckillOrderMapper;
import com.ecommerce.seckill.mapper.SeckillOutboxMapper;
import com.ecommerce.seckill.mapper.SeckillProductMapper;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link SeckillService} 单元测试（纯 Mockito，不加载 Spring、不连 Redis/MySQL/MQ）。
 *
 * <p>注意：{@code @Value} 字段和 {@code @PostConstruct}（Lua 脚本）不会被 {@code @InjectMocks} 触发，
 * 因此这里只覆盖不依赖 Lua 的库存预热与库存查询路径。
 */
@ExtendWith(MockitoExtension.class)
class SeckillServiceTest {

    private static final Long ACTIVITY_ID = 1L;
    private static final Long SKU_ID = 10L;
    private static final String STOCK_KEY = "seckill:stock:1:10";

    /** 构造参数顺序：redisTemplate, redissonClient, rocketMQTemplate, activityMapper, productMapper,
     *  orderMapper, productFeignClient, configCache, outboxMapper */
    @Mock
    private StringRedisTemplate redisTemplate;
    @Mock
    private RedissonClient redissonClient;
    @Mock
    private RocketMQTemplate rocketMQTemplate;
    @Mock
    private SeckillActivityMapper activityMapper;
    @Mock
    private SeckillProductMapper productMapper;
    @Mock
    private SeckillOrderMapper orderMapper;
    @Mock
    private ProductFeignClient productFeignClient;
    @Mock
    private SeckillConfigCache configCache;
    @Mock
    private SeckillOutboxMapper outboxMapper;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @InjectMocks
    private SeckillService seckillService;

    // ==================== warmUpStock ====================

    @Test
    void warmUpStockShouldWriteConfiguredMinusSoldToRedis() {
        when(activityMapper.selectById(ACTIVITY_ID)).thenReturn(activity(LocalDateTime.now().plusHours(1)));
        when(productMapper.findByActivityId(ACTIVITY_ID)).thenReturn(List.of(product(100)));
        when(orderMapper.countByActivityAndSku(ACTIVITY_ID, SKU_ID)).thenReturn(30);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        seckillService.warmUpStock(ACTIVITY_ID);

        // 100 - 30 = 70，key 形如 seckill:stock:{activityId}:{skuId}，TTL 按活动剩余时长
        verify(valueOperations).set(eq(STOCK_KEY), eq("70"), anyLong(), eq(TimeUnit.SECONDS));
        // 预热读完 DB 最新配置后必须让进程内缓存失效
        verify(configCache).invalidateAll();
    }

    @Test
    void warmUpStockShouldWriteZeroWhenOversold() {
        // 已售 120 > 配置 100：不能把负数写进 Redis，否则 Lua 的 tonumber 后判断会出错
        when(activityMapper.selectById(ACTIVITY_ID)).thenReturn(activity(LocalDateTime.now().plusHours(1)));
        when(productMapper.findByActivityId(ACTIVITY_ID)).thenReturn(List.of(product(100)));
        when(orderMapper.countByActivityAndSku(ACTIVITY_ID, SKU_ID)).thenReturn(120);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        seckillService.warmUpStock(ACTIVITY_ID);

        verify(valueOperations).set(eq(STOCK_KEY), eq("0"), anyLong(), eq(TimeUnit.SECONDS));
        verify(configCache).invalidateAll();
    }

    // ==================== getStock ====================

    @Test
    void getStockShouldReturnRedisValueWithoutTouchingDb() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(STOCK_KEY)).thenReturn("7");

        assertThat(seckillService.getStock(ACTIVITY_ID, SKU_ID)).isEqualTo(7);

        // 命中 Redis 时不查 DB
        verifyNoInteractions(productMapper);
        verifyNoInteractions(orderMapper);
    }

    @Test
    void getStockShouldFallBackToDbWhenRedisMiss() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(STOCK_KEY)).thenReturn(null);
        when(productMapper.selectOne(any())).thenReturn(product(100));
        when(orderMapper.countByActivityAndSku(ACTIVITY_ID, SKU_ID)).thenReturn(40);

        // DB 兜底同样返回「配置库存 - 已售」= 100 - 40
        assertThat(seckillService.getStock(ACTIVITY_ID, SKU_ID)).isEqualTo(60);
    }

    @Test
    void getStockShouldReturnZeroWhenProductNotFound() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(STOCK_KEY)).thenReturn(null);
        when(productMapper.selectOne(any())).thenReturn(null);

        assertThat(seckillService.getStock(ACTIVITY_ID, SKU_ID)).isZero();

        // 商品不存在时不必再统计已售
        verifyNoInteractions(orderMapper);
    }

    // ==================== 测试数据 ====================

    private SeckillActivity activity(LocalDateTime endTime) {
        SeckillActivity activity = new SeckillActivity();
        activity.setId(ACTIVITY_ID);
        activity.setStatus(1);
        activity.setStartTime(LocalDateTime.now().minusMinutes(1));
        activity.setEndTime(endTime);
        return activity;
    }

    private SeckillProduct product(int seckillStock) {
        SeckillProduct product = new SeckillProduct();
        product.setActivityId(ACTIVITY_ID);
        product.setSkuId(SKU_ID);
        product.setSeckillStock(seckillStock);
        product.setLimitPerUser(1);
        product.setSeckillPrice(new BigDecimal("9.90"));
        return product;
    }
}
