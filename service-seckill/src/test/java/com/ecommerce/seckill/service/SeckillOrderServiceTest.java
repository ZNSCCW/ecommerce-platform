package com.ecommerce.seckill.service;

import com.ecommerce.common.BusinessException;
import com.ecommerce.common.ResultCode;
import com.ecommerce.seckill.config.SeckillRedisScripts;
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

import java.math.BigDecimal;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link SeckillOrderService} 单元测试（纯 Mockito，不加载 Spring、不连 MySQL/Redis/Feign）。
 *
 * <p>覆盖：stock_deducted=1 支付/查单门禁、按 (userId, activityId, skuId) 查单、
 * payNo 同单幂等与异单冲突(3003)、原子 Lua 回补 Redis 库存、orderNo 幂等回补真实库存、超时对账。
 */
@ExtendWith(MockitoExtension.class)
class SeckillOrderServiceTest {

    private static final String ORDER_NO = "S100";
    private static final Long USER_ID = 9001L;
    private static final Long ACTIVITY_ID = 100L;
    private static final Long SKU_ID = 1001L;

    private static final String STOCK_KEY = "seckill:stock:100:1001";
    private static final String LIMIT_KEY = "seckill:limit:100:1001:9001";

    private static final String CANCEL_REASON = "用户取消";

    @Mock
    private SeckillOrderMapper orderMapper;

    @Mock
    private ProductFeignClient productFeignClient;

    @Mock
    private StringRedisTemplate redisTemplate;

    @InjectMocks
    private SeckillOrderService seckillOrderService;

    // ==================== getUserOrder ====================

    @Test
    void getUserOrderShouldDelegateToMapperWhenStockDeducted() {
        SeckillOrder existing = order(ORDER_NO, SeckillOrder.PENDING, 1);
        when(orderMapper.findByUserAndActivity(USER_ID, ACTIVITY_ID)).thenReturn(existing);

        assertThat(seckillOrderService.getUserOrder(USER_ID, ACTIVITY_ID)).isSameAs(existing);
    }

    @Test
    void getUserOrderShouldReturnNullWhenStockNotDeductedYet() {
        // 真实库存未扣减完成前，绝不对外暴露可支付单号
        SeckillOrder notDeducted = order(ORDER_NO, SeckillOrder.PENDING, 0);
        when(orderMapper.findByUserAndActivity(USER_ID, ACTIVITY_ID)).thenReturn(notDeducted);

        assertThat(seckillOrderService.getUserOrder(USER_ID, ACTIVITY_ID)).isNull();
    }

    @Test
    void getUserOrderWithSkuIdShouldQueryByUserActivityAndSku() {
        SeckillOrder skuOrder = order(ORDER_NO, SeckillOrder.PENDING, 1);
        when(orderMapper.findByUserActivityAndSku(USER_ID, ACTIVITY_ID, SKU_ID)).thenReturn(skuOrder);

        assertThat(seckillOrderService.getUserOrder(USER_ID, ACTIVITY_ID, SKU_ID)).isSameAs(skuOrder);
        verify(orderMapper, never()).findByUserAndActivity(anyLong(), anyLong());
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
    void getPayInfoShouldThrow3002WhenStockNotDeductedYet() {
        SeckillOrder notDeducted = order(ORDER_NO, SeckillOrder.PENDING, 0);
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(notDeducted);

        assertThatThrownBy(() -> seckillOrderService.getPayInfo(ORDER_NO))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ResultCode.ORDER_STATUS_ERROR.getCode()));
    }

    @Test
    void getPayInfoShouldMultiplyPriceByQuantityAndPassStatusThrough() {
        SeckillOrder order = order(ORDER_NO, SeckillOrder.PAID, 1);
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order);

        SeckillOrderPayInfoVO payInfo = seckillOrderService.getPayInfo(ORDER_NO);

        assertThat(payInfo.getOrderNo()).isEqualTo(ORDER_NO);
        assertThat(payInfo.getUserId()).isEqualTo(USER_ID);
        assertThat(payInfo.getPayAmount()).isEqualByComparingTo("19.80");
        assertThat(payInfo.getStatus()).isEqualTo(SeckillOrder.PAID);
    }

    // ==================== pay ====================

    @Test
    void payShouldReturnDirectlyWhenConditionalUpdateSucceeds() {
        when(orderMapper.markPaid(ORDER_NO, "P1")).thenReturn(1);

        seckillOrderService.pay(ORDER_NO, "P1");

        verify(orderMapper, never()).findByOrderNo(anyString());
        verifyNoInteractions(redisTemplate, productFeignClient);
    }

    @Test
    void payShouldBeIdempotentWhenOrderAlreadyPaidBySamePayNo() {
        SeckillOrder paid = order(ORDER_NO, SeckillOrder.PAID, 1);
        paid.setPayNo("P1");
        when(orderMapper.markPaid(ORDER_NO, "P1")).thenReturn(0);
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(paid);

        assertThatCode(() -> seckillOrderService.pay(ORDER_NO, "P1")).doesNotThrowAnyException();
    }

    @Test
    void payShouldThrow3003ConflictWhenOrderAlreadyPaidByDifferentPayNo() {
        SeckillOrder paid = order(ORDER_NO, SeckillOrder.PAID, 1);
        paid.setPayNo("P1");
        when(orderMapper.markPaid(ORDER_NO, "P2")).thenReturn(0);
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(paid);

        assertThatThrownBy(() -> seckillOrderService.pay(ORDER_NO, "P2"))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ResultCode.ORDER_PAY_CONFLICT.getCode()));
    }

    @Test
    void payShouldBeBackwardCompatibleWhenPayNoIsNullAndOrderPaidWithoutPayNo() {
        when(orderMapper.markPaid(ORDER_NO, null)).thenReturn(0);
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.PAID, 1));

        assertThatCode(() -> seckillOrderService.pay(ORDER_NO)).doesNotThrowAnyException();
    }

    @Test
    void payShouldThrow3002WhenPendingButStockNotDeductedYet() {
        when(orderMapper.markPaid(ORDER_NO, "P1")).thenReturn(0);
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.PENDING, 0));

        assertThatThrownBy(() -> seckillOrderService.pay(ORDER_NO, "P1"))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ResultCode.ORDER_STATUS_ERROR.getCode()));
    }

    @Test
    void payShouldThrow3002WhenOrderCanceled() {
        when(orderMapper.markPaid(ORDER_NO, null)).thenReturn(0);
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.CANCELED, 0));

        assertThatThrownBy(() -> seckillOrderService.pay(ORDER_NO))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(3002));
    }

    @Test
    void payShouldThrow3002WhenOrderRefunded() {
        when(orderMapper.markPaid(ORDER_NO, null)).thenReturn(0);
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.REFUNDED, 1));

        assertThatThrownBy(() -> seckillOrderService.pay(ORDER_NO))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(3002));
    }

    @Test
    void payShouldThrow3001WhenOrderNotFound() {
        when(orderMapper.markPaid(ORDER_NO, null)).thenReturn(0);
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

        verify(orderMapper, never()).markCanceled(anyString(), anyString());
        verifyNoInteractions(redisTemplate, productFeignClient);
    }

    @Test
    void cancelShouldReturnFalseWhenConditionalUpdateMisses() {
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.PENDING, 1));
        when(orderMapper.markCanceled(ORDER_NO, CANCEL_REASON)).thenReturn(0);

        assertThat(seckillOrderService.cancel(ORDER_NO, CANCEL_REASON)).isFalse();

        verifyNoInteractions(redisTemplate, productFeignClient);
    }

    @Test
    void cancelShouldCompensateRedisAtomicallyAndRestoreSkuWithOrderNoWhenStockDeducted() {
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.PENDING, 1));
        when(orderMapper.markCanceled(ORDER_NO, CANCEL_REASON)).thenReturn(1);

        assertThat(seckillOrderService.cancel(ORDER_NO, CANCEL_REASON)).isTrue();

        // 原子 Lua 回补 Redis 库存；不删除 limit 标记
        verify(redisTemplate).execute(eq(SeckillRedisScripts.RESTORE_STOCK_SCRIPT), eq(List.of(STOCK_KEY)), eq("2"));
        verify(redisTemplate, never()).delete(LIMIT_KEY);
        // 真实库存确实扣过，按订单号幂等回补
        verify(productFeignClient).restoreStock(SKU_ID, 2, ORDER_NO);
    }

    @Test
    void cancelShouldNotRestoreSkuWhenStockWasNeverDeducted() {
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.PENDING, 0));
        when(orderMapper.markCanceled(ORDER_NO, CANCEL_REASON)).thenReturn(1);

        assertThat(seckillOrderService.cancel(ORDER_NO, CANCEL_REASON)).isTrue();

        verify(redisTemplate).execute(eq(SeckillRedisScripts.RESTORE_STOCK_SCRIPT), eq(List.of(STOCK_KEY)), eq("2"));
        verify(redisTemplate, never()).delete(LIMIT_KEY);
        verify(productFeignClient, never()).restoreStock(anyLong(), anyInt(), anyString());
    }

    // ==================== cancelAfterStockDeductFailed ====================

    @Test
    void cancelAfterStockDeductFailedShouldCancelAndCompensateRedisOnly() {
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.PENDING, 1));
        when(orderMapper.markCanceled(ORDER_NO, "真实库存扣减失败")).thenReturn(1);

        seckillOrderService.cancelAfterStockDeductFailed(ORDER_NO);

        verify(orderMapper).markCanceled(ORDER_NO, "真实库存扣减失败");
        verify(redisTemplate).execute(eq(SeckillRedisScripts.RESTORE_STOCK_SCRIPT), eq(List.of(STOCK_KEY)), eq("2"));
        verify(productFeignClient, never()).restoreStock(anyLong(), anyInt(), anyString());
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
    void refundShouldCompensateRedisAtomicallyAndRestoreSkuWithOrderNoWhenStockDeducted() {
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.PAID, 1));
        when(orderMapper.markRefunded(ORDER_NO)).thenReturn(1);

        seckillOrderService.refund(ORDER_NO);

        verify(redisTemplate).execute(eq(SeckillRedisScripts.RESTORE_STOCK_SCRIPT), eq(List.of(STOCK_KEY)), eq("2"));
        verify(productFeignClient).restoreStock(SKU_ID, 2, ORDER_NO);
    }

    @Test
    void refundShouldNotRestoreSkuWhenStockWasNeverDeducted() {
        when(orderMapper.findByOrderNo(ORDER_NO)).thenReturn(order(ORDER_NO, SeckillOrder.PAID, 0));
        when(orderMapper.markRefunded(ORDER_NO)).thenReturn(1);

        seckillOrderService.refund(ORDER_NO);

        verify(redisTemplate).execute(eq(SeckillRedisScripts.RESTORE_STOCK_SCRIPT), eq(List.of(STOCK_KEY)), eq("2"));
        verify(productFeignClient, never()).restoreStock(anyLong(), anyInt(), anyString());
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

        seckillOrderService.reconcile();

        verify(orderMapper).findExpiredPending(anyInt());
        verify(orderMapper).findStuckWithoutDeduction(anyInt());
        verify(orderMapper).markCanceled("S-EXPIRED", "支付超时，系统自动取消");
        verify(orderMapper).markCanceled("S-STUCK", "真实库存扣减失败");
        verify(productFeignClient).restoreStock(2001L, 1, "S-EXPIRED");
        verify(productFeignClient, never()).restoreStock(3001L, 1, "S-STUCK");
        verify(redisTemplate, times(2)).execute(eq(SeckillRedisScripts.RESTORE_STOCK_SCRIPT), anyList(), eq("1"));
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
