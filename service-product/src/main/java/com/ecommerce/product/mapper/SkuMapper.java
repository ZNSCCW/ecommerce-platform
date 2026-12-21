package com.ecommerce.product.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.ecommerce.product.entity.Sku;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface SkuMapper extends BaseMapper<Sku> {

    @Select("SELECT * FROM t_sku WHERE spu_id = #{spuId} AND deleted = 0")
    List<Sku> findBySpuId(@Param("spuId") Long spuId);

    /**
     * 原子扣减库存：stock -= quantity，仅当 stock >= quantity、SKU 未删且父 SPU 处于上架态(status=1)时成功。
     *
     * @return 影响行数（0=库存不足、商品下架或商品不存在）
     */
    @Update("UPDATE t_sku k INNER JOIN t_spu s ON k.spu_id = s.id " +
            "SET k.stock = k.stock - #{quantity}, k.updated_at = NOW() " +
            "WHERE k.id = #{skuId} AND k.stock >= #{quantity} AND k.deleted = 0 " +
            "AND s.status = 1 AND s.deleted = 0")
    int updateStock(@Param("skuId") Long skuId, @Param("quantity") Integer quantity);

    /**
     * 恢复库存（不阻断下架商品：下单后若管理员下架商品，取消/退款仍须归还库存）
     */
    @Update("UPDATE t_sku SET stock = stock + #{quantity}, updated_at = NOW() WHERE id = #{skuId} AND deleted = 0")
    int restoreStock(@Param("skuId") Long skuId, @Param("quantity") Integer quantity);

    /** 库存变更后要失效 SPU 详情缓存，需要由 skuId 反查 spuId */
    @Select("SELECT spu_id FROM t_sku WHERE id = #{skuId} AND deleted = 0")
    Long findSpuIdById(@Param("skuId") Long skuId);
}
