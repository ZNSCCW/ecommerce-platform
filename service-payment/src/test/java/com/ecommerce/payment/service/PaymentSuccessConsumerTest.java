package com.ecommerce.payment.service;

import com.ecommerce.common.Result;
import com.ecommerce.common.ResultCode;
import com.ecommerce.payment.feign.OrderFeignClient;
import com.ecommerce.payment.feign.SeckillFeignClient;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link PaymentSuccessConsumer} 单元测试：
 * 验证三段式 {@code source:orderNo:payNo}、兼容旧两段式、业务冲突触发自动退款并正常 ACK、瞬时故障抛异常重投。
 */
@ExtendWith(MockitoExtension.class)
@DisplayName("PaymentSuccessConsumer MQ 补偿消费")
class PaymentSuccessConsumerTest {

    @Mock
    private OrderFeignClient orderFeignClient;

    @Mock
    private SeckillFeignClient seckillFeignClient;

    @Mock
    private PaymentService paymentService;

    @InjectMocks
    private PaymentSuccessConsumer consumer;

    @Test
    void onMessage_threeSegmentSuccess_updatesOrderWithPayNo() {
        when(orderFeignClient.payByOrderNo("O100", "P1")).thenReturn(Result.success());

        assertThatCode(() -> consumer.onMessage("0:O100:P1")).doesNotThrowAnyException();

        verify(orderFeignClient).payByOrderNo("O100", "P1");
        verifyNoInteractions(seckillFeignClient, paymentService);
    }

    @Test
    void onMessage_seckillPayConflict3003_triggersRefundAfterConflictAndAcksWithoutException() {
        when(seckillFeignClient.payByOrderNo("S100", "P2"))
                .thenReturn(Result.error(ResultCode.ORDER_PAY_CONFLICT.getCode(), "秒杀订单已由其他支付单支付"));

        // 业务冲突必须调用自动退款并正常 ACK，不得抛异常进 DLQ
        assertThatCode(() -> consumer.onMessage("1:S100:P2")).doesNotThrowAnyException();

        verify(paymentService).refundAfterConflict("P2", "S100");
        verifyNoInteractions(orderFeignClient);
    }

    @Test
    void onMessage_normalOrderCanceled3002_triggersRefundAfterConflictAndAcksWithoutException() {
        when(orderFeignClient.payByOrderNo("O100", "P1"))
                .thenReturn(Result.error(ResultCode.ORDER_STATUS_ERROR.getCode(), "订单状态异常"));

        assertThatCode(() -> consumer.onMessage("0:O100:P1")).doesNotThrowAnyException();

        verify(paymentService).refundAfterConflict("P1", "O100");
    }

    @Test
    void onMessage_legacyTwoSegmentFormat_stillWorksAndRefundsOnConflict() {
        when(orderFeignClient.payByOrderNo("O200", null))
                .thenReturn(Result.error(ResultCode.ORDER_STATUS_ERROR.getCode(), "订单已取消"));

        assertThatCode(() -> consumer.onMessage("0:O200")).doesNotThrowAnyException();

        verify(paymentService).refundAfterConflict(null, "O200");
    }

    @Test
    void onMessage_downstreamException_rethrowsForMqRetry() {
        when(orderFeignClient.payByOrderNo("O100", "P1"))
                .thenThrow(new RuntimeException("connection refused"));

        assertThatThrownBy(() -> consumer.onMessage("0:O100:P1"))
                .isInstanceOf(RuntimeException.class);

        verify(paymentService, never()).refundAfterConflict(anyString(), anyString());
    }

    @Test
    void onMessage_downstream500Error_rethrowsForMqRetry() {
        when(seckillFeignClient.payByOrderNo("S100", "P1"))
                .thenReturn(Result.error(500, "服务器内部错误"));

        assertThatThrownBy(() -> consumer.onMessage("1:S100:P1"))
                .isInstanceOf(RuntimeException.class);

        verifyNoInteractions(paymentService);
    }
}
