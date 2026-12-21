package com.ecommerce.seckill.controller;

import com.ecommerce.common.Result;
import com.ecommerce.seckill.dto.SeckillOrderPayInfoVO;
import com.ecommerce.seckill.service.SeckillOrderService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * 秒杀服务内部接口，只允许携带 X-Internal-Token 的服务调用（网关不路由 /internal/**）。
 * 支付服务用它查询秒杀单、回写支付状态、退款。
 */
@RestController
@RequestMapping("/internal/seckill")
@RequiredArgsConstructor
public class InternalSeckillController {

    private final SeckillOrderService seckillOrderService;

    @GetMapping("/orders/by-no/{orderNo}")
    public Result<SeckillOrderPayInfoVO> getByOrderNo(@PathVariable("orderNo") String orderNo) {
        return Result.success(seckillOrderService.getPayInfo(orderNo));
    }

    @PostMapping("/orders/{orderNo}/pay")
    public Result<Void> pay(@PathVariable("orderNo") String orderNo,
                            @RequestParam(value = "payNo", required = false) String payNo) {
        seckillOrderService.pay(orderNo, payNo);
        return Result.success();
    }

    @PostMapping("/orders/{orderNo}/cancel")
    public Result<Void> cancel(@PathVariable("orderNo") String orderNo,
                               @RequestParam(value = "reason", required = false) String reason) {
        seckillOrderService.cancel(orderNo, reason == null ? "主动取消" : reason);
        return Result.success();
    }

    @PostMapping("/orders/{orderNo}/refund")
    public Result<Void> refund(@PathVariable("orderNo") String orderNo) {
        seckillOrderService.refund(orderNo);
        return Result.success();
    }
}
