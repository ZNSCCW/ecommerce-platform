package com.ecommerce.payment.service;

import com.ecommerce.common.Result;
import com.ecommerce.payment.feign.OrderFeignClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.stereotype.Component;

/**
 * MQ 消费者 — 监听支付成功消息，补偿更新订单状态。
 *
 * <p>失败必须抛出去让 MQ 重投：原实现 catch 后只打日志，补偿消息被静默吞掉，
 * 订单会永远停在「待支付」，这条补偿链路等于不存在。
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

    @Override
    public void onMessage(String orderNo) {
        log.info("收到支付成功消息: orderNo={}", orderNo);
        try {
            Result<Void> result = orderFeignClient.payByOrderNo(orderNo);
            if (result == null || result.getCode() != 200) {
                log.error("MQ补偿：订单服务更新失败: orderNo={}, result={}", orderNo, result);
                throw new RuntimeException("订单支付状态更新失败: orderNo=" + orderNo);
            }
            log.info("MQ补偿：订单支付状态已更新: orderNo={}", orderNo);
        } catch (Exception e) {
            log.error("MQ补偿：调用订单服务异常，等待重投: orderNo={}", orderNo, e);
            throw new RuntimeException("支付补偿失败: orderNo=" + orderNo, e);
        }
    }
}
