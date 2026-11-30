package com.ecommerce.order.service;

import com.ecommerce.common.BusinessException;
import com.ecommerce.order.domain.OrderStateMachine;
import com.ecommerce.order.entity.Order;
import com.ecommerce.order.entity.OrderItem;
import com.ecommerce.order.feign.ProductFeignClient;
import com.ecommerce.order.mapper.OrderItemMapper;
import com.ecommerce.order.mapper.OrderMapper;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 订单退款单测：全部依赖 Mock，不启动 Spring / 不连 DB / 不连 MQ。
 *
 * <p>覆盖退款链路的两个协作点：
 * <ul>
 *   <li>{@link OrderTxService#refund(String)}：订单不存在、已退款幂等、非法状态、
 *       乐观更新成功与并发失败（返回 0）五种分支；</li>
 *   <li>{@link OrderService#refundByOrderNo(String)}：退款成功后按明细逐条回补库存，
 *       已退款（幂等命中）时不查明细、不回补库存。</li>
 * </ul>
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("订单退款：状态流转与库存回补")
class OrderRefundTest {

    @Mock
    private OrderMapper orderMapper;

    @Mock
    private OrderItemMapper orderItemMapper;

    @Mock
    private ProductFeignClient productFeignClient;

    @Mock
    private RocketMQTemplate rocketMQTemplate;

    /** 给 OrderService 用的协作者 Mock；OrderTxService 本身由下方 @InjectMocks 实例化。 */
    @Mock
    private OrderTxService orderTxService;

    @InjectMocks
    private OrderTxService orderTxServiceUnderTest;

    @InjectMocks
    private OrderService orderService;

    // ==================== OrderTxService.refund ====================

    @Test
    @DisplayName("退款：订单不存在 → 抛业务异常 3001，且不尝试更新状态")
    void refund_whenOrderNotFound_throws3001() {
        assertThatThrownBy(() -> orderTxServiceUnderTest.refund("NO-MISSING"))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(3001);
                    assertThat(e.getMessage()).isEqualTo("订单不存在");
                });

        verify(orderMapper).findByOrderNo("NO-MISSING");
        verify(orderMapper, never()).updateStatusWithLock(anyLong(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("退款：订单已是已退款(5) → 返回 false 表示幂等，不再次更新状态")
    void refund_whenAlreadyRefunded_returnsFalseAndSkipsStatusUpdate() {
        when(orderMapper.findByOrderNo("NO-REFUNDED"))
                .thenReturn(order(21L, "NO-REFUNDED", OrderStateMachine.REFUNDED));

        boolean refunded = orderTxServiceUnderTest.refund("NO-REFUNDED");

        assertThat(refunded).isFalse();
        verify(orderMapper, never()).updateStatusWithLock(anyLong(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("退款：订单已取消(4) → 状态机拒绝流转，抛业务异常 3002")
    void refund_whenCanceled_throws3002() {
        when(orderMapper.findByOrderNo("NO-CANCELED"))
                .thenReturn(order(22L, "NO-CANCELED", OrderStateMachine.CANCELED));

        assertThatThrownBy(() -> orderTxServiceUnderTest.refund("NO-CANCELED"))
                .isInstanceOfSatisfying(BusinessException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(3002);
                    assertThat(e.getMessage()).isEqualTo("订单状态异常");
                });

        verify(orderMapper, never()).updateStatusWithLock(anyLong(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("退款：已支付(1) 订单 → 按 (id, 1, 5) 乐观更新成功并返回 true")
    void refund_whenPaid_returnsTrueAfterOptimisticUpdate() {
        when(orderMapper.findByOrderNo("NO-PAID"))
                .thenReturn(order(23L, "NO-PAID", OrderStateMachine.PAID));
        when(orderMapper.updateStatusWithLock(23L, OrderStateMachine.PAID, OrderStateMachine.REFUNDED))
                .thenReturn(1);

        boolean refunded = orderTxServiceUnderTest.refund("NO-PAID");

        assertThat(refunded).isTrue();
        verify(orderMapper).updateStatusWithLock(
                23L, OrderStateMachine.PAID, OrderStateMachine.REFUNDED);
    }

    @Test
    @DisplayName("退款：乐观更新影响 0 行（状态被并发修改）→ 抛业务异常 3002")
    void refund_whenOptimisticUpdateReturnsZero_throws3002() {
        when(orderMapper.findByOrderNo("NO-RACE"))
                .thenReturn(order(24L, "NO-RACE", OrderStateMachine.PAID));
        when(orderMapper.updateStatusWithLock(24L, OrderStateMachine.PAID, OrderStateMachine.REFUNDED))
                .thenReturn(0);

        assertThatThrownBy(() -> orderTxServiceUnderTest.refund("NO-RACE"))
                .isInstanceOfSatisfying(BusinessException.class,
                        e -> assertThat(e.getCode()).isEqualTo(3002));

        verify(orderMapper).updateStatusWithLock(
                24L, OrderStateMachine.PAID, OrderStateMachine.REFUNDED);
    }

    // ==================== OrderService.refundByOrderNo ====================

    @Test
    @DisplayName("退款成功：按订单 2 条明细各回补一次库存")
    void refundByOrderNo_whenRefundSucceeds_restoresStockForEveryItem() {
        when(orderTxService.refund("NO-7")).thenReturn(true);
        when(orderMapper.findByOrderNo("NO-7"))
                .thenReturn(order(7L, "NO-7", OrderStateMachine.PAID));
        when(orderItemMapper.findByOrderId(7L))
                .thenReturn(List.of(orderItem(101L, 2), orderItem(102L, 1)));

        orderService.refundByOrderNo("NO-7");

        verify(orderItemMapper).findByOrderId(7L);
        verify(productFeignClient, times(2)).restoreStock(anyLong(), anyInt());
        verify(productFeignClient).restoreStock(101L, 2);
        verify(productFeignClient).restoreStock(102L, 1);
    }

    @Test
    @DisplayName("退款幂等命中：refund 返回 false → 不查明细、不回补库存")
    void refundByOrderNo_whenRefundReturnsFalse_doesNotQueryItemsOrRestoreStock() {
        when(orderTxService.refund("NO-DONE")).thenReturn(false);

        orderService.refundByOrderNo("NO-DONE");

        verify(orderMapper, never()).findByOrderNo(anyString());
        verify(orderItemMapper, never()).findByOrderId(anyLong());
        verify(productFeignClient, never()).restoreStock(anyLong(), anyInt());
    }

    // ==================== fixtures ====================

    private static Order order(Long id, String orderNo, Integer status) {
        Order order = new Order();
        order.setId(id);
        order.setOrderNo(orderNo);
        order.setStatus(status);
        return order;
    }

    private static OrderItem orderItem(Long skuId, Integer quantity) {
        OrderItem item = new OrderItem();
        item.setSkuId(skuId);
        item.setQuantity(quantity);
        return item;
    }
}
