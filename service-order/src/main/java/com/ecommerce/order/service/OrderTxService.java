package com.ecommerce.order.service;

import com.ecommerce.common.BusinessException;
import com.ecommerce.common.ResultCode;
import com.ecommerce.order.domain.OrderStateMachine;
import com.ecommerce.order.entity.Order;
import com.ecommerce.order.entity.OrderItem;
import com.ecommerce.order.mapper.OrderItemMapper;
import com.ecommerce.order.mapper.OrderMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 订单写操作的<b>事务边界</b>。
 *
 * <p>为什么单独抽一个类：Spring 的 {@code @Transactional} 依赖 AOP 代理，同类内部
 * {@code this.method()} 调用不会经过代理，注解等于没写。原实现把
 * {@code @Transactional} 加在 {@code doCreateOrder} 上、却由 {@code createOrder} 直接调用，
 * 订单主表和明细表实际是逐条自动提交的，第二条明细失败会留下"有单头没明细"的脏数据。
 *
 * <p>拆出来之后：远程调用（扣库存/取价格）留在 OrderService，
 * 本地多表写入全部收敛到这里，事务边界清晰且可测。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OrderTxService {

    private final OrderMapper orderMapper;
    private final OrderItemMapper orderItemMapper;

    /** 插入订单主表 + 明细，任一失败整体回滚 */
    @Transactional
    public Order create(Order order, List<OrderItem> items) {
        orderMapper.insert(order);
        for (OrderItem item : items) {
            item.setOrderId(order.getId());
            orderItemMapper.insert(item);
        }
        return order;
    }

    /**
     * 把待支付订单改成已取消，并记录原因。
     *
     * @return true=本次真正完成了取消；false=订单不存在或已不是待支付
     *         （调用方据此决定是否回滚库存，避免重复回补把库存越加越多）
     */
    @Transactional
    public boolean cancelPending(Long orderId, String reason) {
        Order order = orderMapper.selectById(orderId);
        if (order == null || !Integer.valueOf(OrderStateMachine.PENDING).equals(order.getStatus())) {
            return false;
        }
        int updated = orderMapper.updateStatusWithLock(orderId, OrderStateMachine.PENDING, OrderStateMachine.CANCELED);
        if (updated == 0) {
            return false;
        }
        Order update = new Order();
        update.setId(orderId);
        update.setCancelReason(reason);
        update.setCancelTime(LocalDateTime.now());
        orderMapper.updateById(update);
        return true;
    }

    /** 状态流转（支付/发货/完成），带乐观校验与状态机约束 */
    @Transactional
    public void updateStatus(Long orderId, Integer targetStatus) {
        Order order = orderMapper.selectById(orderId);
        if (order == null) {
            throw new BusinessException(ResultCode.ORDER_NOT_FOUND);
        }
        if (!OrderStateMachine.canTransit(order.getStatus(), targetStatus)) {
            throw new BusinessException(ResultCode.ORDER_STATUS_ERROR);
        }
        int updated = orderMapper.updateStatusWithLock(orderId, order.getStatus(), targetStatus);
        if (updated == 0) {
            // 读取后状态被并发修改，按冲突处理
            throw new BusinessException(ResultCode.ORDER_STATUS_ERROR);
        }
    }

    /**
     * 退款：已支付(1) → 已退款(5)。
     *
     * @return true=本次完成退款；false=已经是已退款（幂等）
     */
    @Transactional
    public boolean refund(String orderNo) {
        Order order = orderMapper.findByOrderNo(orderNo);
        if (order == null) {
            throw new BusinessException(ResultCode.ORDER_NOT_FOUND);
        }
        if (Integer.valueOf(OrderStateMachine.REFUNDED).equals(order.getStatus())) {
            return false;
        }
        if (!OrderStateMachine.canTransit(order.getStatus(), OrderStateMachine.REFUNDED)) {
            throw new BusinessException(ResultCode.ORDER_STATUS_ERROR);
        }
        int updated = orderMapper.updateStatusWithLock(
                order.getId(), order.getStatus(), OrderStateMachine.REFUNDED);
        if (updated == 0) {
            throw new BusinessException(ResultCode.ORDER_STATUS_ERROR);
        }
        return true;
    }
}
