package com.ecommerce.seckill.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 秒杀本地消息表（Transactional Outbox）。
 *
 * 秒杀请求在 Redis 扣减成功后只写一条 outbox，由后台任务异步投递到 RocketMQ，
 * 请求线程不再同步等待 MQ 回执；投递失败会重试，超过上限则回补 Redis 库存。
 *
 * 多实例部署下靠「抢占 + 租约」协作，不依赖 JVM 内的锁：
 *  - claimed_by 记录抢占者（实例 UUID），lease_until 记录租约到期时间；
 *  - 实例只投递 status=3（投递中）且 claimed_by=自己 的消息；
 *  - 实例崩溃后，它占用的消息会在租约到期后由 releaseExpired 放回 status=0 重新分配。
 */
@Data
@TableName("t_seckill_outbox")
public class SeckillOutbox {

    /** 0=待投递 1=已投递 2=投递失败（已补偿） 3=投递中（已被某个实例抢占，持有租约） */
    public static final int PENDING = 0;
    public static final int SENT = 1;
    public static final int FAILED = 2;
    public static final int CLAIMING = 3;

    @TableId(type = IdType.AUTO)
    private Long id;

    private Long activityId;

    private Long skuId;

    private Long userId;

    /** MQ 消息体：activityId:skuId:userId:price */
    private String payload;

    private Integer status;

    private Integer retryCount;

    private LocalDateTime createdAt;

    private LocalDateTime updatedAt;

    /**
     * 抢占本行的实例 ID（UUID）。投递结束（成功 / 等待重试 / 失败）后必须置回 NULL。
     *
     * <p>下面两个字段显式声明 {@link FieldStrategy#ALWAYS}：MyBatis-Plus 默认的 NOT_NULL
     * 更新策略会把 null 字段排除在 UPDATE 的 SET 子句之外，那样 {@code updateById} 根本清不掉
     * claimed_by / lease_until，行会一直「挂」在旧实例名下，只能等租约过期兜底。
     * 该实体只由投递器 updateById 使用，且总是 SELECT * 查出的完整行，不存在误清其他列的风险。
     */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private String claimedBy;

    /** 租约到期时间：到期仍未投递完成的消息会被 releaseExpired 回收为 status=0 */
    @TableField(updateStrategy = FieldStrategy.ALWAYS)
    private LocalDateTime leaseUntil;
}
