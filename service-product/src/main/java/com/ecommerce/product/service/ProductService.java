package com.ecommerce.product.service;

import cn.hutool.core.bean.BeanUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ecommerce.common.BusinessException;
import com.ecommerce.common.ResultCode;
import com.ecommerce.product.dto.SkuVO;
import com.ecommerce.product.dto.SpuPageRequest;
import com.ecommerce.product.dto.SpuVO;
import com.ecommerce.product.entity.Category;
import com.ecommerce.product.entity.Sku;
import com.ecommerce.product.entity.Spu;
import com.ecommerce.product.entity.StockLog;
import com.ecommerce.product.mapper.CategoryMapper;
import com.ecommerce.product.mapper.SkuMapper;
import com.ecommerce.product.mapper.SpuMapper;
import com.ecommerce.product.mapper.StockLogMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class ProductService {

    private final SpuMapper spuMapper;
    private final SkuMapper skuMapper;
    private final CategoryMapper categoryMapper;
    private final ProductCacheService cacheService;
    private final SearchService searchService;
    private final StockLogMapper stockLogMapper;

    // ==================== SPU CRUD ====================

    public IPage<Spu> page(SpuPageRequest request) {
        Page<Spu> page = new Page<>(request.getPage(), request.getSize());
        LambdaQueryWrapper<Spu> wrapper = new LambdaQueryWrapper<Spu>()
                .eq(request.getCategoryId() != null, Spu::getCategoryId, request.getCategoryId())
                .eq(request.getStatus() != null, Spu::getStatus, request.getStatus())
                .like(request.getKeyword() != null && !request.getKeyword().isEmpty(),
                        Spu::getName, request.getKeyword())
                .orderByDesc(Spu::getCreatedAt);
        return spuMapper.selectPage(page, wrapper);
    }

    public SpuVO getSpuDetail(Long spuId) {
        // 先查缓存（区分命中、空值命中、未命中）
        ProductCacheService.CacheResult cached = cacheService.lookupSpuCache(spuId);
        if (cached.isNullHit()) {
            throw new BusinessException(ResultCode.PRODUCT_NOT_FOUND);
        }
        if (cached.isHit()) {
            return cached.value();
        }

        // 缓存未命中 → 走分布式锁 + 双重检测防止击穿
        ProductCacheService.CacheResult locked = cacheService.loadWithLock(spuId);
        if (locked.isNullHit()) {
            throw new BusinessException(ResultCode.PRODUCT_NOT_FOUND);
        }
        if (locked.isHit()) {
            return locked.value();
        }

        // 仅在自旋等锁超时或被中断时降级直查数据库
        Spu spu = spuMapper.selectById(spuId);
        if (spu == null) {
            cacheService.setNullCache(spuId);
            throw new BusinessException(ResultCode.PRODUCT_NOT_FOUND);
        }
        if (Integer.valueOf(0).equals(spu.getStatus())) {
            throw new BusinessException(ResultCode.PRODUCT_SOLD_OUT);
        }

        SpuVO vo = buildSpuVO(spu);
        cacheService.setSpuCache(spuId, vo);
        return vo;
    }

    @Transactional
    public Long createSpu(Spu spu) {
        spu.setStatus(0); // 默认下架
        spuMapper.insert(spu);
        return spu.getId();
    }

    @Transactional
    public void updateSpu(Spu spu) {
        spuMapper.updateById(spu);
        // 事务提交后清除缓存，避免事务未提交前并发读将旧值回填缓存
        evictSpuCacheAfterCommit(spu.getId());
        // 同步 ES：上架更新索引，下架移除索引
        if (Integer.valueOf(1).equals(spu.getStatus())) {
            searchService.syncToEs(spu.getId());
        } else if (Integer.valueOf(0).equals(spu.getStatus())) {
            searchService.deleteFromEs(spu.getId());
        }
    }

    @Transactional
    public void deleteSpu(Long spuId) {
        spuMapper.deleteById(spuId);
        evictSpuCacheAfterCommit(spuId);
        searchService.deleteFromEs(spuId);
    }

    @Transactional
    public void toggleStatus(Long spuId, Integer status) {
        Spu spu = spuMapper.selectById(spuId);
        if (spu == null) {
            throw new BusinessException(ResultCode.PRODUCT_NOT_FOUND);
        }
        spu.setStatus(status);
        spuMapper.updateById(spu);

        evictSpuCacheAfterCommit(spuId);
        if (status == 1) {
            searchService.syncToEs(spuId);
        } else {
            searchService.deleteFromEs(spuId);
        }
    }

    // ==================== SKU CRUD ====================

    public List<Sku> getSkusBySpuId(Long spuId) {
        return skuMapper.findBySpuId(spuId);
    }

    @Transactional
    public Long createSku(Sku sku) {
        skuMapper.insert(sku);
        evictSpuCacheAfterCommit(sku.getSpuId());
        return sku.getId();
    }

    @Transactional
    public void updateSku(Sku sku) {
        skuMapper.updateById(sku);
        evictSpuCacheAfterCommit(sku.getSpuId());
    }

    @Transactional
    public void deleteSku(Long skuId) {
        Sku sku = skuMapper.selectById(skuId);
        if (sku != null) {
            skuMapper.deleteById(skuId);
            evictSpuCacheAfterCommit(sku.getSpuId());
        }
    }

    // ==================== 分类 ====================

    public Sku getSkuById(Long skuId) {
        return skuMapper.selectById(skuId);
    }

    public List<Category> getCategoryTree() {
        List<Category> all = categoryMapper.selectList(
                new LambdaQueryWrapper<Category>().orderByAsc(Category::getSort));
        // 只返回顶级分类（parentId 为 null），前端自行递归渲染
        return all.stream()
                .filter(c -> c.getParentId() == null)
                .collect(Collectors.toList());
    }

    public Category getCategoryById(Long id) {
        return categoryMapper.selectById(id);
    }

    // ==================== 内部方法 ====================

    Spu getSpuDetailInternal(Long spuId) {
        return spuMapper.selectById(spuId);
    }

    SpuVO buildSpuVO(Spu spu) {
        SpuVO vo = new SpuVO();
        BeanUtil.copyProperties(spu, vo, "categoryName");

        // 分类名称
        Category category = categoryMapper.selectById(spu.getCategoryId());
        vo.setCategoryName(category != null ? category.getName() : "");

        // SKU 列表
        List<Sku> skuList = skuMapper.findBySpuId(spu.getId());
        List<SkuVO> skuVOS = skuList.stream().map(sku -> {
            SkuVO skuVo = new SkuVO();
            BeanUtil.copyProperties(sku, skuVo);
            return skuVo;
        }).collect(Collectors.toList());
        vo.setSkuList(skuVOS);

        return vo;
    }

    // ==================== 库存操作（其他服务调用） ====================

    @Transactional
    public boolean deductStock(Long skuId, Integer quantity) {
        return deductStock(skuId, quantity, null);
    }

    /**
     * 原子扣减库存（可选按 orderNo 幂等）：
     * <ol>
     *   <li>校验 quantity &gt; 0，防止负数反向加库存；</li>
     *   <li>校验父 SPU 处于上架态(status=1)，下架商品拒绝扣减；</li>
     *   <li>传入 orderNo 时先写 {@code t_stock_log(order_no, sku_id, OP_DEDUCT)} 唯一约束防并发双扣；</li>
     *   <li>扣减成功将 SPU 缓存失效注册到事务 afterCommit。</li>
     * </ol>
     */
    @Transactional
    public boolean deductStock(Long skuId, Integer quantity, String orderNo) {
        if (quantity == null || quantity <= 0) {
            throw new BusinessException(ResultCode.VALIDATE_FAILED.getCode(), "库存扣减数量必须大于 0");
        }
        Long spuId = skuMapper.findSpuIdById(skuId);
        if (spuId == null) {
            return false;
        }
        Spu spu = spuMapper.selectById(spuId);
        if (spu == null || !Integer.valueOf(1).equals(spu.getStatus())) {
            return false;
        }

        String normalizedOrderNo = normalizeOrderNo(orderNo);
        boolean insertedLog = false;
        if (normalizedOrderNo != null) {
            if (stockLogMapper.findByOrderSkuOp(normalizedOrderNo, skuId, StockLog.OP_DEDUCT) != null) {
                return true;
            }
            if (!tryInsertStockLog(normalizedOrderNo, skuId, StockLog.OP_DEDUCT, quantity)) {
                return true;
            }
            insertedLog = true;
        }

        int affected = skuMapper.updateStock(skuId, quantity);
        if (affected > 0) {
            evictSpuCacheAfterCommit(spuId);
            return true;
        }
        if (insertedLog) {
            stockLogMapper.deleteByOrderSkuOp(normalizedOrderNo, skuId, StockLog.OP_DEDUCT);
        }
        return false;
    }

    @Transactional
    public boolean restoreStock(Long skuId, Integer quantity) {
        return restoreStock(skuId, quantity, null);
    }

    /**
     * 回补库存（可选按 orderNo 幂等，不校验父 SPU 上架状态以免阻断取消/退款）。
     */
    @Transactional
    public boolean restoreStock(Long skuId, Integer quantity, String orderNo) {
        if (quantity == null || quantity <= 0) {
            throw new BusinessException(ResultCode.VALIDATE_FAILED.getCode(), "库存回补数量必须大于 0");
        }
        String normalizedOrderNo = normalizeOrderNo(orderNo);
        boolean insertedLog = false;
        if (normalizedOrderNo != null) {
            if (stockLogMapper.findByOrderSkuOp(normalizedOrderNo, skuId, StockLog.OP_RESTORE) != null) {
                return true;
            }
            if (!tryInsertStockLog(normalizedOrderNo, skuId, StockLog.OP_RESTORE, quantity)) {
                return true;
            }
            insertedLog = true;
        }

        int affected = skuMapper.restoreStock(skuId, quantity);
        if (affected > 0) {
            evictSpuCacheBySkuAfterCommit(skuId);
            return true;
        }
        if (insertedLog) {
            stockLogMapper.deleteByOrderSkuOp(normalizedOrderNo, skuId, StockLog.OP_RESTORE);
        }
        return false;
    }

    private String normalizeOrderNo(String orderNo) {
        if (orderNo == null || orderNo.isBlank()) {
            return null;
        }
        return orderNo.trim();
    }

    private boolean tryInsertStockLog(String orderNo, Long skuId, int opType, Integer quantity) {
        StockLog log = new StockLog();
        log.setOrderNo(orderNo);
        log.setSkuId(skuId);
        log.setOpType(opType);
        log.setQuantity(quantity);
        try {
            stockLogMapper.insert(log);
            return true;
        } catch (DuplicateKeyException e) {
            // 并发重复请求命中唯一索引 (order_no, sku_id, op_type)，按幂等成功处理
            return false;
        }
    }

    /**
     * 缓存 key 是 spuId，不是 skuId。
     * 原实现直接 evict(skuId)，等于删了个不存在的 key，SPU 详情的库存会一直脏到 TTL 过期。
     */
    private void evictSpuCacheBySkuAfterCommit(Long skuId) {
        Long spuId = skuMapper.findSpuIdById(skuId);
        if (spuId != null) {
            evictSpuCacheAfterCommit(spuId);
        }
    }

    /**
     * 写操作在事务内将缓存失效挂到 afterCommit，避免未提交前删缓存导致并发读回填旧值，
     * 也避免事务回滚时误删缓存；无活跃事务时立即失效。
     */
    private void evictSpuCacheAfterCommit(Long spuId) {
        if (spuId == null) {
            return;
        }
        if (TransactionSynchronizationManager.isSynchronizationActive()
                && TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    cacheService.evictSpuCache(spuId);
                }
            });
        } else {
            cacheService.evictSpuCache(spuId);
        }
    }
}
