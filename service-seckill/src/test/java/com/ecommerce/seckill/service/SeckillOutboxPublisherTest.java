package com.ecommerce.seckill.service;

import com.ecommerce.seckill.config.SeckillRedisScripts;
import com.ecommerce.seckill.entity.SeckillOutbox;
import com.ecommerce.seckill.mapper.SeckillOutboxMapper;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.messaging.Message;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * {@link SeckillOutboxPublisher} 单元测试（纯 Mockito，不加载 Spring、不连 MySQL/Redis/RocketMQ）。
 *
 * <p>验证：过期租约回收 → {@link SeckillOutboxClaimer} SKIP LOCKED 抢占 → 本实例消息投递、
 * 成功/失败重试/达上限原子 Lua 回补、租约丢失保护、以及单批连续发送失败熔断提前释放剩余租约。
 */
@ExtendWith(MockitoExtension.class)
class SeckillOutboxPublisherTest {

    private static final String TOPIC = "seckill-order-topic";
    private static final String STOCK_KEY = "seckill:stock:100:1001";
    private static final String LIMIT_KEY = "seckill:limit:100:1001:9001";
    private static final int BATCH_SIZE = 200;
    private static final int LEASE_SECONDS = 30;
    private static final int MAX_RETRY = 10;
    private static final int CIRCUIT_BREAKER_THRESHOLD = 5;

    @Mock
    private SeckillOutboxMapper outboxMapper;

    @Mock
    private SeckillOutboxClaimer outboxClaimer;

    @Mock
    private RocketMQTemplate rocketMQTemplate;

    @Mock
    private StringRedisTemplate redisTemplate;

    @InjectMocks
    private SeckillOutboxPublisher publisher;

    @BeforeEach
    void setUpProperties() {
        ReflectionTestUtils.setField(publisher, "enabled", true);
        ReflectionTestUtils.setField(publisher, "batchSize", BATCH_SIZE);
        ReflectionTestUtils.setField(publisher, "maxRetry", MAX_RETRY);
        ReflectionTestUtils.setField(publisher, "leaseSeconds", LEASE_SECONDS);
        ReflectionTestUtils.setField(publisher, "circuitBreakerThreshold", CIRCUIT_BREAKER_THRESHOLD);
    }

    // ==================== 正常一轮：抢占 + 投递成功 ====================

    @Test
    void shouldClaimAndSendPendingMessagesInOneRound() {
        when(outboxClaimer.claimPending(anyString(), eq(BATCH_SIZE), eq(LEASE_SECONDS))).thenReturn(2);
        when(outboxMapper.findClaimed(anyString())).thenReturn(List.of(outbox(1L, 0), outbox(2L, 0)));
        when(outboxMapper.markSent(any(), anyString())).thenReturn(1);

        publisher.publishPending();

        InOrder order = inOrder(outboxMapper, outboxClaimer);
        order.verify(outboxMapper).releaseExpired();
        order.verify(outboxClaimer).claimPending(anyString(), eq(BATCH_SIZE), eq(LEASE_SECONDS));
        order.verify(outboxMapper).findClaimed(anyString());

        ArgumentCaptor<String> claimedBy = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> queriedBy = ArgumentCaptor.forClass(String.class);
        verify(outboxClaimer).claimPending(claimedBy.capture(), eq(BATCH_SIZE), eq(LEASE_SECONDS));
        verify(outboxMapper).findClaimed(queriedBy.capture());
        String id = claimedBy.getValue();
        assertThat(id).isNotBlank().isEqualTo(queriedBy.getValue());

        verify(rocketMQTemplate, times(2)).syncSend(eq(TOPIC), any(Message.class));
        verify(outboxMapper).markSent(1L, id);
        verify(outboxMapper).markSent(2L, id);
        verify(outboxMapper, never()).updateById(any());
        verifyNoInteractions(redisTemplate);
    }

    // ==================== 单条发送失败，未到重试上限 ====================

    @Test
    void shouldResetToPendingWhenSendFailsBeforeMaxRetry() {
        when(outboxClaimer.claimPending(anyString(), eq(BATCH_SIZE), eq(LEASE_SECONDS))).thenReturn(1);
        when(outboxMapper.findClaimed(anyString())).thenReturn(List.of(outbox(1L, 0)));
        doThrow(new RuntimeException("mq unavailable"))
                .when(rocketMQTemplate).syncSend(eq(TOPIC), any(Message.class));

        publisher.publishPending();

        ArgumentCaptor<String> claimedBy = ArgumentCaptor.forClass(String.class);
        verify(outboxClaimer).claimPending(claimedBy.capture(), eq(BATCH_SIZE), eq(LEASE_SECONDS));
        verify(outboxMapper).markRetry(1L, claimedBy.getValue(), 1);
        verifyNoInteractions(redisTemplate);
    }

    // ==================== 单条发送失败，达到重试上限 ====================

    @Test
    void shouldCompensateAtomicallyViaLuaWhenSendFailsAtMaxRetry() {
        when(outboxClaimer.claimPending(anyString(), eq(BATCH_SIZE), eq(LEASE_SECONDS))).thenReturn(1);
        when(outboxMapper.findClaimed(anyString())).thenReturn(List.of(outbox(1L, 9)));
        when(outboxMapper.markFailed(eq(1L), anyString(), eq(MAX_RETRY))).thenReturn(1);
        doThrow(new RuntimeException("mq unavailable"))
                .when(rocketMQTemplate).syncSend(eq(TOPIC), any(Message.class));

        publisher.publishPending();

        ArgumentCaptor<String> claimedBy = ArgumentCaptor.forClass(String.class);
        verify(outboxClaimer).claimPending(claimedBy.capture(), eq(BATCH_SIZE), eq(LEASE_SECONDS));
        verify(outboxMapper).markFailed(1L, claimedBy.getValue(), MAX_RETRY);

        // 原子 Lua 回补 Redis 库存并回滚限购计数（不再使用 orderedKey）
        verify(redisTemplate).execute(eq(SeckillRedisScripts.RESTORE_STOCK_SCRIPT), eq(List.of(STOCK_KEY)), eq("1"));
        verify(redisTemplate).execute(eq(SeckillRedisScripts.ROLLBACK_LIMIT_SCRIPT), eq(List.of(LIMIT_KEY)), eq("1"));
    }

    @Test
    void shouldSkipCompensationWhenLeaseLostOnMaxRetry() {
        when(outboxClaimer.claimPending(anyString(), eq(BATCH_SIZE), eq(LEASE_SECONDS))).thenReturn(1);
        when(outboxMapper.findClaimed(anyString())).thenReturn(List.of(outbox(1L, 9)));
        when(outboxMapper.markFailed(eq(1L), anyString(), eq(MAX_RETRY))).thenReturn(0);
        doThrow(new RuntimeException("mq unavailable"))
                .when(rocketMQTemplate).syncSend(eq(TOPIC), any(Message.class));

        publisher.publishPending();

        verifyNoInteractions(redisTemplate);
    }

    // ==================== 单批连续失败熔断 ====================

    @Test
    void shouldCircuitBreakAndReleaseRemainingLeasesAfterConsecutiveFailures() {
        ReflectionTestUtils.setField(publisher, "circuitBreakerThreshold", 3);
        List<SeckillOutbox> batch = List.of(
                outbox(1L, 0), outbox(2L, 0), outbox(3L, 0), outbox(4L, 0), outbox(5L, 0));
        when(outboxClaimer.claimPending(anyString(), eq(BATCH_SIZE), eq(LEASE_SECONDS))).thenReturn(5);
        when(outboxMapper.findClaimed(anyString())).thenReturn(batch);
        doThrow(new RuntimeException("broker down"))
                .when(rocketMQTemplate).syncSend(eq(TOPIC), any(Message.class));

        publisher.publishPending();

        // 连续失败 3 次后熔断：只尝试发前 3 条，剩余 [4, 5] 提前释放租约
        verify(rocketMQTemplate, times(3)).syncSend(eq(TOPIC), any(Message.class));
        ArgumentCaptor<String> claimedBy = ArgumentCaptor.forClass(String.class);
        verify(outboxClaimer).claimPending(claimedBy.capture(), eq(BATCH_SIZE), eq(LEASE_SECONDS));
        verify(outboxMapper).releaseClaimedByIds(eq(List.of(4L, 5L)), eq(claimedBy.getValue()));
    }

    @Test
    void shouldResetConsecutiveFailureCounterAfterSuccess() {
        ReflectionTestUtils.setField(publisher, "circuitBreakerThreshold", 2);
        List<SeckillOutbox> batch = List.of(outbox(1L, 0), outbox(2L, 0), outbox(3L, 0));
        when(outboxClaimer.claimPending(anyString(), eq(BATCH_SIZE), eq(LEASE_SECONDS))).thenReturn(3);
        when(outboxMapper.findClaimed(anyString())).thenReturn(batch);
        when(rocketMQTemplate.syncSend(eq(TOPIC), any(Message.class)))
                .thenThrow(new RuntimeException("transient 1"))
                .thenReturn(null)
                .thenThrow(new RuntimeException("transient 2"));
        when(outboxMapper.markSent(eq(2L), anyString())).thenReturn(1);

        publisher.publishPending();

        // 失败 1 次 → 成功 1 次（清零）→ 失败 1 次：未触发熔断，全部 3 条都执行
        verify(rocketMQTemplate, times(3)).syncSend(eq(TOPIC), any(Message.class));
        verify(outboxMapper, never()).releaseClaimedByIds(anyList(), anyString());
    }

    // ==================== 总开关关闭 / 空批次 ====================

    @Test
    void shouldSkipWholeRoundWhenDisabled() {
        ReflectionTestUtils.setField(publisher, "enabled", false);

        publisher.publishPending();

        verifyNoInteractions(outboxMapper, outboxClaimer, rocketMQTemplate);
    }

    @Test
    void shouldNotSendWhenNothingClaimed() {
        when(outboxClaimer.claimPending(anyString(), eq(BATCH_SIZE), eq(LEASE_SECONDS))).thenReturn(0);
        when(outboxMapper.findClaimed(anyString())).thenReturn(List.of());

        publisher.publishPending();

        verify(outboxMapper).findClaimed(anyString());
        verify(outboxMapper, never()).markSent(any(), anyString());
        verifyNoInteractions(rocketMQTemplate);
        verifyNoInteractions(redisTemplate);
    }

    // ==================== 测试数据 ====================

    private SeckillOutbox outbox(Long id, int retryCount) {
        SeckillOutbox msg = new SeckillOutbox();
        msg.setId(id);
        msg.setActivityId(100L);
        msg.setSkuId(1001L);
        msg.setUserId(9001L);
        msg.setPayload("100:1001:9001:9.90");
        msg.setStatus(SeckillOutbox.CLAIMING);
        msg.setRetryCount(retryCount);
        msg.setClaimedBy("this-instance");
        msg.setLeaseUntil(LocalDateTime.now().plusSeconds(LEASE_SECONDS));
        return msg;
    }
}
