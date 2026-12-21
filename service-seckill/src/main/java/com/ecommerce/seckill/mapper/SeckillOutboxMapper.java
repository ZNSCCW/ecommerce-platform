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
 * 多实例投递靠 MySQL 8 {@code FOR UPDATE SKIP LOCKED} + 事务内分步抢占保证：
 * 并发实例跳过彼此正在锁定的行，直接抓取下一批待投递消息，避免多实例抢锁阻塞争用。
 */
@Mapper
public interface SeckillOutboxMapper extends BaseMapper<SeckillOutbox> {

    /**
     * 事务内锁定一批待投递消息 ID（MySQL 8 {@code FOR UPDATE SKIP LOCKED}），
     * 并发实例跳过已锁行直接领取下一批，避免锁等待争用。
     */
    @Select("SELECT id FROM t_seckill_outbox WHERE status = 0 ORDER BY id LIMIT #{limit} FOR UPDATE SKIP LOCKED")
    List<Long> lockPendingIds(@Param("limit") int limit);

    /**
     * 将事务内锁定的待投递消息批量标记为「投递中(3)」并写入抢占实例与租约。
     */
    @Update({
            "<script>",
            "UPDATE t_seckill_outbox SET status = 3, claimed_by = #{instanceId}, ",
            "lease_until = DATE_ADD(NOW(), INTERVAL #{leaseSeconds} SECOND), updated_at = NOW() ",
            "WHERE status = 0 AND id IN ",
            "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>",
            "</script>"
    })
    int claimByIds(@Param("ids") List<Long> ids,
                   @Param("instanceId") String instanceId,
                   @Param("leaseSeconds") int leaseSeconds);

    /**
     * 批量熔断提前释放未发送消息的租约，放回 status=0 供恢复后立即投递。
     */
    @Update({
            "<script>",
            "UPDATE t_seckill_outbox SET status = 0, claimed_by = NULL, lease_until = NULL, updated_at = NOW() ",
            "WHERE status = 3 AND claimed_by = #{instanceId} AND id IN ",
            "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach>",
            "</script>"
    })
    int releaseClaimedByIds(@Param("ids") List<Long> ids, @Param("instanceId") String instanceId);

    /**
     * 统计指定活动+SKU 在 Outbox 中尚未投递到 MQ 的在途消息数（status IN (0, 3)），
     * 供库存预热和 DB 兜底查库存扣除在途占位，防止重复预热放大库存。
     */
    @Select("SELECT COUNT(*) FROM t_seckill_outbox " +
            "WHERE activity_id = #{activityId} AND sku_id = #{skuId} AND status IN (0, 3)")
    int countInFlightByActivityAndSku(@Param("activityId") Long activityId,
                                      @Param("skuId") Long skuId);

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

    /**
     * 投递成功条件回写（带 claimed_by 栅栏校验，防止租约过期被他机接管后旧实例误覆盖）。
     */
    @Update("UPDATE t_seckill_outbox SET status = 1, claimed_by = NULL, lease_until = NULL, updated_at = NOW() " +
            "WHERE id = #{id} AND status = 3 AND claimed_by = #{instanceId}")
    int markSent(@Param("id") Long id, @Param("instanceId") String instanceId);

    /**
     * 投递失败未达上限：放回待投递并累加 retry_count（带 claimed_by 栅栏校验）。
     */
    @Update("UPDATE t_seckill_outbox SET status = 0, retry_count = #{retryCount}, " +
            "claimed_by = NULL, lease_until = NULL, updated_at = NOW() " +
            "WHERE id = #{id} AND status = 3 AND claimed_by = #{instanceId}")
    int markRetry(@Param("id") Long id,
                  @Param("instanceId") String instanceId,
                  @Param("retryCount") int retryCount);

    /**
     * 投递失败达到上限：标记为最终失败（带 claimed_by 栅栏校验；仅返回 1 时才执行 Redis 库存补偿，防重复回补）。
     */
    @Update("UPDATE t_seckill_outbox SET status = 2, retry_count = #{retryCount}, " +
            "claimed_by = NULL, lease_until = NULL, updated_at = NOW() " +
            "WHERE id = #{id} AND status = 3 AND claimed_by = #{instanceId}")
    int markFailed(@Param("id") Long id,
                   @Param("instanceId") String instanceId,
                   @Param("retryCount") int retryCount);
}
