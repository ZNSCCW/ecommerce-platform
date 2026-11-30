package com.ecommerce.order.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.ecommerce.common.Result;
import com.ecommerce.order.dto.CreateOrderRequest;
import com.ecommerce.order.dto.OrderPageRequest;
import com.ecommerce.order.dto.OrderVO;
import com.ecommerce.order.entity.Order;
import com.ecommerce.order.service.OrderService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * 订单对外接口（都需要登录）。
 *
 * <p>注意：这里不再暴露任何"把订单改成已支付"的接口。
 * 支付状态只能由支付服务在验签通过后，通过 /internal/order/** + X-Internal-Token 修改。
 */
@RestController
@RequestMapping("/api/order")
@RequiredArgsConstructor
public class OrderController {

    private final OrderService orderService;

    /**
     * 创建订单。
     *
     * <p>Idempotency-Key 可选但强烈建议：同一个 key 重复提交只会创建一笔订单。
     * 客户端可用 UUID，重试时复用同一个值。
     */
    @PostMapping
    public Result<OrderVO> create(@RequestAttribute("userId") Long userId,
                                  @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
                                  @Valid @RequestBody CreateOrderRequest request) {
        return Result.success(orderService.createOrder(userId, request, idempotencyKey));
    }

    /**
     * 订单详情
     */
    @GetMapping("/{id}")
    public Result<OrderVO> detail(@RequestAttribute("userId") Long userId,
                                   @PathVariable Long id) {
        return Result.success(orderService.getOrderDetail(id, userId));
    }

    /**
     * 我的订单列表
     */
    @GetMapping("/page")
    public Result<IPage<Order>> page(@RequestAttribute("userId") Long userId,
                                      @Valid OrderPageRequest request) {
        return Result.success(orderService.page(userId, request));
    }

    /**
     * 取消订单
     */
    @PostMapping("/{id}/cancel")
    public Result<Void> cancel(@RequestAttribute("userId") Long userId,
                                @PathVariable Long id,
                                @RequestParam(required = false) String reason) {
        orderService.cancel(id, userId, reason);
        return Result.success();
    }
}
