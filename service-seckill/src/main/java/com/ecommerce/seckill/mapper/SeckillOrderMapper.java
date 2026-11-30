package com.ecommerce.seckill.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.ecommerce.seckill.entity.SeckillOrder;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface SeckillOrderMapper extends BaseMapper<SeckillOrder> {

    @Select("SELECT COUNT(*) FROM t_seckill_order " +
            "WHERE user_id = #{userId} AND activity_id = #{activityId} AND deleted = 0")
    int countByUserAndActivity(Long userId, Long activityId);

    /** 已售数量：预热/兜底查询时用「配置库存 - 已售」计算剩余，避免重复预热把库存重置为满导致超卖 */
    @Select("SELECT COUNT(*) FROM t_seckill_order " +
            "WHERE activity_id = #{activityId} AND sku_id = #{skuId} AND deleted = 0")
    int countByActivityAndSku(@org.apache.ibatis.annotations.Param("activityId") Long activityId,
                              @org.apache.ibatis.annotations.Param("skuId") Long skuId);
}
