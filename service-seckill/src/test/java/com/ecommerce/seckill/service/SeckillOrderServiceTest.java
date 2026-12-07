package com.ecommerce.seckill.service;

import com.ecommerce.common.BusinessException;
import com.ecommerce.seckill.dto.SeckillOrderPayInfoVO;
import com.ecommerce.seckill.entity.SeckillOrder;
import com.ecommerce.seckill.feign.ProductFeignClient;
import com.ecommerce.seckill.mapper.SeckillOrderMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link SeckillOrderService} 单元测试（纯 Mockito，不加载 Spring、不连 MySQL/Redis/Feign）。
 *
 * <p>覆盖支付、取消、退款、扣库存失败补偿与对账兜底五条路径，重点验证：
 * <ul>
 *   <li>条件更新（markXxx）的幂等与「返回 0 后回查状态」的分支；</li>
 *   <li>Redis 回补只在 stock key 仍存在时执行，回补 key 与限购/已购标记的删除；</li>
 *   <li>真实 SKU 库存只有 stock_deducted=1 才回补；扣库存失败补偿恒不回补真实库存。</li>
 * </ul>
 *
 * <p>注意：{@code @Value} 字段 {@code reconcileBatchSize} 不会被 {@code @InjectMocks} 注入，
 * 对账用例里它的值为 0，因此查询方法统一用 {@code anyInt()} 打桩与校验。
 */
@ExtendWith(MockitoExtension.class)
class SeckillOrderServiceTest {

    private static final String ORDER_NO = "S100";
    private static final Long USER_ID = 9001L;
    private static final Long ACTIVITY_ID = 100L;
    private static final Long SKU_ID = 1001L;

    private static final String STOCK_KEY = "seckill:stock:100:1001";
    private static final String ORDERED_KEY = "seckill:ordered:100:1001:9001";
    private static final String LIMIT_KEY = "seckill:limit:100:1001:9001";

    private static final String CANCEL_REASON = "用户取消";

    /** 构造参数顺序：orderMapper, productFeignClient, redisTemplate */
    @Mock
    private SeckillOrderMapper orderMapper;

    @Mock
    private ProductFeignClient productFeignClient;

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @InjectMocks
    private SeckillOrderService seckillOrderService;

    // ==================== getUserOrder ====================

    @Test
    void getUserOrderShouldDelegateToMapper() {
        SeckillOrder existing = order(ORDER_NO, SeckillOrder.PENDING, 1);
        when(orderMapper.findByUserAndActivity(USER_ID, ACTIVITY_ID)).thenReturn(existing);

        assertThat(seckillOrderService.getUserOrder(USER_ID, ACTIVITY_ID)).isSameAs(existing);
    }

    // ==================== getPayInfo ====================

    @Test
    void getPayInfoShouldThrow3001WhenOrderNotFound() {
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(null);

        assertThatThrownBy(() -> seckillOrderService.getPayInfo(ORDER_NO))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(3001));
    }

    @Test
    void getPayInfoShouldMultiplyPriceByQuantityAndPassStatusThrough() {
        SeckillOrder order = order(ORDER_NO, SeckillOrder.PAID, 1);
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order);

        SeckillOrderPayInfoVO payInfo = seckillOrderService.getPayInfo(ORDER_NO);

        assertThat(payInfo.getOrderNo()).isEqualTo(ORDER_NO);
        assertThat(payInfo.getUserId()).isEqualTo(USER_ID);
        // 9.90 × 2 = 19.80，按单价 × 数量重算，不能只透传单价
        assertThat(payInfo.getPayAmount()).isEqualByComparingTo("19.80");
        assertThat(payInfo.getStatus()).isEqualTo(SeckillOrder.PAID);
    }

    // ==================== pay ====================

    @Test
    void payShouldReturnDirectlyWhenConditionalUpdateSucceeds() {
        when(orderMapper.markPaid(ORDER_NO)).thenReturn(1);

        seckillOrderService.pay(ORDER_NO);

        // 条件更新成功说明 0→1 已落库，不必再查订单
        verify(orderMapper, never()).findByOrderNo(anyString());
        verifyNoInteractions(redisTemplate, productFeignClient);
    }

    @Test
    void payShouldBeIdempotentWhenOrderAlreadyPaid() {
        when(orderMapper.markPaid(ORDER_NO)).thenReturn(0);
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.PAID, 1));

        assertThatCode(() -> seckillOrderService.pay(ORDER_NO)).doesNotThrowAnyException();
    }

    @Test
    void payShouldThrow3002WhenOrderCanceled() {
        when(orderMapper.markPaid(ORDER_NO)).thenReturn(0);
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.CANCELED, 0));

        assertThatThrownBy(() -> seckillOrderService.pay(ORDER_NO))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(3002));
    }

    @Test
    void payShouldThrow3002WhenOrderRefunded() {
        when(orderMapper.markPaid(ORDER_NO)).thenReturn(0);
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.REFUNDED, 1));

        assertThatThrownBy(() -> seckillOrderService.pay(ORDER_NO))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(3002));
    }

    @Test
    void payShouldThrow3001WhenOrderNotFound() {
        when(orderMapper.markPaid(ORDER_NO)).thenReturn(0);
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(null);

        assertThatThrownBy(() -> seckillOrderService.pay(ORDER_NO))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(3001));
    }

    // ==================== cancel ====================

    @Test
    void cancelShouldThrow3001WhenOrderNotFound() {
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(null);

        assertThatThrownBy(() -> seckillOrderService.cancel(ORDER_NO, CANCEL_REASON))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(3001));

        verify(orderMapper, never()).markCanceled(anyString(), anyString());
        verifyNoInteractions(redisTemplate, productFeignClient);
    }

    @Test
    void cancelShouldReturnFalseWithoutCompensationWhenStatusIsNotPending() {
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.PAID, 1));

        assertThat(seckillOrderService.cancel(ORDER_NO, CANCEL_REASON)).isFalse();

        // 非待支付不能改状态，更不能回补库存
        verify(orderMapper, never()).markCanceled(anyString(), anyString());
        verifyNoInteractions(redisTemplate, productFeignClient);
    }

    @Test
    void cancelShouldReturnFalseWhenConditionalUpdateMisses() {
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.PENDING, 1));
        when(orderMapper.markCanceled(ORDER_NO, CANCEL_REASON)).thenReturn(0);

        assertThat(seckillOrderService.cancel(ORDER_NO, CANCEL_REASON)).isFalse();

        // 条件更新失败说明订单已被并发处理，重复回补会多出库存
        verifyNoInteractions(redisTemplate, productFeignClient);
    }

    @Test
    void cancelShouldCompensateRedisAndRestoreSkuWhenStockDeducted() {
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.PENDING, 1));
        when(orderMapper.markCanceled(ORDER_NO, CANCEL_REASON)).thenReturn(1);
        when(redisTemplate.hasKey(STOCK_KEY)).thenReturn(true);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        assertThat(seckillOrderService.cancel(ORDER_NO, CANCEL_REASON)).isTrue();

        // Redis 库存 +1；不删除 ordered/limit 标记，与 uk_user_activity 唯一约束保持一致，防止重抢泄漏库存
        verify(valueOperations).increment(STOCK_KEY);
        verify(redisTemplate, never()).delete(ORDERED_KEY);
        verify(redisTemplate, never()).delete(LIMIT_KEY);
        // 真实库存确实扣过，需要按订单数量回补
        verify(productFeignClient).restoreStock(SKU_ID, 2);
    }

    @Test
    void cancelShouldNotRestoreSkuWhenStockWasNeverDeducted() {
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.PENDING, 0));
        when(orderMapper.markCanceled(ORDER_NO, CANCEL_REASON)).thenReturn(1);
        when(redisTemplate.hasKey(STOCK_KEY)).thenReturn(false);

        assertThat(seckillOrderService.cancel(ORDER_NO, CANCEL_REASON)).isTrue();

        verify(redisTemplate, never()).delete(ORDERED_KEY);
        verify(redisTemplate, never()).delete(LIMIT_KEY);
        // stock key 已过期时不能回补，否则留下无 TTL 的脏 key
        verify(redisTemplate, never()).opsForValue();
        // 没扣过真实库存，不能凭空加回去
        verify(productFeignClient, never()).restoreStock(anyLong(), anyInt());
    }

    // ==================== cancelAfterStockDeductFailed ====================

    @Test
    void cancelAfterStockDeductFailedShouldCancelAndCompensateRedisOnly() {
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.PENDING, 1));
        when(orderMapper.markCanceled(ORDER_NO, "真实库存扣减失败")).thenReturn(1);
        when(redisTemplate.hasKey(STOCK_KEY)).thenReturn(true);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        seckillOrderService.cancelAfterStockDeductFailed(ORDER_NO);

        verify(orderMapper).markCanceled(ORDER_NO, "真实库存扣减失败");
        verify(valueOperations).increment(STOCK_KEY);
        verify(redisTemplate, never()).delete(ORDERED_KEY);
        verify(redisTemplate, never()).delete(LIMIT_KEY);
        // 真实库存从未扣成功：即使订单标记为已扣，也不能调用 restoreStock
        verify(productFeignClient, never()).restoreStock(anyLong(), anyInt());
    }

    @Test
    void cancelAfterStockDeductFailedShouldIgnoreWhenStatusIsNotPending() {
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.CANCELED, 0));

        seckillOrderService.cancelAfterStockDeductFailed(ORDER_NO);

        verify(orderMapper, never()).markCanceled(anyString(), anyString());
        verifyNoInteractions(redisTemplate, productFeignClient);
    }

    // ==================== refund ====================

    @Test
    void refundShouldBeIdempotentWhenAlreadyRefunded() {
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.REFUNDED, 1));

        assertThatCode(() -> seckillOrderService.refund(ORDER_NO)).doesNotThrowAnyException();

        verify(orderMapper, never()).markRefunded(anyString());
        verifyNoInteractions(redisTemplate, productFeignClient);
    }

    @Test
    void refundShouldCompensateRedisAndRestoreSkuWhenStockDeducted() {
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.PAID, 1));
        when(orderMapper.markRefunded(ORDER_NO)).thenReturn(1);
        when(redisTemplate.hasKey(STOCK_KEY)).thenReturn(true);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        seckillOrderService.refund(ORDER_NO);

        verify(valueOperations).increment(STOCK_KEY);
        verify(redisTemplate, never()).delete(ORDERED_KEY);
        verify(redisTemplate, never()).delete(LIMIT_KEY);
        verify(productFeignClient).restoreStock(SKU_ID, 2);
    }

    @Test
    void refundShouldNotRestoreSkuWhenStockWasNeverDeducted() {
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.PAID, 0));
        when(orderMapper.markRefunded(ORDER_NO)).thenReturn(1);
        when(redisTemplate.hasKey(STOCK_KEY)).thenReturn(false);

        seckillOrderService.refund(ORDER_NO);

        verify(redisTemplate, never()).delete(ORDERED_KEY);
        verify(redisTemplate, never()).delete(LIMIT_KEY);
        verify(redisTemplate, never()).opsForValue();
        verify(productFeignClient, never()).restoreStock(anyLong(), anyInt());
    }

    @Test
    void refundShouldThrow3002WhenConditionalUpdateMisses() {
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.PAID, 1));
        when(orderMapper.markRefunded(ORDER_NO)).thenReturn(0);

        assertThatThrownBy(() -> seckillOrderService.refund(ORDER_NO))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(3002));

        verifyNoInteractions(redisTemplate, productFeignClient);
    }

    @Test
    void refundShouldThrow3001WhenOrderNotFound() {
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(null);

        assertThatThrownBy(() -> seckillOrderService.refund(ORDER_NO))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(3001));

        verify(orderMapper, never()).markRefunded(anyString());
        verifyNoInteractions(redisTemplate, productFeignClient);
    }

    // ==================== reconcile ====================

    @Test
    void reconcileShouldCancelExpiredOrderAndCompensateStuckOrder() {
        SeckillOrder expired = order("S-EXPIRED", SeckillOrder.PENDING, 1);
        expired.setActivityId(200L);
        expired.setSkuId(2001L);
        expired.setUserId(8001L);
        expired.setQuantity(1);

        SeckillOrder stuck = order("S-STUCK", SeckillOrder.PENDING, 0);
        stuck.setActivityId(300L);
        stuck.setSkuId(3001L);
        stuck.setUserId(7001L);
        stuck.setQuantity(1);

        when(orderMapper.findExpiredPending(anyInt())).thenReturn(List.of(expired));
        when(orderMapper.findStuckWithoutDeduction(anyInt())).thenReturn(List.of(stuck));
        when(orderMapper.findByOrderNo("S-EXPIRED")).thenReturn(expired);
        when(orderMapper.findByOrderNo("S-STUCK")).thenReturn(stuck);
        when(orderMapper.markCanceled(anyString(), anyString())).thenReturn(1);
        when(redisTemplate.hasKey(anyString())).thenReturn(true);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);

        seckillOrderService.reconcile();

        // reconcileBatchSize 未被 @InjectMocks 注入（=0），只用 anyInt() 断言两轮查询都执行
        verify(orderMapper).findExpiredPending(anyInt());
        verify(orderMapper).findStuckWithoutDeduction(anyInt());
        // 超时单走 cancel；建单后一直没扣真实库存的单走 cancelAfterStockDeductFailed
        verify(orderMapper).markCanceled("S-EXPIRED", "支付超时，系统自动取消");
        verify(orderMapper).markCanceled("S-STUCK", "真实库存扣减失败");
        // 前者 stock_deducted=1 需要回补真实库存，后者从未扣成功只回补 Redis
        verify(productFeignClient).restoreStock(2001L, 1);
        verify(productFeignClient, never()).restoreStock(3001L, 1);
        verify(valueOperations, times(2)).increment(anyString());
    }

    // ==================== 测试数据 ====================

    private SeckillOrder order(String orderNo, int status, int stockDeducted) {
        SeckillOrder order = new SeckillOrder();
        order.setId(1L);
        order.setOrderNo(orderNo);
        order.setUserId(USER_ID);
        order.setActivityId(ACTIVITY_ID);
        order.setSkuId(SKU_ID);
        order.setSeckillPrice(new BigDecimal("9.90"));
        order.setQuantity(2);
        order.setStatus(status);
        order.setStockDeducted(stockDeducted);
        return order;
    }
}
