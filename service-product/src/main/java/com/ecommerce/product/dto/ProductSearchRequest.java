package com.ecommerce.product.dto;

import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import lombok.Data;

/**
 * 商品搜索请求
 */
@Data
public class ProductSearchRequest {

    private String keyword;

    private Long categoryId;

    @DecimalMin(value = "0.0", message = "最低价格不能小于 0")
    private Double minPrice;

    @DecimalMin(value = "0.0", message = "最高价格不能小于 0")
    private Double maxPrice;

    private String sortBy;  // price_asc, price_desc, sale_desc

    @NotNull(message = "页码不能为空")
    @Min(value = 1, message = "页码不能小于 1")
    @Max(value = 100, message = "页码不能超过 100")
    private Integer page = 1;

    @NotNull(message = "每页数量不能为空")
    @Min(value = 1, message = "每页数量不能小于 1")
    @Max(value = 100, message = "每页数量不能超过 100")
    private Integer size = 20;
}
