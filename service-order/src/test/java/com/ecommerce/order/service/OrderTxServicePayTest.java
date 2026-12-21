package com.ecommerce.order.service;

import com.ecommerce.common.BusinessException;
import com.ecommerce.common.ResultCode;
import com.ecommerce.order.domain.OrderStateMachine;
import com.ecommerce.order.entity.Order;
import com.ecommerce.order.mapper.OrderItemMapper;
import com.ecommerce.order.mapper.OrderMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link OrderTxService#markPaid(Long, String)} 单元测试：
 * 覆盖待支付落库 pay_no、同一 payNo 幂等、不同 payNo 冲突(3003)、已取消冲突(3002)及并发竞争复查。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("OrderTxService.markPaid 支付幂等与冲突校验")
class OrderTxServicePayTest {

    @Mock
    private OrderMapper orderMapper;

    @Mock
    private OrderItemMapper orderItemMapper;

    @InjectMocks
    private OrderTxService orderTxService;

    @Test
    void markPaid_whenPending_updatesStatusAndPayNo() {
        when(orderMapper.selectById(10L)).thenReturn(order(10L, OrderStateMachine.PENDING, null));
        when(orderMapper.markPaid(10L, "P1")).thenReturn(1);

        assertThatCode(() -> orderTxService.markPaid(10L, "P1")).doesNotThrowAnyException();

        verify(orderMapper).markPaid(10L, "P1");
    }

    @Test
    void markPaid_whenAlreadyPaidBySamePayNo_isIdempotent() {
        when(orderMapper.selectById(10L)).thenReturn(order(10L, OrderStateMachine.PAID, "P1"));

        assertThatCode(() -> orderTxService.markPaid(10L, "P1")).doesNotThrowAnyException();

        verify(orderMapper, never()).markPaid(anyLong(), any());
    }

    @Test
    void markPaid_whenAlreadyPaidByDifferentPayNo_throwsOrderPayConflict() {
        when(orderMapper.selectById(10L)).thenReturn(order(10L, OrderStateMachine.PAID, "P1"));

        assertThatThrownBy(() -> orderTxService.markPaid(10L, "P2"))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ResultCode.ORDER_PAY_CONFLICT.getCode()));

        verify(orderMapper, never()).markPaid(anyLong(), any());
    }

    @Test
    void markPaid_whenCanceled_throwsOrderStatusError() {
        when(orderMapper.selectById(10L)).thenReturn(order(10L, OrderStateMachine.CANCELED, null));

        assertThatThrownBy(() -> orderTxService.markPaid(10L, "P1"))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ResultCode.ORDER_STATUS_ERROR.getCode()));
    }

    @Test
    void markPaid_whenConcurrentRaceWonBySamePayNo_isIdempotent() {
        when(orderMapper.selectById(10L))
                .thenReturn(order(10L, OrderStateMachine.PENDING, null))
                .thenReturn(order(10L, OrderStateMachine.PAID, "P1"));
        when(orderMapper.markPaid(10L, "P1")).thenReturn(0);

        assertThatCode(() -> orderTxService.markPaid(10L, "P1")).doesNotThrowAnyException();
    }

    @Test
    void markPaid_whenConcurrentRaceWonByDifferentPayNo_throwsOrderPayConflict() {
        when(orderMapper.selectById(10L))
                .thenReturn(order(10L, OrderStateMachine.PENDING, null))
                .thenReturn(order(10L, OrderStateMachine.PAID, "P1"));
        when(orderMapper.markPaid(10L, "P2")).thenReturn(0);

        assertThatThrownBy(() -> orderTxService.markPaid(10L, "P2"))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ResultCode.ORDER_PAY_CONFLICT.getCode()));
    }

    private static Order order(Long id, Integer status, String payNo) {
        Order o = new Order();
        o.setId(id);
        o.setStatus(status);
        o.setPayNo(payNo);
        return o;
    }
}
