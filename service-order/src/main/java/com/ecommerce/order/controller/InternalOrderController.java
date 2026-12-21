package com.ecommerce.order.controller;

import com.ecommerce.common.Result;
import com.ecommerce.order.dto.OrderPayInfoVO;
import com.ecommerce.order.service.OrderService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * 订单服务的内部接口，只允许携带 X-Internal-Token 的服务调用。
 *
 * <p>路径故意放在 {@code /internal/**}：网关没有这条路由，公网进不来；
 * 服务端由 {@code InternalApiKeyFilter} 校验共享密钥（见 service-order 的 SecurityConfig）。
 *
 * <p>原实现把这两个接口放在 {@code /api/order/**} 下并 permitAll，
 * 任何登录用户都能把任意订单改成"已支付"，属于越权。
 */
@RestController
@RequestMapping("/internal/order")
@RequiredArgsConstructor
public class InternalOrderController {

    private final OrderService orderService;

    /** 支付回调成功后由支付服务调用（透传 payNo 区分同单幂等与重复支付冲突） */
    @PostMapping("/pay-by-order-no")
    public Result<Void> payByOrderNo(@RequestParam("orderNo") String orderNo,
                                     @RequestParam(value = "payNo", required = false) String payNo) {
        orderService.payByOrderNo(orderNo, payNo);
        return Result.success();
    }

    /** 支付前校验：订单是否存在、属于谁、金额多少、当前状态 */
    @GetMapping("/by-no/{orderNo}")
    public Result<OrderPayInfoVO> getByOrderNo(@PathVariable("orderNo") String orderNo) {
        return Result.success(orderService.getPayInfo(orderNo));
    }

    /** 退款：已支付未发货订单 → 已退款，并回补库存 */
    @PostMapping("/refund-by-order-no")
    public Result<Void> refundByOrderNo(@RequestParam("orderNo") String orderNo) {
        orderService.refundByOrderNo(orderNo);
        return Result.success();
    }
}
