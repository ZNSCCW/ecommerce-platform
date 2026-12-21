package com.ecommerce.payment.service;

import com.ecommerce.common.Result;
import com.ecommerce.payment.feign.OrderFeignClient;
import com.ecommerce.payment.feign.SeckillFeignClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.stereotype.Component;

/**
 * MQ 消费者 — 支付成功后补偿更新订单状态。
 *
 * <p>消息格式：{@code source:orderNo:payNo}（兼容旧两段格式 {@code source:orderNo} 与单段 {@code orderNo}），
 * source=0 普通订单、1 秒杀订单。
 * <ul>
 *   <li>200 → 更新成功或同 payNo 幂等，正常 ACK；</li>
 *   <li>业务冲突（3001/3002/3003：已取消/未扣库/已由其他 payNo 支付）→ 直接触发
 *       {@link PaymentService#refundAfterConflict(String, String)} 并正常 ACK，不再盲目抛异常进 DLQ；</li>
 *   <li>网络异常 / 5xx → 抛出异常让 MQ 重投。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@RocketMQMessageListener(
        topic = "payment-success-topic",
        consumerGroup = "payment-success-consumer-group"
)
public class PaymentSuccessConsumer implements RocketMQListener<String> {

    private final OrderFeignClient orderFeignClient;
    private final SeckillFeignClient seckillFeignClient;
    private final PaymentService paymentService;

    @Override
    public void onMessage(String message) {
        if (message == null || message.isBlank()) {
            log.error("收到空的支付补偿消息，丢弃");
            return;
        }
        String[] parts = message.split(":");
        int source = PaymentService.SOURCE_ORDER;
        String orderNo;
        String payNo = null;
        if (parts.length >= 3) {
            source = Integer.parseInt(parts[0]);
            orderNo = parts[1];
            payNo = parts[2].isBlank() ? null : parts[2];
        } else if (parts.length == 2) {
            source = Integer.parseInt(parts[0]);
            orderNo = parts[1];
        } else {
            orderNo = message;
        }
        log.info("收到支付成功消息: source={}, orderNo={}, payNo={}", source, orderNo, payNo);

        Result<Void> result;
        try {
            result = source == PaymentService.SOURCE_SECKILL
                    ? seckillFeignClient.payByOrderNo(orderNo, payNo)
                    : orderFeignClient.payByOrderNo(orderNo, payNo);
        } catch (Exception e) {
            log.error("MQ补偿：调用订单服务异常，等待重投: source={}, orderNo={}, payNo={}", source, orderNo, payNo, e);
            throw new RuntimeException("支付补偿失败: orderNo=" + orderNo, e);
        }

        if (result != null && result.getCode() == 200) {
            log.info("MQ补偿：订单支付状态已更新: source={}, orderNo={}, payNo={}", source, orderNo, payNo);
            return;
        }
        if (PaymentService.isPayConflict(result)) {
            log.error("MQ补偿：订单状态/支付冲突，触发自动退款并正常ACK: source={}, orderNo={}, payNo={}, result={}",
                    source, orderNo, payNo, result);
            paymentService.refundAfterConflict(payNo, orderNo);
            return;
        }
        log.error("MQ补偿：订单服务更新失败，等待重投: source={}, orderNo={}, payNo={}, result={}",
                source, orderNo, payNo, result);
        throw new RuntimeException("订单支付状态更新失败: orderNo=" + orderNo);
    }
}
