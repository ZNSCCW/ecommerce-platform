package com.ecommerce.seckill.service;

import cn.hutool.core.lang.Snowflake;
import cn.hutool.core.util.IdUtil;
import com.ecommerce.common.Result;
import com.ecommerce.seckill.entity.SeckillOrder;
import com.ecommerce.seckill.feign.ProductFeignClient;
import com.ecommerce.seckill.mapper.SeckillOrderMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * RocketMQ 消费者 — 异步创建秒杀订单并扣减真实库存。
 *
 * <p>消息格式：{@code activityId:skuId:userId:seckillPrice}
 *
 * <p>关键设计：
 * <ul>
 *   <li>订单先落库（独立提交，按 {@code uk_user_activity_sku} 去重），再携带 {@code orderNo} 幂等扣真实库存；
 *       {@code stock_deducted=1} 落库前订单对支付/查单不可见；</li>
 *   <li>若扣真库成功后 {@code markStockDeducted} 返回 0 且订单已被取消（对账/超时竞态），
 *       立即反向调用 {@code restoreStock(..., orderNo)} 回补真实库存；</li>
 *   <li>真实库存扣减失败（返回 false，非异常）→ 立即取消订单并回补 Redis，消息 ack，不再进 DLQ；</li>
 *   <li>Feign 异常属于瞬时故障 → 抛出重试；重试耗尽后订单仍保留为 pending，
 *       由 {@link SeckillOrderService#reconcile()} 兜底回补；</li>
 *   <li>延迟取消消息发送失败不影响一致性，对账任务会处理超时单。</li>
 * </ul>
 */
@Slf4j
@Component
@RequiredArgsConstructor
@RocketMQMessageListener(
        topic = "seckill-order-topic",
        consumerGroup = "seckill-order-consumer-group",
        maxReconsumeTimes = 3
)
public class SeckillOrderConsumer implements RocketMQListener<String> {

    /** RocketMQ 延迟等级 16 = 30 分钟 */
    private static final int DELAY_LEVEL_30MIN = 16;
    private static final long ORDER_EXPIRE_MINUTES = 30L;

    @Value("${snowflake.worker-id:${SNOWFLAKE_WORKER_ID:1}}")
    private long workerId = 1L;

    @Value("${snowflake.datacenter-id:${SNOWFLAKE_DATACENTER_ID:2}}")
    private long datacenterId = 2L;

    private volatile Snowflake snowflake;

    private final SeckillOrderMapper orderMapper;
    private final ProductFeignClient productFeignClient;
    private final SeckillOrderService seckillOrderService;
    private final RocketMQTemplate rocketMQTemplate;

    @PostConstruct
    public void initSnowflake() {
        this.snowflake = IdUtil.getSnowflake(workerId, datacenterId);
    }

    private Snowflake snowflake() {
        Snowflake current = this.snowflake;
        if (current == null) {
            current = IdUtil.getSnowflake(workerId, datacenterId);
            this.snowflake = current;
        }
        return current;
    }

    @Override
    public void onMessage(String message) {
        String[] parts = message.split(":");
        if (parts.length != 4) {
            log.error("非法秒杀消息，丢弃: {}", message);
            return;
        }
        Long activityId = Long.parseLong(parts[0]);
        Long skuId = Long.parseLong(parts[1]);
        Long userId = Long.parseLong(parts[2]);
        BigDecimal seckillPrice = new BigDecimal(parts[3]);

        log.info("收到秒杀订单消息: activityId={}, skuId={}, userId={}", activityId, skuId, userId);

        SeckillOrder order = orderMapper.findByUserActivityAndSku(userId, activityId, skuId);
        if (order == null) {
            order = createPending(activityId, skuId, userId, seckillPrice);
        }
        if (order == null) {
            throw new RuntimeException("秒杀订单创建失败: userId=" + userId + ", activityId=" + activityId + ", skuId=" + skuId);
        }
        if (Integer.valueOf(1).equals(order.getStockDeducted())) {
            log.info("秒杀订单已处理过，跳过: orderNo={}", order.getOrderNo());
            return;
        }
        if (!Integer.valueOf(SeckillOrder.PENDING).equals(order.getStatus())) {
            log.info("秒杀订单状态已变更，跳过: orderNo={}, status={}", order.getOrderNo(), order.getStatus());
            return;
        }

        int qty = (order.getQuantity() == null || order.getQuantity() <= 0) ? 1 : order.getQuantity();
        boolean deducted;
        try {
            Result<Boolean> result = productFeignClient.deductStock(skuId, qty, order.getOrderNo());
            deducted = result != null && Boolean.TRUE.equals(result.getData());
        } catch (Exception e) {
            // 瞬时故障：保留 pending 订单等 MQ 重试；重试耗尽后由对账任务补偿
            log.error("扣减真实库存异常，等待重试: orderNo={}", order.getOrderNo(), e);
            throw new RuntimeException("扣减真实库存异常: orderNo=" + order.getOrderNo(), e);
        }

        if (!deducted) {
            // 永久失败（库存不足/商品下架）：取消订单 + 回补 Redis，消息 ack，避免进 DLQ
            seckillOrderService.cancelAfterStockDeductFailed(order.getOrderNo());
            return;
        }

        int marked = orderMapper.markStockDeducted(order.getId());
        if (marked == 0) {
            // 竞态检查：若订单在对账/超时取消后才扣真库成功（status!=0 且 stock_deducted!=1），必须反向回补真库
            SeckillOrder latest = orderMapper.findByOrderNo(order.getOrderNo());
            if (latest == null || !Integer.valueOf(1).equals(latest.getStockDeducted())) {
                log.warn("扣减真实库存成功但标记 stock_deducted 失败（订单已被取消或状态变更），立即反向回补真库: orderNo={}, status={}",
                        order.getOrderNo(), latest == null ? null : latest.getStatus());
                try {
                    productFeignClient.restoreStock(skuId, qty, order.getOrderNo());
                } catch (Exception restoreEx) {
                    log.error("反向回补真实库存失败，需对账人工介入: orderNo={}, skuId={}",
                            order.getOrderNo(), skuId, restoreEx);
                }
            } else {
                log.info("秒杀订单已被并发消费标记 stock_deducted=1，跳过: orderNo={}", order.getOrderNo());
            }
            return;
        }

        try {
            rocketMQTemplate.syncSend("seckill-cancel-topic",
                    MessageBuilder.withPayload(order.getOrderNo()).build(),
                    3_000, DELAY_LEVEL_30MIN);
        } catch (Exception e) {
            // 消息没发出去也没关系：expire_time 已落库，对账任务会取消超时单
            log.error("发送秒杀超时取消消息失败，等待对账兜底: orderNo={}", order.getOrderNo(), e);
        }
        log.info("秒杀订单创建成功: orderNo={}, userId={}", order.getOrderNo(), userId);
    }

    private SeckillOrder createPending(Long activityId, Long skuId, Long userId, BigDecimal price) {
        SeckillOrder order = new SeckillOrder();
        order.setOrderNo(String.valueOf(snowflake().nextId()));
        order.setUserId(userId);
        order.setActivityId(activityId);
        order.setSkuId(skuId);
        order.setSeckillPrice(price);
        order.setQuantity(1);
        order.setStatus(SeckillOrder.PENDING);
        order.setStockDeducted(0);
        order.setExpireTime(LocalDateTime.now().plusMinutes(ORDER_EXPIRE_MINUTES));
        try {
            orderMapper.insert(order);
            return order;
        } catch (DuplicateKeyException e) {
            // 并发/重复消息：另一条已插入，复用已有订单
            log.info("秒杀订单已存在，复用: userId={}, activityId={}, skuId={}", userId, activityId, skuId);
            return orderMapper.findByUserActivityAndSku(userId, activityId, skuId);
        }
    }
}
