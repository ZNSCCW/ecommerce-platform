package com.ecommerce.order.service;

import cn.hutool.core.bean.BeanUtil;
import cn.hutool.core.lang.Snowflake;
import cn.hutool.core.util.IdUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ecommerce.common.BusinessException;
import com.ecommerce.common.Result;
import com.ecommerce.common.ResultCode;
import com.ecommerce.order.domain.OrderStateMachine;
import com.ecommerce.order.dto.*;
import com.ecommerce.order.entity.Order;
import com.ecommerce.order.entity.OrderItem;
import com.ecommerce.order.feign.ProductFeignClient;
import com.ecommerce.order.mapper.OrderItemMapper;
import com.ecommerce.order.mapper.OrderMapper;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 订单服务核心逻辑。
 *
 * <p>事务边界：远程调用（Feign 扣库存/取价格、MQ 发消息）在事务外，
 * 本地多表写操作全部委托给 {@link OrderTxService}（跨 Bean 调用才会走代理）。
 *
 * <p>一致性：
 * <ul>
 *   <li>库存扣到一半失败 → 回滚已扣部分；</li>
 *   <li>本地建单失败 → 回滚库存；</li>
 *   <li>延迟取消消息发送失败 → 立即取消订单并回滚库存，避免"永远不超时"的挂单；</li>
 *   <li>带 Idempotency-Key 重复提交 → 返回首次创建的订单，不重复扣库存。</li>
 * </ul>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderService {

    /** RocketMQ 延迟等级 16 = 30 分钟 */
    private static final int DELAY_LEVEL_30MIN = 16;
    private static final long DELAY_SEND_TIMEOUT_MS = 3_000L;
    private static final long ORDER_EXPIRE_MINUTES = 30L;

    @Value("${snowflake.worker-id:${SNOWFLAKE_WORKER_ID:1}}")
    private long workerId = 1L;

    @Value("${snowflake.datacenter-id:${SNOWFLAKE_DATACENTER_ID:1}}")
    private long datacenterId = 1L;

    private volatile Snowflake snowflake;

    private final OrderMapper orderMapper;
    private final OrderItemMapper orderItemMapper;
    private final ProductFeignClient productFeignClient;
    private final RocketMQTemplate rocketMQTemplate;
    private final OrderTxService orderTxService;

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

    // ==================== 下单 ====================

    public OrderVO createOrder(Long userId, CreateOrderRequest request, String idempotencyKey) {
        String key = normalizeIdempotencyKey(idempotencyKey);

        // 1. 幂等：同一个 key 直接回放首次结果，避免双击产生两笔订单、两次扣库存
        Order existing = findByIdempotencyKey(userId, key);
        if (existing != null) {
            log.info("幂等命中，返回已有订单: userId={}, key={}, orderNo={}", userId, key, existing.getOrderNo());
            return buildOrderVO(existing);
        }

        // 2. 取 SKU 真实价格/名称（远程调用放事务外）
        Map<Long, SkuDTO> skuCache = new HashMap<>();
        List<OrderItem> items = new ArrayList<>(request.getItems().size());
        BigDecimal total = BigDecimal.ZERO;
        for (CreateOrderRequest.OrderItemRequest req : request.getItems()) {
            SkuDTO sku = fetchSku(req.getSkuId(), skuCache);
            OrderItem item = buildOrderItem(sku, req.getQuantity());
            items.add(item);
            total = total.add(item.getSubtotal());
        }

        List<OrderItem> deducted = new ArrayList<>(items.size());
        boolean persisted = false;
        try {
            // 3. 扣库存（逐个扣，失败回滚已扣部分）
            for (OrderItem item : items) {
                deductStock(item, deducted);
            }

            // 4. 本地事务：订单主表 + 明细（失败时整体回滚）
            Order order = buildOrder(userId, total, request.getRemark(), key);
            orderTxService.create(order, items);
            persisted = true;

            // 5. 延迟取消消息必须在事务提交后发；发送失败立即取消并回补库存
            try {
                sendTimeoutMessage(order.getId());
            } catch (Exception e) {
                log.error("延迟取消消息发送失败，立即取消订单: orderNo={}", order.getOrderNo(), e);
                cancelExpired(order.getId());
                throw new BusinessException(ResultCode.FAILED.getCode(), "下单失败，请重试");
            }

            log.info("订单创建成功: orderNo={}, userId={}, amount={}", order.getOrderNo(), userId, total);
            return buildOrderVO(order);
        } catch (DuplicateKeyException dup) {
            // 并发重复请求撞上 (user_id, request_id) 唯一索引：本次库存要还回去
            restoreStock(deducted);
            Order created = findByIdempotencyKey(userId, key);
            if (created != null) {
                return buildOrderVO(created);
            }
            throw new BusinessException(ResultCode.FAILED.getCode(), "重复下单");
        } catch (BusinessException e) {
            if (!persisted) {
                restoreStock(deducted);
            }
            throw e;
        } catch (Exception e) {
            if (!persisted) {
                restoreStock(deducted);
            }
            log.error("创建订单失败: userId={}", userId, e);
            throw new BusinessException(ResultCode.FAILED.getCode(), "下单失败");
        }
    }

    private Order findByIdempotencyKey(Long userId, String idempotencyKey) {
        if (idempotencyKey == null) {
            return null;
        }
        return orderMapper.findByUserIdAndRequestId(userId, idempotencyKey);
    }

    /**
     * 空串/纯空格必须归一成 null：唯一索引 (user_id, request_id) 对 NULL 不去重，
     * 但如果存成 ""，所有不带 key 的请求会互相冲突，第二单直接 400。
     */
    private String normalizeIdempotencyKey(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String key = raw.trim();
        if (key.length() > 64) {
            throw new BusinessException(400, "Idempotency-Key 长度不能超过 64");
        }
        return key;
    }

    private void deductStock(OrderItem item, List<OrderItem> deducted) {
        Result<Boolean> result = productFeignClient.deductStock(item.getSkuId(), item.getQuantity());
        if (result == null || !Boolean.TRUE.equals(result.getData())) {
            throw new BusinessException(ResultCode.STOCK_NOT_ENOUGH);
        }
        deducted.add(item);
    }

    private Order buildOrder(Long userId, BigDecimal total, String remark, String idempotencyKey) {
        Order order = new Order();
        order.setOrderNo(String.valueOf(snowflake().nextId()));
        order.setUserId(userId);
        order.setStatus(OrderStateMachine.PENDING);
        order.setExpireTime(LocalDateTime.now().plusMinutes(ORDER_EXPIRE_MINUTES));
        order.setTotalAmount(total);
        order.setPayAmount(total);
        order.setRemark(remark);
        order.setRequestId(idempotencyKey);
        return order;
    }

    private OrderItem buildOrderItem(SkuDTO sku, Integer quantity) {
        OrderItem item = new OrderItem();
        item.setSkuId(sku.getId());
        item.setSkuName(sku.getName());
        item.setSkuImage(sku.getImage());
        item.setPrice(sku.getPrice());
        item.setQuantity(quantity);
        item.setSubtotal(sku.getPrice().multiply(BigDecimal.valueOf(quantity)));
        return item;
    }

    private SkuDTO fetchSku(Long skuId, Map<Long, SkuDTO> cache) {
        SkuDTO cached = cache.get(skuId);
        if (cached != null) {
            return cached;
        }
        Result<SkuDTO> r = productFeignClient.getSku(skuId);
        if (r == null || r.getData() == null) {
            throw new BusinessException(ResultCode.PRODUCT_NOT_FOUND);
        }
        cache.put(skuId, r.getData());
        return r.getData();
    }

    private void sendTimeoutMessage(Long orderId) {
        rocketMQTemplate.syncSend("order-cancel-topic",
                MessageBuilder.withPayload(String.valueOf(orderId)).build(),
                DELAY_SEND_TIMEOUT_MS,
                DELAY_LEVEL_30MIN);
    }

    // ==================== 取消 / 支付 ====================

    public void cancel(Long orderId, Long userId, String reason) {
        Order order = orderMapper.selectById(orderId);
        if (order == null) {
            throw new BusinessException(ResultCode.ORDER_NOT_FOUND);
        }
        if (!order.getUserId().equals(userId)) {
            throw new BusinessException(ResultCode.FORBIDDEN);
        }
        if (!orderTxService.cancelPending(orderId, reason)) {
            throw new BusinessException(ResultCode.ORDER_STATUS_ERROR);
        }
        restoreStockByOrder(orderId);
    }

    public void cancelExpired(Long orderId) {
        // 只有真正把状态从「待支付」改成「已取消」才回滚库存，
        // 否则已支付/已取消的订单再走一遍 restoreStock 会把库存越加越多
        if (!orderTxService.cancelPending(orderId, "支付超时，系统自动取消")) {
            log.debug("超时取消跳过（订单不存在或状态已变更）: orderId={}", orderId);
            return;
        }
        restoreStockByOrder(orderId);
    }

    /** 支付回调：按订单号更新为已支付（向后兼容未传 payNo 的调用） */
    public void payByOrderNo(String orderNo) {
        payByOrderNo(orderNo, null);
    }

    /** 支付回调：按订单号+支付流水号更新为已支付；同 payNo 幂等，异 payNo/非待支付抛业务冲突 */
    public void payByOrderNo(String orderNo, String payNo) {
        Order order = orderMapper.findByOrderNo(orderNo);
        if (order == null) {
            throw new BusinessException(ResultCode.ORDER_NOT_FOUND);
        }
        orderTxService.markPaid(order.getId(), payNo);
    }

    public OrderPayInfoVO getPayInfo(String orderNo) {
        Order order = orderMapper.findByOrderNo(orderNo);
        if (order == null) {
            throw new BusinessException(ResultCode.ORDER_NOT_FOUND);
        }
        OrderPayInfoVO vo = new OrderPayInfoVO();
        vo.setOrderNo(order.getOrderNo());
        vo.setUserId(order.getUserId());
        vo.setPayAmount(order.getPayAmount());
        vo.setStatus(order.getStatus());
        return vo;
    }

    /** 退款：已支付未发货订单 → 已退款，并回补库存 */
    public void refundByOrderNo(String orderNo) {
        if (!orderTxService.refund(orderNo)) {
            return; // 已退款，幂等
        }
        Order order = orderMapper.findByOrderNo(orderNo);
        if (order != null) {
            restoreStockByOrder(order.getId());
        }
    }

    // ==================== 查询 ====================

    public OrderVO getOrderDetail(Long orderId, Long userId) {
        Order order = orderMapper.selectById(orderId);
        if (order == null || !order.getUserId().equals(userId)) {
            throw new BusinessException(ResultCode.ORDER_NOT_FOUND);
        }
        return buildOrderVO(order);
    }

    public IPage<Order> page(Long userId, OrderPageRequest request) {
        Page<Order> page = new Page<>(request.getPage(), request.getSize());
        LambdaQueryWrapper<Order> wrapper = new LambdaQueryWrapper<Order>()
                .eq(Order::getUserId, userId)
                .eq(request.getStatus() != null, Order::getStatus, request.getStatus())
                .orderByDesc(Order::getCreatedAt);
        return orderMapper.selectPage(page, wrapper);
    }

    public String getStatusDesc(Integer status) {
        return OrderStateMachine.describe(status);
    }

    // ==================== 内部方法 ====================

    private void restoreStockByOrder(Long orderId) {
        restoreStock(orderItemMapper.findByOrderId(orderId));
    }

    /** 库存回补：单个失败只记日志，由对账任务兜底，不能因为回补失败丢掉主流程 */
    private void restoreStock(List<OrderItem> items) {
        for (OrderItem item : items) {
            try {
                productFeignClient.restoreStock(item.getSkuId(), item.getQuantity());
            } catch (Exception e) {
                log.error("库存回滚失败，需对账: orderId={}, skuId={}, quantity={}",
                        item.getOrderId(), item.getSkuId(), item.getQuantity(), e);
            }
        }
    }

    private OrderVO buildOrderVO(Order order) {
        OrderVO vo = new OrderVO();
        BeanUtil.copyProperties(order, vo, "items");
        vo.setStatusDesc(OrderStateMachine.describe(order.getStatus()));

        List<OrderItemVO> itemVOS = orderItemMapper.findByOrderId(order.getId()).stream().map(item -> {
            OrderItemVO itemVo = new OrderItemVO();
            BeanUtil.copyProperties(item, itemVo);
            return itemVo;
        }).toList();
        vo.setItems(itemVOS);
        return vo;
    }
}
