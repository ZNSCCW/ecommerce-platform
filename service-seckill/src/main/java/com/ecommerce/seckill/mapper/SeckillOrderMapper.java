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
    int countByUserAndActivity(@Param("userId") Long userId, @Param("activityId") Long activityId);

    /**
     * 按 (userId, activityId) 查最新有效单（兼容未传 skuId 的旧客户端）：
     * 只返回已扣真库(stock_deducted=1)的订单，并优先返回待支付/已支付态。
     */
    @Select("SELECT * FROM t_seckill_order " +
            "WHERE user_id = #{userId} AND activity_id = #{activityId} " +
            "AND stock_deducted = 1 AND deleted = 0 " +
            "ORDER BY CASE WHEN status IN (0, 1) THEN 0 ELSE 1 END, id DESC LIMIT 1")
    SeckillOrder findByUserAndActivity(@Param("userId") Long userId, @Param("activityId") Long activityId);

    /**
     * 按 (userId, activityId, skuId) 精确查单（与唯一索引 uk_user_activity_sku 对齐，
     * 同时供消费端幂等查单与前台指定 skuId 轮询使用）。
     */
    @Select("SELECT * FROM t_seckill_order " +
            "WHERE user_id = #{userId} AND activity_id = #{activityId} AND sku_id = #{skuId} " +
            "AND deleted = 0 ORDER BY id DESC LIMIT 1")
    SeckillOrder findByUserActivityAndSku(@Param("userId") Long userId,
                                          @Param("activityId") Long activityId,
                                          @Param("skuId") Long skuId);

    @Select("SELECT * FROM t_seckill_order WHERE order_no = #{orderNo} AND deleted = 0 LIMIT 1")
    SeckillOrder findByOrderNo(@Param("orderNo") String orderNo);

    /**
     * 已售数量：只统计待支付/已支付，取消/退款的订单库存已回补，不能重复扣减。
     * 预热与库存兜底都用「配置库存 - 已售 - Outbox 在途」计算剩余。
     */
    @Select("SELECT COUNT(*) FROM t_seckill_order " +
            "WHERE activity_id = #{activityId} AND sku_id = #{skuId} " +
            "AND status IN (0, 1) AND deleted = 0")
    int countByActivityAndSku(@Param("activityId") Long activityId,
                              @Param("skuId") Long skuId);

    /**
     * 支付成功条件更新：必须处于待支付(status=0)且真实库存已扣减(stock_deducted=1)，同时落库 pay_no。
     */
    @Update("UPDATE t_seckill_order SET status = 1, pay_no = #{payNo}, pay_time = NOW(), updated_at = NOW() " +
            "WHERE order_no = #{orderNo} AND status = 0 AND stock_deducted = 1 AND deleted = 0")
    int markPaid(@Param("orderNo") String orderNo, @Param("payNo") String payNo);

    @Update("UPDATE t_seckill_order SET status = 2, cancel_time = NOW(), cancel_reason = #{reason}, " +
            "updated_at = NOW() WHERE order_no = #{orderNo} AND status = 0 AND deleted = 0")
    int markCanceled(@Param("orderNo") String orderNo, @Param("reason") String reason);

    @Update("UPDATE t_seckill_order SET status = 3, updated_at = NOW() " +
            "WHERE order_no = #{orderNo} AND status = 1 AND deleted = 0")
    int markRefunded(@Param("orderNo") String orderNo);

    /**
     * 标记真实库存已扣减：必须仍处于待支付(status=0)且未扣(stock_deducted=0)。
     * 返回 0 说明订单在扣真库期间已被取消/变更或并发标记。
     */
    @Update("UPDATE t_seckill_order SET stock_deducted = 1, updated_at = NOW() " +
            "WHERE id = #{id} AND status = 0 AND stock_deducted = 0 AND deleted = 0")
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
