package com.ecommerce.payment.feign;

import com.ecommerce.common.Result;
import com.ecommerce.payment.dto.SeckillOrderPayInfoDTO;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * 秒杀服务的内部接口。秒杀单与普通订单分表，支付服务按 order_source 路由。
 */
@FeignClient(name = "service-seckill", path = "/internal/seckill")
public interface SeckillFeignClient {

    @GetMapping("/orders/by-no/{orderNo}")
    Result<SeckillOrderPayInfoDTO> getByOrderNo(@PathVariable("orderNo") String orderNo);

    @PostMapping("/orders/{orderNo}/pay")
    Result<Void> payByOrderNo(@PathVariable("orderNo") String orderNo,
                              @RequestParam(value = "payNo", required = false) String payNo);

    @PostMapping("/orders/{orderNo}/refund")
    Result<Void> refundByOrderNo(@PathVariable("orderNo") String orderNo);
}
