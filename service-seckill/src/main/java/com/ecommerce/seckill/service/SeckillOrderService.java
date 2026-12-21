package com.ecommerce.seckill.service;

import com.ecommerce.common.BusinessException;
import com.ecommerce.common.ResultCode;
import com.ecommerce.seckill.config.SeckillRedisScripts;
import com.ecommerce.seckill.dto.SeckillOrderPayInfoVO;
import com.ecommerce.seckill.entity.SeckillOrder;
import com.ecommerce.seckill.feign.ProductFeignClient;
import com.ecommerce.seckill.mapper.SeckillOrderMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.List;

/**
 * 秒杀订单的支付、取消、退款与对账。
 *
 * <p>秒杀单和普通单分表，支付服务通过 order_source 路由过来；这里负责：
 * <ul>
 *   <li>支付回调改状态（0→1，条件更新幂等）；</li>
 *   <li>超时/主动取消（0→2）并回补 Redis 库存、限购标记、真实 SKU 库存；</li>
 *   <li>退款（1→3）并回补库存；</li>
 *   <li>对账：兜底「延迟消息丢失」和「消费异常重试耗尽」的订单。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SeckillOrderService {

    private static final String STOCK_PREFIX = "seckill:stock:";

    private final SeckillOrderMapper orderMapper;
    private final ProductFeignClient productFeignClient;
    private final StringRedisTemplate redisTemplate;

    @Value("${seckill.reconcile.batch-size:100}")
    private int reconcileBatchSize;

    /**
     * 查询当前用户在指定活动下的秒杀订单（向后兼容未传 skuId 的调用）。
     * 真实库存尚未扣减完成（stock_deducted != 1）时返回 null，避免过早暴露可支付单号。
     */
    public SeckillOrder getUserOrder(Long userId, Long activityId) {
        return getUserOrder(userId, activityId, null);
    }

    /**
     * 查询当前用户在指定活动（可选指定 SKU）下的秒杀订单。
     * <ul>
     *   <li>传 skuId 时按 (userId, activityId, skuId) 精确查询；</li>
     *   <li>未传 skuId 时按 (userId, activityId) 取最新有效单；</li>
     *   <li>扣真实库存完成前（stock_deducted != 1）一律返回 null。</li>
     * </ul>
     */
    public SeckillOrder getUserOrder(Long userId, Long activityId, Long skuId) {
        SeckillOrder order = skuId != null
                ? orderMapper.findByUserActivityAndSku(userId, activityId, skuId)
                : orderMapper.findByUserAndActivity(userId, activityId);
        if (order == null || !isStockDeducted(order)) {
            return null;
        }
        return order;
    }

    public SeckillOrderPayInfoVO getPayInfo(String orderNo) {
        SeckillOrder order = orderMapper.findByOrderNo(orderNo);
        if (order == null) {
            throw new BusinessException(ResultCode.ORDER_NOT_FOUND.getCode(), "秒杀订单不存在");
        }
        if (!isStockDeducted(order)) {
            throw new BusinessException(ResultCode.ORDER_STATUS_ERROR.getCode(), "秒杀订单库存尚未扣减完成，暂不可支付");
        }
        SeckillOrderPayInfoVO vo = new SeckillOrderPayInfoVO();
        vo.setOrderNo(order.getOrderNo());
        vo.setUserId(order.getUserId());
        vo.setPayAmount(order.getSeckillPrice().multiply(
                java.math.BigDecimal.valueOf(order.getQuantity() == null ? 1 : order.getQuantity())));
        vo.setStatus(order.getStatus());
        return vo;
    }

    /** 支付成功（向后兼容未传 payNo 的调用） */
    public void pay(String orderNo) {
        pay(orderNo, null);
    }

    /**
     * 支付成功：0→1（要求 stock_deducted=1）并记录 pay_no。
     * <ul>
     *   <li>已由同一 payNo 支付成功 → 幂等返回；</li>
     *   <li>已由其他 payNo 支付成功 → 抛 {@link ResultCode#ORDER_PAY_CONFLICT}，触发支付侧自动退款；</li>
     *   <li>库存未扣减完成 / 已取消 / 已退款 → 抛 {@link ResultCode#ORDER_STATUS_ERROR}，触发支付侧自动退款。</li>
     * </ul>
     */
    public void pay(String orderNo, String payNo) {
        String normalizedPayNo = (payNo == null || payNo.isBlank()) ? null : payNo.trim();
        if (orderMapper.markPaid(orderNo, normalizedPayNo) > 0) {
            return;
        }
        SeckillOrder order = orderMapper.findByOrderNo(orderNo);
        if (order == null) {
            throw new BusinessException(ResultCode.ORDER_NOT_FOUND.getCode(), "秒杀订单不存在");
        }
        if (Integer.valueOf(SeckillOrder.PAID).equals(order.getStatus())) {
            if (normalizedPayNo != null) {
                if (normalizedPayNo.equals(order.getPayNo())) {
                    return;
                }
                throw new BusinessException(ResultCode.ORDER_PAY_CONFLICT.getCode(), "秒杀订单已由其他支付单支付");
            }
            if (order.getPayNo() == null) {
                return;
            }
            throw new BusinessException(ResultCode.ORDER_PAY_CONFLICT.getCode(), "秒杀订单已由其他支付单支付");
        }
        if (Integer.valueOf(SeckillOrder.PENDING).equals(order.getStatus()) && !isStockDeducted(order)) {
            throw new BusinessException(ResultCode.ORDER_STATUS_ERROR.getCode(), "秒杀订单库存尚未扣减完成，不可支付");
        }
        throw new BusinessException(ResultCode.ORDER_STATUS_ERROR.getCode(), "秒杀订单状态不允许支付");
    }

    /**
     * 取消待支付订单并回补：Redis 库存在请求阶段已扣，必须回补；
     * 真实 SKU 库存只有确实扣过（stock_deducted=1）才回补，避免把没扣的加回去。
     *
     * @return true=本次真正取消；false=订单不存在或已不是待支付
     */
    public boolean cancel(String orderNo, String reason) {
        SeckillOrder order = orderMapper.findByOrderNo(orderNo);
        if (order == null) {
            throw new BusinessException(ResultCode.ORDER_NOT_FOUND.getCode(), "秒杀订单不存在");
        }
        if (!Integer.valueOf(SeckillOrder.PENDING).equals(order.getStatus())) {
            return false;
        }
        if (orderMapper.markCanceled(orderNo, reason) == 0) {
            return false;
        }
        compensate(order, isStockDeducted(order));
        log.info("秒杀订单已取消: orderNo={}, reason={}", orderNo, reason);
        return true;
    }

    /** 消费端真实库存扣减失败：只回补 Redis（SKU 从未扣成功） */
    public void cancelAfterStockDeductFailed(String orderNo) {
        SeckillOrder order = orderMapper.findByOrderNo(orderNo);
        if (order == null || !Integer.valueOf(SeckillOrder.PENDING).equals(order.getStatus())) {
            return;
        }
        if (orderMapper.markCanceled(orderNo, "真实库存扣减失败") == 0) {
            return;
        }
        compensate(order, false);
        log.error("秒杀订单因真实库存扣减失败被取消并回补 Redis: orderNo={}", orderNo);
    }

    /** 退款：1→3，幂等；库存已经真实扣过，回补 Redis + SKU */
    public void refund(String orderNo) {
        SeckillOrder order = orderMapper.findByOrderNo(orderNo);
        if (order == null) {
            throw new BusinessException(ResultCode.ORDER_NOT_FOUND.getCode(), "秒杀订单不存在");
        }
        if (Integer.valueOf(SeckillOrder.REFUNDED).equals(order.getStatus())) {
            return;
        }
        if (orderMapper.markRefunded(orderNo) == 0) {
            throw new BusinessException(ResultCode.ORDER_STATUS_ERROR.getCode(), "秒杀订单状态不允许退款");
        }
        compensate(order, isStockDeducted(order));
        log.info("秒杀订单已退款: orderNo={}", orderNo);
    }

    /**
     * 对账任务：每秒（默认 60s）处理两类异常单。
     * 1) 待支付且超过 expire_time —— 延迟取消消息可能丢了；
     * 2) 建单 5 分钟仍未扣真实库存 —— 消费端重试已耗尽（DLQ），不会再回来。
     */
    @Scheduled(fixedDelayString = "${seckill.reconcile.delay-ms:60000}")
    public void reconcile() {
        for (SeckillOrder order : orderMapper.findExpiredPending(reconcileBatchSize)) {
            try {
                cancel(order.getOrderNo(), "支付超时，系统自动取消");
            } catch (Exception e) {
                log.error("[reconcile] 超时取消失败: orderNo={}", order.getOrderNo(), e);
            }
        }
        List<SeckillOrder> stuck = orderMapper.findStuckWithoutDeduction(reconcileBatchSize);
        for (SeckillOrder order : stuck) {
            try {
                cancelAfterStockDeductFailed(order.getOrderNo());
            } catch (Exception e) {
                log.error("[reconcile] 未扣库存订单补偿失败: orderNo={}", order.getOrderNo(), e);
            }
        }
        if (!stuck.isEmpty()) {
            log.info("[reconcile] 本轮处理未扣库存订单 {} 条", stuck.size());
        }
    }

    private boolean isStockDeducted(SeckillOrder order) {
        return Integer.valueOf(1).equals(order.getStockDeducted());
    }

    /**
     * 回补库存：通过原子 Lua 脚本在 Redis 库存 key 仍在有效期内时回加；restoreSku=true 时携带 orderNo 幂等回补真实 SKU 库存。
     *
     * <p>注意：此处<b>不删除</b> Redis 的 {@code seckill:limit} 标记。
     * 数据库 {@code t_seckill_order} 存在 {@code uk_user_activity_sku (user_id, activity_id, sku_id)} 唯一约束，
     * 已建单后取消/退款若放开 Redis 限购，用户重抢会再次扣减 Redis 库存，但消费端查到旧单会跳过建单，
     * 导致 Redis 库存永久泄漏。保留限购标记既保证缓存与数据库约束一致，也防止反复下单取消恶意占库存。
     */
    private void compensate(SeckillOrder order, boolean restoreSku) {
        String stockKey = STOCK_PREFIX + order.getActivityId() + ":" + order.getSkuId();
        int qty = (order.getQuantity() == null || order.getQuantity() <= 0) ? 1 : order.getQuantity();
        try {
            // 原子 Lua 回补：活动结束后 stock key 已过期时不回写，避免制造无 TTL 的脏 key
            redisTemplate.execute(SeckillRedisScripts.RESTORE_STOCK_SCRIPT,
                    Collections.singletonList(stockKey), String.valueOf(qty));
        } catch (Exception e) {
            log.error("回补 Redis 失败，需人工核对: orderNo={}", order.getOrderNo(), e);
        }
        if (!restoreSku) {
            return;
        }
        try {
            productFeignClient.restoreStock(order.getSkuId(), qty, order.getOrderNo());
        } catch (Exception e) {
            log.error("回补真实库存失败，需对账: orderNo={}, skuId={}", order.getOrderNo(), order.getSkuId(), e);
        }
    }
}
