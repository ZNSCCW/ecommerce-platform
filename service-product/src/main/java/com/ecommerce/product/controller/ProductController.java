package com.ecommerce.product.controller;

import com.baomidou.mybatisplus.core.metadata.IPage;
import com.ecommerce.common.Result;
import com.ecommerce.product.dto.SpuPageRequest;
import com.ecommerce.product.dto.SpuVO;
import com.ecommerce.product.entity.Category;
import com.ecommerce.product.entity.Sku;
import com.ecommerce.product.entity.Spu;
import com.ecommerce.product.service.ProductService;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

import java.util.List;

/**
 * 商品接口。
 *
 * <p>读接口匿名开放；写接口不仅要求登录，还要求 ADMIN 角色。
 * 原实现只校验 authenticated()，任意注册用户都能删光商品——RBAC 形同摆设。
 */
@RestController
@RequestMapping("/api/product")
@RequiredArgsConstructor
public class ProductController {

    private final ProductService productService;

    // ==================== SPU ====================

    @GetMapping("/spu/page")
    public Result<IPage<Spu>> page(SpuPageRequest request) {
        return Result.success(productService.page(request));
    }

    @GetMapping("/spu/{id}")
    public Result<SpuVO> getDetail(@PathVariable Long id) {
        return Result.success(productService.getSpuDetail(id));
    }

    @PostMapping("/spu")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Long> create(@jakarta.validation.Valid @RequestBody Spu spu) {
        return Result.success(productService.createSpu(spu));
    }

    @PutMapping("/spu")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Void> update(@jakarta.validation.Valid @RequestBody Spu spu) {
        productService.updateSpu(spu);
        return Result.success();
    }

    @DeleteMapping("/spu/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Void> delete(@PathVariable Long id) {
        productService.deleteSpu(id);
        return Result.success();
    }

    @PutMapping("/spu/{id}/status")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Void> toggleStatus(@PathVariable Long id, @RequestParam Integer status) {
        productService.toggleStatus(id, status);
        return Result.success();
    }

    // ==================== SKU ====================

    @GetMapping("/sku/spu/{spuId}")
    public Result<List<Sku>> getSkus(@PathVariable Long spuId) {
        return Result.success(productService.getSkusBySpuId(spuId));
    }

    @PostMapping("/sku")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Long> createSku(@jakarta.validation.Valid @RequestBody Sku sku) {
        return Result.success(productService.createSku(sku));
    }

    @PutMapping("/sku")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Void> updateSku(@jakarta.validation.Valid @RequestBody Sku sku) {
        productService.updateSku(sku);
        return Result.success();
    }

    @DeleteMapping("/sku/{id}")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Void> deleteSku(@PathVariable Long id) {
        productService.deleteSku(id);
        return Result.success();
    }

    // ==================== 分类 ====================

    @GetMapping("/category/tree")
    public Result<List<Category>> categoryTree() {
        return Result.success(productService.getCategoryTree());
    }

    @GetMapping("/category/{id}")
    public Result<Category> getCategory(@PathVariable Long id) {
        return Result.success(productService.getCategoryById(id));
    }
}
