package com.ecommerce.product.controller;

import com.ecommerce.common.Result;
import com.ecommerce.product.dto.ProductSearchRequest;
import com.ecommerce.product.dto.SearchResult;
import com.ecommerce.product.service.SearchService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/product/search")
@RequiredArgsConstructor
public class SearchController {

    private final SearchService searchService;

    @PostMapping
    public Result<SearchResult> search(@Valid @RequestBody ProductSearchRequest request) {
        return Result.success(searchService.search(request));
    }

    /** 重建索引是管理动作，GET 只是历史遗留（会改 ES 状态，不是幂等读） */
    @GetMapping("/rebuild-index")
    @PreAuthorize("hasRole('ADMIN')")
    public Result<Void> rebuildIndex() {
        searchService.createIndex();
        return Result.success();
    }
}
