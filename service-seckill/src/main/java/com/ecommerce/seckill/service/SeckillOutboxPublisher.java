package com.ecommerce.seckill.service;

import com.ecommerce.seckill.config.SeckillRedisScripts;
import com.ecommerce.seckill.entity.SeckillOutbox;
import com.ecommerce.seckill.mapper.SeckillOutboxMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.List;
import java.util.UUID;

/**
 * 本地消息表投递器。
 *
 * 秒杀请求只负责把消息写进 t_seckill_outbox（与 Redis 扣减同一个请求内完成），
 * 这里每 200ms 跑一轮「SKIP LOCKED 抢占 + 租约 + 连续失败熔断」投递：
 *  1. releaseExpired：把租约过期仍停在 status=3 的消息放回 status=0（持有者崩溃/卡死兜底）；
 *  2. outboxClaimer.claimPending：事务内 {@code FOR UPDATE SKIP LOCKED} + {@code UPDATE WHERE id IN (...)}
 *     抢成 status=3 并写上本实例 ID 与租约，多实例零锁争用；
 *  3. findClaimed：只查 status=3 且 claimed_by=本实例 的消息；
 *  4. 逐条 syncSend：
 *     - 成功 → status=1，清空 claimed_by/lease_until，重置连续失败计数；
 *     - 失败 → retry_count+1，未到 max-retry 放回 status=0 下一轮重试；
 *              达到上限 → status=2，通过原子 Lua 回补 Redis 库存并回滚限购计数；
 *     - 单批连续发送失败达到熔断阈值 → 立即停止本轮发送并提前释放剩余未发消息租约，
 *       避免 MQ 故障时整批长时间卡死耗尽租约或无谓消耗 retry_count。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SeckillOutboxPublisher {

    private static final String TOPIC = "seckill-order-topic";
    private static final String STOCK_PREFIX = "seckill:stock:";
    private static final String LIMIT_PREFIX = "seckill:limit:";

    private final SeckillOutboxMapper outboxMapper;
    private final SeckillOutboxClaimer outboxClaimer;
    private final RocketMQTemplate rocketMQTemplate;
    private final StringRedisTemplate redisTemplate;

    /**
     * 本实例标识：进程启动时生成一次，用于抢占时标记归属。
     * 实例重启后 ID 变化，旧 ID 占用的消息会在租约到期后被 releaseExpired 回收。
     */
    private final String instanceId = UUID.randomUUID().toString();

    @Value("${seckill.outbox.enabled:true}")
    private boolean enabled = true;

    @Value("${seckill.outbox.batch-size:200}")
    private int batchSize = 200;

    @Value("${seckill.outbox.max-retry:10}")
    private int maxRetry = 10;

    /** 租约时长（秒）：应大于一批消息的正常投递耗时，否则会被其他实例提前回收造成重复投递 */
    @Value("${seckill.outbox.lease-seconds:30}")
    private int leaseSeconds = 30;

    /** 单批连续发送失败熔断阈值：达到后提前释放本批剩余未发消息租约并终止本轮 */
    @Value("${seckill.outbox.circuit-breaker-threshold:5}")
    private int circuitBreakerThreshold = 5;

    @Scheduled(fixedDelayString = "${seckill.outbox.delay-ms:200}")
    public void publishPending() {
        if (!enabled) {
            return;
        }
        // 1. 先回收租约过期的消息，避免旧实例崩溃后消息永久卡在「投递中」
        int released = outboxMapper.releaseExpired();
        // 2. MySQL 8 SKIP LOCKED 事务内抢占，避免多实例锁竞争
        int claimed = outboxClaimer.claimPending(instanceId, batchSize, leaseSeconds);
        // 3. 只处理挂在本实例名下的消息
        List<SeckillOutbox> batch = outboxMapper.findClaimed(instanceId);
        if (batch.isEmpty()) {
            log.debug("[outbox] instanceId={} released={} claimed={} 本轮无待投递消息",
                    instanceId, released, claimed);
            return;
        }
        int sent = 0;
        int failed = 0;
        int consecutiveFailures = 0;
        int releasedEarly = 0;
        int threshold = circuitBreakerThreshold <= 0 ? 5 : circuitBreakerThreshold;

        for (int i = 0; i < batch.size(); i++) {
            SeckillOutbox msg = batch.get(i);
            if (send(msg)) {
                sent++;
                consecutiveFailures = 0;
            } else {
                failed++;
                consecutiveFailures++;
                if (consecutiveFailures >= threshold && i + 1 < batch.size()) {
                    List<Long> remainingIds = batch.subList(i + 1, batch.size()).stream()
                            .map(SeckillOutbox::getId)
                            .toList();
                    releasedEarly = outboxMapper.releaseClaimedByIds(remainingIds, instanceId);
                    log.warn("[outbox] instanceId={} 连续失败 {} 次触发单批熔断，提前释放未发租约 {} 条（目标 {} 条）",
                            instanceId, consecutiveFailures, releasedEarly, remainingIds.size());
                    break;
                }
            }
        }
        log.info("[outbox] instanceId={} released={} claimed={} batch={} sent={} failed={} releasedEarly={}",
                instanceId, released, claimed, batch.size(), sent, failed, releasedEarly);
    }

    /** @return true=投递成功 */
    private boolean send(SeckillOutbox msg) {
        try {
            rocketMQTemplate.syncSend(TOPIC, MessageBuilder.withPayload(msg.getPayload()).build());
            int updated = outboxMapper.markSent(msg.getId(), instanceId);
            if (updated == 0) {
                log.warn("[outbox] instanceId={} 租约已丢失，跳过成功回写: id={}", instanceId, msg.getId());
            }
            return true;
        } catch (Exception e) {
            handleFailure(msg, e);
            return false;
        }
    }

    private void handleFailure(SeckillOutbox msg, Exception e) {
        int retry = (msg.getRetryCount() == null ? 0 : msg.getRetryCount()) + 1;
        if (retry >= maxRetry) {
            int updated = outboxMapper.markFailed(msg.getId(), instanceId, retry);
            if (updated == 0) {
                // 租约已被其他实例接管：绝不能再补偿 Redis，否则会多回补一份库存
                log.warn("[outbox] instanceId={} 租约已丢失，跳过失败补偿: id={}", instanceId, msg.getId());
                return;
            }
            compensate(msg);
            log.error("[outbox] instanceId={} 投递失败已达上限({}), 已回补库存: id={}, user={}",
                    instanceId, maxRetry, msg.getId(), msg.getUserId(), e);
        } else {
            outboxMapper.markRetry(msg.getId(), instanceId, retry);
            log.warn("[outbox] instanceId={} 投递失败, 第 {}/{} 次重试: id={}",
                    instanceId, retry, maxRetry, msg.getId(), e);
        }
    }

    /** 原子回补：Redis 库存仍在有效期内时 +1，并回滚该用户的限购计数（尚未建单，允许重抢） */
    private void compensate(SeckillOutbox msg) {
        String stockKey = STOCK_PREFIX + msg.getActivityId() + ":" + msg.getSkuId();
        String limitKey = LIMIT_PREFIX + msg.getActivityId() + ":" + msg.getSkuId() + ":" + msg.getUserId();
        redisTemplate.execute(SeckillRedisScripts.RESTORE_STOCK_SCRIPT,
                Collections.singletonList(stockKey), "1");
        redisTemplate.execute(SeckillRedisScripts.ROLLBACK_LIMIT_SCRIPT,
                Collections.singletonList(limitKey), "1");
    }
}
