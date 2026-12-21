package com.ecommerce.order.feign;

import com.ecommerce.common.Result;
import com.ecommerce.order.dto.SkuDTO;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * 调用商品服务的内部 Feign 接口（统一收敛在 /internal/product，网关不可达且要求 X-Internal-Token）
 */
@FeignClient(name = "service-product", path = "/internal/product")
public interface ProductFeignClient {

    @PutMapping("/sku/stock/deduct")
    Result<Boolean> deductStock(@RequestParam("skuId") Long skuId,
                                 @RequestParam("quantity") Integer quantity);

    @PutMapping("/sku/stock/restore")
    Result<Boolean> restoreStock(@RequestParam("skuId") Long skuId,
                                  @RequestParam("quantity") Integer quantity);

    /**
     * 内部接口：获取 SKU 真实价格/名称/图片（下单时使用，避免订单金额写死）
     */
    @GetMapping("/sku/{id}")
    Result<SkuDTO> getSku(@PathVariable("id") Long skuId);
}
