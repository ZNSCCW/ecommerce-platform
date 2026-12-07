package com.ecommerce.product.service;

import com.ecommerce.common.BusinessException;
import com.ecommerce.common.ResultCode;
import com.ecommerce.product.dto.SpuVO;
import com.ecommerce.product.entity.Spu;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link ProductCacheService} 单元测试：验证空值缓存防穿透与下架商品拦截。
 */
@ExtendWith(MockitoExtension.class)
class ProductCacheServiceTest {

    @Mock
    private RedisTemplate<String, Object> redisTemplate;
    @Mock
    private ValueOperations<String, Object> valueOperations;
    @Mock
    private RedissonClient redissonClient;
    @Mock
    private RLock lock;
    @Mock
    private ProductService productService;

    private ProductCacheService cacheService;

    @BeforeEach
    void setUp() {
        cacheService = new ProductCacheService(redisTemplate, redissonClient, productService);
    }

    @Test
    void lookupSpuCacheShouldReturnNullHitWhenSentinelCached() {
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("product:spu:999")).thenReturn("null");

        ProductCacheService.CacheResult result = cacheService.lookupSpuCache(999L);

        assertThat(result.isNullHit()).isTrue();
        assertThat(result.isHit()).isFalse();
        assertThat(result.isMiss()).isFalse();
    }

    @Test
    void loadWithLockShouldReturnNullHitAndSetNullCacheWhenSpuMissing() throws InterruptedException {
        when(redissonClient.getLock("lock:product:spu:999")).thenReturn(lock);
        when(lock.tryLock(3, 10, TimeUnit.SECONDS)).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("product:spu:999")).thenReturn(null);
        when(productService.getSpuDetailInternal(999L)).thenReturn(null);

        ProductCacheService.CacheResult result = cacheService.loadWithLock(999L);

        assertThat(result.isNullHit()).isTrue();
        verify(valueOperations).set("product:spu:999", "null", 60, TimeUnit.SECONDS);
        verify(lock).unlock();
    }

    @Test
    void loadWithLockShouldRejectOffShelfSpuWithoutCaching() throws InterruptedException {
        Spu offShelf = new Spu();
        offShelf.setId(10L);
        offShelf.setStatus(0);

        when(redissonClient.getLock("lock:product:spu:10")).thenReturn(lock);
        when(lock.tryLock(3, 10, TimeUnit.SECONDS)).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        when(valueOperations.get("product:spu:10")).thenReturn(null);
        when(productService.getSpuDetailInternal(10L)).thenReturn(offShelf);

        assertThatThrownBy(() -> cacheService.loadWithLock(10L))
                .isInstanceOfSatisfying(BusinessException.class,
                        ex -> assertThat(ex.getCode()).isEqualTo(ResultCode.PRODUCT_SOLD_OUT.getCode()));

        verify(productService, never()).buildSpuVO(any());
        verify(valueOperations, never()).set(eq("product:spu:10"), any(SpuVO.class), anyLong(), eq(TimeUnit.SECONDS));
        verify(lock).unlock();
    }
}
