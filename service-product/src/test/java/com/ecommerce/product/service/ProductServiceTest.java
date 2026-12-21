package com.ecommerce.product.service;

import com.ecommerce.common.BusinessException;
import com.ecommerce.common.ResultCode;
import com.ecommerce.product.dto.SpuVO;
import com.ecommerce.product.entity.Spu;
import com.ecommerce.product.entity.StockLog;
import com.ecommerce.product.mapper.CategoryMapper;
import com.ecommerce.product.mapper.SkuMapper;
import com.ecommerce.product.mapper.SpuMapper;
import com.ecommerce.product.mapper.StockLogMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link ProductService} 单元测试（纯 Mockito，不加载 Spring、不连 Redis/ES/MySQL）。
 *
 * <p>覆盖：SPU 缓存失效（含事务 afterCommit 延迟删缓存）、quantity &gt; 0 校验、
 * 父 SPU 上架校验（扣减校验/回补不阻断）、按 orderNo 的扣减/回补幂等流水。
 */
@ExtendWith(MockitoExtension.class)
class ProductServiceTest {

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
    @Mock
    private StockLogMapper stockLogMapper;

    @InjectMocks
    private ProductService productService;

    @AfterEach
    void clearTxSync() {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clear();
        }
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }

    @Test
    void deductStockShouldEvictCacheWithSpuId() {
        when(skuMapper.findSpuIdById(1L)).thenReturn(9L);
        when(spuMapper.selectById(9L)).thenReturn(spu(9L, 1));
        when(skuMapper.updateStock(1L, 2)).thenReturn(1);

        assertThat(productService.deductStock(1L, 2)).isTrue();

        // 缓存 key 是 spuId(9)，不是 skuId(1)
        verify(cacheService).evictSpuCache(9L);
        verify(cacheService, never()).evictSpuCache(1L);
    }

    @Test
    void deductStockShouldReturnFalseAndNotEvictCacheWhenStockNotEnough() {
        when(skuMapper.findSpuIdById(1L)).thenReturn(9L);
        when(spuMapper.selectById(9L)).thenReturn(spu(9L, 1));
        when(skuMapper.updateStock(1L, 5)).thenReturn(0);

        assertThat(productService.deductStock(1L, 5)).isFalse();

        verifyNoInteractions(cacheService);
    }

    @Test
    void deductStockShouldRejectNonPositiveQuantity() {
        assertThatThrownBy(() -> productService.deductStock(1L, 0, "O1"))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ResultCode.VALIDATE_FAILED.getCode()));
        assertThatThrownBy(() -> productService.deductStock(1L, -3, "O1"))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ResultCode.VALIDATE_FAILED.getCode()));

        verifyNoInteractions(skuMapper, spuMapper, stockLogMapper, cacheService);
    }

    @Test
    void restoreStockShouldRejectNonPositiveQuantity() {
        assertThatThrownBy(() -> productService.restoreStock(1L, 0, "O1"))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ResultCode.VALIDATE_FAILED.getCode()));
        assertThatThrownBy(() -> productService.restoreStock(1L, -1, "O1"))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ResultCode.VALIDATE_FAILED.getCode()));

        verifyNoInteractions(skuMapper, spuMapper, stockLogMapper, cacheService);
    }

    @Test
    void deductStockShouldReturnFalseWhenParentSpuIsOffShelf() {
        when(skuMapper.findSpuIdById(1L)).thenReturn(9L);
        when(spuMapper.selectById(9L)).thenReturn(spu(9L, 0));

        assertThat(productService.deductStock(1L, 1, "S100")).isFalse();

        verify(skuMapper, never()).updateStock(anyLong(), anyInt());
        verifyNoInteractions(stockLogMapper, cacheService);
    }

    @Test
    void restoreStockShouldSucceedEvenWhenParentSpuIsOffShelf() {
        when(skuMapper.restoreStock(1L, 2)).thenReturn(1);
        when(skuMapper.findSpuIdById(1L)).thenReturn(9L);

        assertThat(productService.restoreStock(1L, 2)).isTrue();

        // 回补不校验父 SPU 上架状态
        verifyNoInteractions(spuMapper);
        verify(cacheService).evictSpuCache(9L);
    }

    @Test
    void deductStockWithOrderNoShouldBeIdempotentWhenLogAlreadyExists() {
        when(skuMapper.findSpuIdById(1L)).thenReturn(9L);
        when(spuMapper.selectById(9L)).thenReturn(spu(9L, 1));
        when(stockLogMapper.findByOrderSkuOp("S100", 1L, StockLog.OP_DEDUCT)).thenReturn(new StockLog());

        assertThat(productService.deductStock(1L, 1, "S100")).isTrue();

        verify(stockLogMapper, never()).insert(any(StockLog.class));
        verify(skuMapper, never()).updateStock(anyLong(), anyInt());
        verifyNoInteractions(cacheService);
    }

    @Test
    void deductStockWithOrderNoShouldBeIdempotentOnConcurrentDuplicateKey() {
        when(skuMapper.findSpuIdById(1L)).thenReturn(9L);
        when(spuMapper.selectById(9L)).thenReturn(spu(9L, 1));
        when(stockLogMapper.findByOrderSkuOp("S100", 1L, StockLog.OP_DEDUCT)).thenReturn(null);
        when(stockLogMapper.insert(any(StockLog.class))).thenThrow(new DuplicateKeyException("dup"));

        assertThat(productService.deductStock(1L, 1, "S100")).isTrue();

        verify(skuMapper, never()).updateStock(anyLong(), anyInt());
        verifyNoInteractions(cacheService);
    }

    @Test
    void deductStockWithOrderNoShouldDeleteLogWhenStockInsufficient() {
        when(skuMapper.findSpuIdById(1L)).thenReturn(9L);
        when(spuMapper.selectById(9L)).thenReturn(spu(9L, 1));
        when(stockLogMapper.findByOrderSkuOp("S100", 1L, StockLog.OP_DEDUCT)).thenReturn(null);
        when(stockLogMapper.insert(any(StockLog.class))).thenReturn(1);
        when(skuMapper.updateStock(1L, 1)).thenReturn(0);

        assertThat(productService.deductStock(1L, 1, "S100")).isFalse();

        verify(stockLogMapper).deleteByOrderSkuOp("S100", 1L, StockLog.OP_DEDUCT);
        verifyNoInteractions(cacheService);
    }

    @Test
    void restoreStockWithOrderNoShouldBeIdempotentOnDuplicateKey() {
        when(stockLogMapper.findByOrderSkuOp("S100", 1L, StockLog.OP_RESTORE)).thenReturn(null);
        when(stockLogMapper.insert(any(StockLog.class))).thenThrow(new DuplicateKeyException("dup"));

        assertThat(productService.restoreStock(1L, 1, "S100")).isTrue();

        verify(skuMapper, never()).restoreStock(anyLong(), anyInt());
        verifyNoInteractions(cacheService);
    }

    @Test
    void deductStockShouldDeferCacheEvictionUntilTransactionAfterCommit() {
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        when(skuMapper.findSpuIdById(1L)).thenReturn(9L);
        when(spuMapper.selectById(9L)).thenReturn(spu(9L, 1));
        when(skuMapper.updateStock(1L, 2)).thenReturn(1);

        assertThat(productService.deductStock(1L, 2)).isTrue();

        // 事务未提交前不得删除缓存
        verify(cacheService, never()).evictSpuCache(anyLong());

        // 模拟事务提交触发 afterCommit
        TransactionSynchronizationManager.getSynchronizations()
                .forEach(TransactionSynchronization::afterCommit);
        verify(cacheService).evictSpuCache(9L);
    }

    @Test
    void updateSpuShouldDeferCacheEvictionUntilAfterCommitAndSkipOnRollback() {
        TransactionSynchronizationManager.initSynchronization();
        TransactionSynchronizationManager.setActualTransactionActive(true);

        Spu spu = spu(9L, 1);
        productService.updateSpu(spu);

        // 事务提交前（或回滚时）缓存不会被误删
        verify(cacheService, never()).evictSpuCache(anyLong());

        TransactionSynchronizationManager.getSynchronizations()
                .forEach(TransactionSynchronization::afterCommit);
        verify(cacheService).evictSpuCache(9L);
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

    private static Spu spu(Long id, Integer status) {
        Spu s = new Spu();
        s.setId(id);
        s.setStatus(status);
        return s;
    }
}
