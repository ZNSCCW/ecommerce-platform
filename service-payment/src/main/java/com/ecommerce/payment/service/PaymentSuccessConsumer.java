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
 * <p>消息格式：{@code source:orderNo}，source=0 普通订单、1 秒杀订单。
 * 失败必须抛出去让 MQ 重投，否则补偿消息被静默吞掉，订单会永远停在待支付。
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

    @Override
    public void onMessage(String message) {
        int source = PaymentService.SOURCE_ORDER;
        String orderNo = message;
        int idx = message.indexOf(':');
        if (idx > 0) {
            source = Integer.parseInt(message.substring(0, idx));
            orderNo = message.substring(idx + 1);
        }
        log.info("收到支付成功消息: source={}, orderNo={}", source, orderNo);
        try {
            Result<Void> result = source == PaymentService.SOURCE_SECKILL
                    ? seckillFeignClient.payByOrderNo(orderNo)
                    : orderFeignClient.payByOrderNo(orderNo);
            if (result == null || result.getCode() != 200) {
                log.error("MQ补偿：订单服务更新失败: source={}, orderNo={}, result={}", source, orderNo, result);
                throw new RuntimeException("订单支付状态更新失败: orderNo=" + orderNo);
            }
            log.info("MQ补偿：订单支付状态已更新: source={}, orderNo={}", source, orderNo);
        } catch (Exception e) {
            log.error("MQ补偿：调用订单服务异常，等待重投: source={}, orderNo={}", source, orderNo, e);
            throw new RuntimeException("支付补偿失败: orderNo=" + orderNo, e);
        }
    }
}
