package com.ecommerce.seckill.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.ecommerce.seckill.entity.SeckillOrder;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

@Mapper
public interface SeckillOrderMapper extends BaseMapper<SeckillOrder> {

    @Select("SELECT COUNT(*) FROM t_seckill_order " +
            "WHERE user_id = #{userId} AND activity_id = #{activityId} AND deleted = 0")
    int countByUserAndActivity(Long userId, Long activityId);

    @Select("SELECT * FROM t_seckill_order " +
            "WHERE user_id = #{userId} AND activity_id = #{activityId} AND deleted = 0 LIMIT 1")
    SeckillOrder findByUserAndActivity(@Param("userId") Long userId, @Param("activityId") Long activityId);

    @Select("SELECT * FROM t_seckill_order WHERE order_no = #{orderNo} AND deleted = 0 LIMIT 1")
    SeckillOrder findByOrderNo(@Param("orderNo") String orderNo);

    /**
     * 已售数量：只统计待支付/已支付，取消/退款的订单库存已回补，不能重复扣减。
     * 预热与库存兜底都用「配置库存 - 已售」计算剩余。
     */
    @Select("SELECT COUNT(*) FROM t_seckill_order " +
            "WHERE activity_id = #{activityId} AND sku_id = #{skuId} " +
            "AND status IN (0, 1) AND deleted = 0")
    int countByActivityAndSku(@Param("activityId") Long activityId,
                              @Param("skuId") Long skuId);

    @Update("UPDATE t_seckill_order SET status = 1, pay_time = NOW(), updated_at = NOW() " +
            "WHERE order_no = #{orderNo} AND status = 0 AND deleted = 0")
    int markPaid(@Param("orderNo") String orderNo);

    @Update("UPDATE t_seckill_order SET status = 2, cancel_time = NOW(), cancel_reason = #{reason}, " +
            "updated_at = NOW() WHERE order_no = #{orderNo} AND status = 0 AND deleted = 0")
    int markCanceled(@Param("orderNo") String orderNo, @Param("reason") String reason);

    @Update("UPDATE t_seckill_order SET status = 3, updated_at = NOW() " +
            "WHERE order_no = #{orderNo} AND status = 1 AND deleted = 0")
    int markRefunded(@Param("orderNo") String orderNo);

    @Update("UPDATE t_seckill_order SET stock_deducted = 1, updated_at = NOW() " +
            "WHERE id = #{id} AND stock_deducted = 0")
    int markStockDeducted(@Param("id") Long id);

    /** 待支付且已超时：由对账任务取消并回补库存 */
    @Select("SELECT * FROM t_seckill_order WHERE status = 0 AND expire_time < NOW() " +
            "AND deleted = 0 ORDER BY id LIMIT #{limit}")
    List<SeckillOrder> findExpiredPending(@Param("limit") int limit);

    /**
     * 卡在「已建单但库存未扣成功」的订单：消费端异常重试耗尽后不会再回来，
     * 由对账任务回补 Redis 并置为取消。
     */
    @Select("SELECT * FROM t_seckill_order WHERE status = 0 AND stock_deducted = 0 " +
            "AND created_at < DATE_SUB(NOW(), INTERVAL 5 MINUTE) AND deleted = 0 ORDER BY id LIMIT #{limit}")
    List<SeckillOrder> findStuckWithoutDeduction(@Param("limit") int limit);
}
