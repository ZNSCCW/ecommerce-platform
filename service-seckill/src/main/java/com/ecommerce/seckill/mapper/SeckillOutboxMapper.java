package com.ecommerce.seckill.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.ecommerce.seckill.entity.SeckillOutbox;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/**
 * 本地消息表 Mapper。
 *
 * 多实例投递靠数据库行锁保证「同一行只会被一个实例抢到」：
 * {@link #claimPending} 把 status 从 0 原子改成 3 并写入抢占者与租约，
 * 各实例随后只查询自己名下的消息，从而不会重复投递。
 */
@Mapper
public interface SeckillOutboxMapper extends BaseMapper<SeckillOutbox> {

    /**
     * 抢占一批待投递消息。
     *
     * <p>UPDATE 会对待改行加写锁，并发实例只能有一个把同一行从 0 改成 3，
     * 因此返回的行数就是本实例真正抢到的条数（另一个实例的 WHERE 条件不再命中）。
     * ORDER BY id 保证同一用户的消息仍先入先出。
     */
    @Update("UPDATE t_seckill_outbox SET status = 3, claimed_by = #{instanceId}, " +
            "lease_until = DATE_ADD(NOW(), INTERVAL #{leaseSeconds} SECOND), updated_at = NOW() " +
            "WHERE status = 0 ORDER BY id LIMIT #{limit}")
    int claimPending(@Param("instanceId") String instanceId,
                     @Param("limit") int limit,
                     @Param("leaseSeconds") int leaseSeconds);

    /** 查询本实例当前占用的消息（包含上一轮没来得及回写状态的，可立即重试） */
    @Select("SELECT * FROM t_seckill_outbox WHERE status = 3 AND claimed_by = #{instanceId} ORDER BY id")
    List<SeckillOutbox> findClaimed(@Param("instanceId") String instanceId);

    /**
     * 回收租约过期的消息：持有者崩溃 / 卡死后，这些行不能永久停在 status=3。
     *
     * @return 被回收的行数，仅用于日志
     */
    @Update("UPDATE t_seckill_outbox SET status = 0, claimed_by = NULL, lease_until = NULL, updated_at = NOW() " +
            "WHERE status = 3 AND lease_until < NOW()")
    int releaseExpired();
}
