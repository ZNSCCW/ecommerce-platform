package com.ecommerce.seckill.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.stereotype.Component;

/**
 * 秒杀订单支付超时消费者。
 *
 * <p>延迟消息只是「及时取消」的手段，不是唯一保障：
 * 即使消息丢失/重复，{@link SeckillOrderService#reconcile()} 仍会按 expire_time 兜底，
 * 取消操作本身也是条件更新，重复消费无副作用。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@RocketMQMessageListener(
        topic = "seckill-cancel-topic",
        consumerGroup = "seckill-cancel-consumer-group"
)
public class SeckillTimeoutConsumer implements RocketMQListener<String> {

    private final SeckillOrderService seckillOrderService;

    @Override
    public void onMessage(String orderNo) {
        try {
            boolean canceled = seckillOrderService.cancel(orderNo, "支付超时，系统自动取消");
            log.info("秒杀超时取消: orderNo={}, canceled={}", orderNo, canceled);
        } catch (Exception e) {
            // 抛出去让 MQ 重投；对账任务也会兜底
            log.error("秒杀超时取消失败: orderNo={}", orderNo, e);
            throw new RuntimeException("秒杀超时取消失败: orderNo=" + orderNo, e);
        }
    }
}
