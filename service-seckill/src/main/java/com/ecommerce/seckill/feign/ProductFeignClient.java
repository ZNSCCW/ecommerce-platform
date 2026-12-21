package com.ecommerce.seckill.feign;

import com.ecommerce.common.Result;
import org.springframework.cloud.openfeign.FeignClient;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * 调用商品服务的内部 Feign 接口（统一收敛在 /internal/product，透传 orderNo 做库存扣减/回补幂等）
 */
@FeignClient(name = "service-product", path = "/internal/product")
public interface ProductFeignClient {

    @PutMapping("/sku/stock/deduct")
    Result<Boolean> deductStock(@RequestParam("skuId") Long skuId,
                                 @RequestParam("quantity") Integer quantity,
                                 @RequestParam(value = "orderNo", required = false) String orderNo);

    @PutMapping("/sku/stock/restore")
    Result<Boolean> restoreStock(@RequestParam("skuId") Long skuId,
                                  @RequestParam("quantity") Integer quantity,
                                  @RequestParam(value = "orderNo", required = false) String orderNo);
}
