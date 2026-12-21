package com.ecommerce.payment.feign;

import com.ecommerce.common.Result;
import com.ecommerce.payment.dto.OrderPayInfoDTO;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * 调用订单服务的<b>内部</b>接口。
 *
 * <p>路径从 /api/order 改到 /internal/order：网关不路由该前缀，
 * 且服务端要求 X-Internal-Token（由 InternalFeignConfig 自动注入）。
 */
@FeignClient(name = "service-order", path = "/internal/order")
public interface OrderFeignClient {

    @PostMapping("/pay-by-order-no")
    Result<Void> payByOrderNo(@RequestParam("orderNo") String orderNo,
                              @RequestParam(value = "payNo", required = false) String payNo);

    /** 支付前校验订单归属、金额与状态 */
    @GetMapping("/by-no/{orderNo}")
    Result<OrderPayInfoDTO> getByOrderNo(@PathVariable("orderNo") String orderNo);

    /** 退款：已支付订单 → 已退款 */
    @PostMapping("/refund-by-order-no")
    Result<Void> refundByOrderNo(@RequestParam("orderNo") String orderNo);
}
