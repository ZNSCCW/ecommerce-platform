package com.ecommerce.product.controller;

import com.ecommerce.common.Result;
import com.ecommerce.product.entity.Sku;
import com.ecommerce.product.service.ProductService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/**
 * 商品服务内部接口，统一收敛在 {@code /internal/product/**}：
 * <ul>
 *   <li>网关不路由 {@code /internal/**}，且 {@code GatewayAuthFilter} 对含 {@code /internal/} 路径硬拒绝 403；</li>
 *   <li>服务侧由 {@code InternalApiKeyFilter} 校验 {@code X-Internal-Token} 并授予 {@code ROLE_INTERNAL}。</li>
 * </ul>
 */
@RestController
@RequestMapping("/internal/product")
@RequiredArgsConstructor
public class InternalProductController {

    private final ProductService productService;

    @PutMapping("/sku/stock/deduct")
    public Result<Boolean> deductStock(@RequestParam("skuId") Long skuId,
                                       @RequestParam("quantity") Integer quantity,
                                       @RequestParam(value = "orderNo", required = false) String orderNo) {
        return Result.success(productService.deductStock(skuId, quantity, orderNo));
    }

    @PutMapping("/sku/stock/restore")
    public Result<Boolean> restoreStock(@RequestParam("skuId") Long skuId,
                                        @RequestParam("quantity") Integer quantity,
                                        @RequestParam(value = "orderNo", required = false) String orderNo) {
        return Result.success(productService.restoreStock(skuId, quantity, orderNo));
    }

    /**
     * 内部接口：按 ID 查询 SKU（订单服务取真实价格/名称用）
     */
    @GetMapping("/sku/{id}")
    public Result<Sku> getSkuInternal(@PathVariable("id") Long id) {
        return Result.success(productService.getSkuById(id));
    }
}
