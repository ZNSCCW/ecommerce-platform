package com.ecommerce.product.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.ecommerce.product.entity.StockLog;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface StockLogMapper extends BaseMapper<StockLog> {

    @Select("SELECT * FROM t_stock_log WHERE order_no = #{orderNo} AND sku_id = #{skuId} AND op_type = #{opType} LIMIT 1")
    StockLog findByOrderSkuOp(@Param("orderNo") String orderNo,
                              @Param("skuId") Long skuId,
                              @Param("opType") Integer opType);

    @Delete("DELETE FROM t_stock_log WHERE order_no = #{orderNo} AND sku_id = #{skuId} AND op_type = #{opType}")
    int deleteByOrderSkuOp(@Param("orderNo") String orderNo,
                           @Param("skuId") Long skuId,
                           @Param("opType") Integer opType);
}
