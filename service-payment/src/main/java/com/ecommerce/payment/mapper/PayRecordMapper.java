package com.ecommerce.payment.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.ecommerce.payment.entity.PayRecord;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface PayRecordMapper extends BaseMapper<PayRecord> {

    @Select("SELECT * FROM t_pay_record WHERE trade_no = #{tradeNo} AND deleted = 0 ORDER BY id DESC LIMIT 1")
    PayRecord findByTradeNo(String tradeNo);

    /**
     * 按订单号查询支付流水：优先返回已支付(1)或已退款(3)的记录，
     * 避免用户多次发起支付产生多条待支付流水后，按 id 倒序误命中未支付记录导致无法退款。
     */
    @Select("SELECT * FROM t_pay_record WHERE order_no = #{orderNo} AND deleted = 0 " +
            "ORDER BY CASE WHEN status IN (1, 3) THEN 0 ELSE 1 END, id DESC LIMIT 1")
    PayRecord findByOrderNo(String orderNo);

    @Select("SELECT * FROM t_pay_record WHERE pay_no = #{payNo} AND deleted = 0 ORDER BY id DESC LIMIT 1")
    PayRecord findByPayNo(String payNo);

    /**
     * 原子置为已支付：WHERE status = 0 保证并发回调只有一个能更新成功，
     * 不再依赖 JVM 内的 synchronized（多实例部署时那玩意完全无效）。
     *
     * @return 1=本次完成状态迁移；0=已被其他回调处理
     */
    @Update("UPDATE t_pay_record SET status = 1, trade_no = #{tradeNo}, " +
            "pay_time = NOW(), notify_time = NOW(), updated_at = NOW() " +
            "WHERE pay_no = #{payNo} AND status = 0 AND deleted = 0")
    int markPaid(@Param("payNo") String payNo, @Param("tradeNo") String tradeNo);

    /** 退款：1→3，条件更新保证并发只成功一次 */
    @Update("UPDATE t_pay_record SET status = 3, notify_time = NOW(), updated_at = NOW() " +
            "WHERE pay_no = #{payNo} AND status = 1 AND deleted = 0")
    int markRefunded(@Param("payNo") String payNo);
}
