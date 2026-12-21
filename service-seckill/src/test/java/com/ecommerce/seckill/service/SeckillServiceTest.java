package com.ecommerce.seckill.service;

import com.ecommerce.common.BusinessException;
import com.ecommerce.common.ResultCode;
import com.ecommerce.seckill.config.SeckillConfigCache;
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
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.messaging.Message;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link SeckillService} 单元测试（纯 Mockito，不加载 Spring、不连 Redis/MySQL/MQ）。
 *
 * <p>覆盖：库存预热扣除 Outbox 在途消息、库存查询兜底、以及 {@code seckill()} 核心流程
 * （活动校验、移除 orderedKey 恢复 limit_per_user &gt; 1、Lua 限购/售罄拦截、
 * Outbox 写库失败与同步发 MQ 失败时的原子 Lua 回补）。
 */
@ExtendWith(MockitoExtension.class)
class SeckillServiceTest {

    private static final Long ACTIVITY_ID = 1L;
    private static final Long SKU_ID = 10L;
    private static final Long USER_ID = 9001L;
    private static final String STOCK_KEY = "seckill:stock:1:10";
    private static final String LIMIT_KEY = "seckill:limit:1:10:9001";
    private static final String LOCK_KEY = "seckill:lock:1:10:9001";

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
    @Mock
    private RLock rLock;

    @InjectMocks
    private SeckillService seckillService;

    // ==================== warmUpStock ====================

    @Test
    void warmUpStockShouldWriteConfiguredMinusSoldToRedis() {
        when(activityMapper.selectById(ACTIVITY_ID)).thenReturn(activity(LocalDateTime.now().plusHours(1)));
        when(productMapper.findByActivityId(ACTIVITY_ID)).thenReturn(List.of(product(100)));
        when(orderMapper.countByActivityAndSku(ACTIVITY_ID, SKU_ID)).thenReturn(30);
        when(outboxMapper.countInFlightByActivityAndSku(ACTIVITY_ID, SKU_ID)).thenReturn(0);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        seckillService.warmUpStock(ACTIVITY_ID);

        verify(valueOperations).set(eq(STOCK_KEY), eq("70"), anyLong(), eq(TimeUnit.SECONDS));
        verify(configCache).invalidateAll();
    }

    @Test
    void warmUpStockShouldSubtractInFlightOutboxMessages() {
        when(activityMapper.selectById(ACTIVITY_ID)).thenReturn(activity(LocalDateTime.now().plusHours(1)));
        when(productMapper.findByActivityId(ACTIVITY_ID)).thenReturn(List.of(product(100)));
        when(orderMapper.countByActivityAndSku(ACTIVITY_ID, SKU_ID)).thenReturn(30);
        when(outboxMapper.countInFlightByActivityAndSku(ACTIVITY_ID, SKU_ID)).thenReturn(15);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        seckillService.warmUpStock(ACTIVITY_ID);

        // 100 - 30(已落单) - 15(Outbox 在途) = 55
        verify(valueOperations).set(eq(STOCK_KEY), eq("55"), anyLong(), eq(TimeUnit.SECONDS));
        verify(configCache).invalidateAll();
    }

    @Test
    void warmUpStockShouldWriteZeroWhenOversold() {
        when(activityMapper.selectById(ACTIVITY_ID)).thenReturn(activity(LocalDateTime.now().plusHours(1)));
        when(productMapper.findByActivityId(ACTIVITY_ID)).thenReturn(List.of(product(100)));
        when(orderMapper.countByActivityAndSku(ACTIVITY_ID, SKU_ID)).thenReturn(120);
        when(outboxMapper.countInFlightByActivityAndSku(ACTIVITY_ID, SKU_ID)).thenReturn(5);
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

        verifyNoInteractions(productMapper);
        verifyNoInteractions(orderMapper);
    }

    @Test
    void getStockShouldFallBackToDbAndSubtractSoldAndInFlight() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(STOCK_KEY)).thenReturn(null);
        when(productMapper.selectOne(any())).thenReturn(product(100));
        when(orderMapper.countByActivityAndSku(ACTIVITY_ID, SKU_ID)).thenReturn(40);
        when(outboxMapper.countInFlightByActivityAndSku(ACTIVITY_ID, SKU_ID)).thenReturn(10);

        // DB 兜底返回「配置库存 - 已售 - Outbox 在途」= 100 - 40 - 10 = 50
        assertThat(seckillService.getStock(ACTIVITY_ID, SKU_ID)).isEqualTo(50);
    }

    @Test
    void getStockShouldReturnZeroWhenProductNotFound() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get(STOCK_KEY)).thenReturn(null);
        when(productMapper.selectOne(any())).thenReturn(null);

        assertThat(seckillService.getStock(ACTIVITY_ID, SKU_ID)).isZero();

        verifyNoInteractions(orderMapper);
    }

    // ==================== seckill() 核心流程 ====================

    @Test
    @SuppressWarnings("unchecked")
    void seckill_successWithOutboxEnabled_usesLuaLimitOnlyWithoutOrderedKey() throws Exception {
        stubActiveSeckill(product(100, 3));
        when(redisTemplate.execute(any(RedisScript.class), eq(List.of(STOCK_KEY, LIMIT_KEY)),
                eq("1"), eq("3"), anyString())).thenReturn(1L);

        SeckillResponse resp = seckillService.seckill(USER_ID, seckillRequest(ACTIVITY_ID, SKU_ID));

        assertThat(resp.getCode()).isEqualTo(SeckillResponse.QUEUED);
        // 确认不再检查或写入多余的 seckill:ordered:* key
        verify(redisTemplate, never()).hasKey(anyString());
        verify(redisTemplate, never()).opsForValue();

        ArgumentCaptor<SeckillOutbox> captor = ArgumentCaptor.forClass(SeckillOutbox.class);
        verify(outboxMapper).insert(captor.capture());
        assertThat(captor.getValue().getPayload()).isEqualTo("1:10:9001:9.90");
        assertThat(captor.getValue().getStatus()).isEqualTo(SeckillOutbox.PENDING);
        verify(rLock).unlock();
    }

    @Test
    @SuppressWarnings("unchecked")
    void seckill_supportsLimitPerUserGreaterThanOne() throws Exception {
        stubActiveSeckill(product(100, 2));
        when(redisTemplate.execute(any(RedisScript.class), eq(List.of(STOCK_KEY, LIMIT_KEY)),
                eq("1"), eq("2"), anyString())).thenReturn(1L, 1L, -1L);

        // limit_per_user=2：前两次均可进入排队，第三次才由 Lua KEYS[2] 返回 -1 拦截
        assertThat(seckillService.seckill(USER_ID, seckillRequest(ACTIVITY_ID, SKU_ID)).getCode())
                .isEqualTo(SeckillResponse.QUEUED);
        assertThat(seckillService.seckill(USER_ID, seckillRequest(ACTIVITY_ID, SKU_ID)).getCode())
                .isEqualTo(SeckillResponse.QUEUED);
        assertThatThrownBy(() -> seckillService.seckill(USER_ID, seckillRequest(ACTIVITY_ID, SKU_ID)))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ResultCode.SECKILL_REPEAT.getCode()));

        verify(outboxMapper, times(2)).insert(any(SeckillOutbox.class));
    }

    @Test
    @SuppressWarnings("unchecked")
    void seckill_whenLuaReturnsZero_throwsStockEmpty4004() throws Exception {
        stubActiveSeckill(product(100, 1));
        when(redisTemplate.execute(any(RedisScript.class), eq(List.of(STOCK_KEY, LIMIT_KEY)),
                eq("1"), eq("1"), anyString())).thenReturn(0L);

        assertThatThrownBy(() -> seckillService.seckill(USER_ID, seckillRequest(ACTIVITY_ID, SKU_ID)))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ResultCode.SECKILL_STOCK_EMPTY.getCode()));

        verify(outboxMapper, never()).insert(any());
        verify(rLock).unlock();
    }

    @Test
    @SuppressWarnings("unchecked")
    void seckill_whenOutboxInsertFails_rollsBackRedisStockAndLimitAtomically() throws Exception {
        stubActiveSeckill(product(100, 1));
        when(redisTemplate.execute(any(RedisScript.class), eq(List.of(STOCK_KEY, LIMIT_KEY)),
                eq("1"), eq("1"), anyString())).thenReturn(1L);
        doThrow(new RuntimeException("mysql down")).when(outboxMapper).insert(any(SeckillOutbox.class));

        assertThatThrownBy(() -> seckillService.seckill(USER_ID, seckillRequest(ACTIVITY_ID, SKU_ID)))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ResultCode.FAILED.getCode()));

        verify(redisTemplate).execute(eq(SeckillRedisScripts.RESTORE_STOCK_SCRIPT), eq(List.of(STOCK_KEY)), eq("1"));
        verify(redisTemplate).execute(eq(SeckillRedisScripts.ROLLBACK_LIMIT_SCRIPT), eq(List.of(LIMIT_KEY)), eq("1"));
        verify(rLock).unlock();
    }

    @Test
    @SuppressWarnings("unchecked")
    void seckill_whenOutboxDisabledAndSyncSendFails_rollsBackRedisStockAndLimitAtomically() throws Exception {
        ReflectionTestUtils.setField(seckillService, "outboxEnabled", false);
        stubActiveSeckill(product(100, 1));
        when(redisTemplate.execute(any(RedisScript.class), eq(List.of(STOCK_KEY, LIMIT_KEY)),
                eq("1"), eq("1"), anyString())).thenReturn(1L);
        doThrow(new RuntimeException("rocketmq down"))
                .when(rocketMQTemplate).syncSend(eq("seckill-order-topic"), any(Message.class));

        assertThatThrownBy(() -> seckillService.seckill(USER_ID, seckillRequest(ACTIVITY_ID, SKU_ID)))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ResultCode.FAILED.getCode()));

        verify(redisTemplate).execute(eq(SeckillRedisScripts.RESTORE_STOCK_SCRIPT), eq(List.of(STOCK_KEY)), eq("1"));
        verify(redisTemplate).execute(eq(SeckillRedisScripts.ROLLBACK_LIMIT_SCRIPT), eq(List.of(LIMIT_KEY)), eq("1"));
        verify(rLock).unlock();
    }

    @Test
    @SuppressWarnings("unchecked")
    void seckill_whenActivityEnded_throwsSeckillEnded4002() {
        SeckillActivity ended = activity(LocalDateTime.now().minusMinutes(1));
        when(configCache.getActivity(eq(ACTIVITY_ID), any(Function.class))).thenReturn(ended);

        assertThatThrownBy(() -> seckillService.seckill(USER_ID, seckillRequest(ACTIVITY_ID, SKU_ID)))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ResultCode.SECKILL_ENDED.getCode()));

        verifyNoInteractions(redissonClient, redisTemplate, outboxMapper);
    }

    // ==================== 测试数据 ====================

    @SuppressWarnings("unchecked")
    private void stubActiveSeckill(SeckillProduct product) throws InterruptedException {
        SeckillActivity active = activity(LocalDateTime.now().plusHours(1));
        when(configCache.getActivity(eq(ACTIVITY_ID), any(Function.class))).thenReturn(active);
        when(configCache.getProduct(eq(ACTIVITY_ID), eq(SKU_ID), any(Supplier.class))).thenReturn(product);
        when(redissonClient.getLock(LOCK_KEY)).thenReturn(rLock);
        when(rLock.tryLock(0, 5, TimeUnit.SECONDS)).thenReturn(true);
        when(rLock.isHeldByCurrentThread()).thenReturn(true);
    }

    private SeckillRequest seckillRequest(Long activityId, Long skuId) {
        SeckillRequest req = new SeckillRequest();
        req.setActivityId(activityId);
        req.setSkuId(skuId);
        return req;
    }

    private SeckillActivity activity(LocalDateTime endTime) {
        SeckillActivity activity = new SeckillActivity();
        activity.setId(ACTIVITY_ID);
        activity.setStatus(1);
        activity.setStartTime(LocalDateTime.now().minusMinutes(1));
        activity.setEndTime(endTime);
        return activity;
    }

    private SeckillProduct product(int seckillStock) {
        return product(seckillStock, 1);
    }

    private SeckillProduct product(int seckillStock, int limitPerUser) {
        SeckillProduct product = new SeckillProduct();
        product.setActivityId(ACTIVITY_ID);
        product.setSkuId(SKU_ID);
        product.setSeckillStock(seckillStock);
        product.setLimitPerUser(limitPerUser);
        product.setSeckillPrice(new BigDecimal("9.90"));
        return product;
    }
}
