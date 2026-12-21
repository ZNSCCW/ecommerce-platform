package com.ecommerce.order.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.ecommerce.order.entity.Order;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface OrderMapper extends BaseMapper<Order> {

    /**
     * 原子更新订单状态（带状态校验，防止并发状态错乱）。
     * pay_time 只在流转到「已支付」时写入——原实现无条件 NOW()，
     * 导致取消/发货的订单也带着支付时间，属于数据语义错误。
     */
    @Update("UPDATE t_order SET status = #{newStatus}, " +
            "pay_time = CASE WHEN #{newStatus} = 1 THEN NOW() ELSE pay_time END, " +
            "updated_at = NOW() " +
            "WHERE id = #{orderId} AND status = #{oldStatus}")
    int updateStatusWithLock(@Param("orderId") Long orderId,
                             @Param("oldStatus") Integer oldStatus,
                             @Param("newStatus") Integer newStatus);

    /**
     * 原子置为已支付并落库 pay_no：WHERE status = 0 保证只有首个支付单能成功。
     */
    @Update("UPDATE t_order SET status = 1, pay_no = #{payNo}, pay_time = NOW(), updated_at = NOW() " +
            "WHERE id = #{orderId} AND status = 0 AND deleted = 0")
    int markPaid(@Param("orderId") Long orderId, @Param("payNo") String payNo);

    @Select("SELECT * FROM t_order WHERE order_no = #{orderNo} AND deleted = 0 LIMIT 1")
    Order findByOrderNo(@Param("orderNo") String orderNo);

    /** 下单幂等：同一用户 + 同一 Idempotency-Key 只应存在一笔订单 */
    @Select("SELECT * FROM t_order WHERE user_id = #{userId} AND request_id = #{requestId} AND deleted = 0 LIMIT 1")
    Order findByUserIdAndRequestId(@Param("userId") Long userId, @Param("requestId") String requestId);
}
