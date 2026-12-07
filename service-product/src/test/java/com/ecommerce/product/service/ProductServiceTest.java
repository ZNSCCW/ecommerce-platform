package com.ecommerce.product.service;

import com.ecommerce.common.BusinessException;
import com.ecommerce.common.ResultCode;
import com.ecommerce.product.dto.SpuVO;
import com.ecommerce.product.mapper.CategoryMapper;
import com.ecommerce.product.mapper.SkuMapper;
import com.ecommerce.product.mapper.SpuMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link ProductService} 库存扣减/恢复单元测试（纯 Mockito，不加载 Spring、不连 Redis/ES/MySQL）。
 *
 * <p>重点：缓存 key 是 <b>spuId</b> 而不是 skuId，扣减成功后必须用 skuId 反查出 spuId 再失效缓存，
 * 否则 SPU 详情里的库存会一直脏到 TTL 过期。
 */
@ExtendWith(MockitoExtension.class)
class ProductServiceTest {

    /** 构造参数顺序：spuMapper, skuMapper, categoryMapper, cacheService, searchService */
    @Mock
    private SpuMapper spuMapper;
    @Mock
    private SkuMapper skuMapper;
    @Mock
    private CategoryMapper categoryMapper;
    @Mock
    private ProductCacheService cacheService;
    @Mock
    private SearchService searchService;

    @InjectMocks
    private ProductService productService;

    @Test
    void deductStockShouldEvictCacheWithSpuId() {
        when(skuMapper.updateStock(1L, 2)).thenReturn(1);
        when(skuMapper.findSpuIdById(1L)).thenReturn(9L);

        assertThat(productService.deductStock(1L, 2)).isTrue();

        // 缓存 key 是 spuId(9)，不是 skuId(1)
        verify(cacheService).evictSpuCache(9L);
        verify(cacheService, never()).evictSpuCache(1L);
    }

    @Test
    void deductStockShouldReturnFalseAndNotEvictCacheWhenStockNotEnough() {
        when(skuMapper.updateStock(1L, 5)).thenReturn(0);

        assertThat(productService.deductStock(1L, 5)).isFalse();

        // 扣减失败：不查 spuId，也不动缓存
        verify(skuMapper, never()).findSpuIdById(any());
        verifyNoInteractions(cacheService);
    }

    @Test
    void restoreStockShouldEvictCacheWithSpuId() {
        when(skuMapper.restoreStock(1L, 2)).thenReturn(1);
        when(skuMapper.findSpuIdById(1L)).thenReturn(9L);

        assertThat(productService.restoreStock(1L, 2)).isTrue();

        verify(cacheService).evictSpuCache(9L);
        verify(cacheService, never()).evictSpuCache(1L);
    }

    @Test
    void restoreStockShouldReturnFalseAndNotEvictCacheWhenUpdateFailed() {
        when(skuMapper.restoreStock(1L, 2)).thenReturn(0);

        assertThat(productService.restoreStock(1L, 2)).isFalse();

        verify(skuMapper, never()).findSpuIdById(any());
        verifyNoInteractions(cacheService);
    }

    @Test
    void getSpuDetailShouldThrowNotFoundWithoutLockOrDbWhenNullCacheHit() {
        when(cacheService.lookupSpuCache(999L)).thenReturn(ProductCacheService.CacheResult.nullHit());

        assertThatThrownBy(() -> productService.getSpuDetail(999L))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ResultCode.PRODUCT_NOT_FOUND.getCode()));

        verify(cacheService, never()).loadWithLock(any());
        verifyNoInteractions(spuMapper);
    }

    @Test
    void getSpuDetailShouldNotHitDbAgainWhenLoadWithLockReturnsNullHit() {
        when(cacheService.lookupSpuCache(999L)).thenReturn(ProductCacheService.CacheResult.miss());
        when(cacheService.loadWithLock(999L)).thenReturn(ProductCacheService.CacheResult.nullHit());

        assertThatThrownBy(() -> productService.getSpuDetail(999L))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ResultCode.PRODUCT_NOT_FOUND.getCode()));

        verifyNoInteractions(spuMapper);
    }

    @Test
    void getSpuDetailShouldReturnCachedValueDirectlyOnHit() {
        SpuVO vo = new SpuVO();
        vo.setId(1L);
        when(cacheService.lookupSpuCache(1L)).thenReturn(ProductCacheService.CacheResult.hit(vo));

        assertThat(productService.getSpuDetail(1L)).isSameAs(vo);

        verify(cacheService, never()).loadWithLock(any());
        verifyNoInteractions(spuMapper);
    }
}
