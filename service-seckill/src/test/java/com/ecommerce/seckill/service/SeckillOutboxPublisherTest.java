package com.ecommerce.seckill.service;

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
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.messaging.Message;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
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
 * <p>重点验证多实例下的「抢占 + 租约」行为：一轮内先回收过期租约、再抢占、只投递本实例名下的消息，
 * 以及投递成功/失败（未到上限、到达上限）三种回写状态与补偿逻辑。
 *
 * <p>注意：{@code @Value} 字段不会被 {@code @InjectMocks} 注入，因此每个用例开始前用
 * {@link ReflectionTestUtils} 手动填充默认配置值（batch-size=200、lease-seconds=30、max-retry=10）。
 */
@ExtendWith(MockitoExtension.class)
class SeckillOutboxPublisherTest {

    private static final String TOPIC = "seckill-order-topic";
    private static final String STOCK_KEY = "seckill:stock:100:1001";
    private static final String ORDERED_KEY = "seckill:ordered:100:1001:9001";
    private static final String LIMIT_KEY = "seckill:limit:100:1001:9001";
    /** 与 application.yml 默认值一致 */
    private static final int BATCH_SIZE = 200;
    private static final int LEASE_SECONDS = 30;
    private static final int MAX_RETRY = 10;

    @Mock
    private SeckillOutboxMapper outboxMapper;

    @Mock
    private RocketMQTemplate rocketMQTemplate;

    @Mock
    private StringRedisTemplate redisTemplate;

    @Mock
    private ValueOperations<String, String> valueOperations;

    @InjectMocks
    private SeckillOutboxPublisher publisher;

    @BeforeEach
    void setUpProperties() {
        ReflectionTestUtils.setField(publisher, "enabled", true);
        ReflectionTestUtils.setField(publisher, "batchSize", BATCH_SIZE);
        ReflectionTestUtils.setField(publisher, "maxRetry", MAX_RETRY);
        ReflectionTestUtils.setField(publisher, "leaseSeconds", LEASE_SECONDS);
    }

    // ==================== 正常一轮：抢占 + 投递成功 ====================

    @Test
    void shouldClaimAndSendPendingMessagesInOneRound() {
        when(outboxMapper.claimPending(anyString(), eq(BATCH_SIZE), eq(LEASE_SECONDS))).thenReturn(2);
        when(outboxMapper.findClaimed(anyString())).thenReturn(List.of(outbox(1L, 0), outbox(2L, 0)));
        when(outboxMapper.markSent(any(), anyString())).thenReturn(1);

        publisher.publishPending();

        // 一轮内的顺序：先回收过期租约 → 再抢占 → 最后只查自己名下的消息
        InOrder order = inOrder(outboxMapper);
        order.verify(outboxMapper).releaseExpired();
        order.verify(outboxMapper).claimPending(anyString(), eq(BATCH_SIZE), eq(LEASE_SECONDS));
        order.verify(outboxMapper).findClaimed(anyString());

        // 抢占、查询、栅栏回写必须使用同一个实例标识
        ArgumentCaptor<String> claimedBy = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> queriedBy = ArgumentCaptor.forClass(String.class);
        verify(outboxMapper).claimPending(claimedBy.capture(), eq(BATCH_SIZE), eq(LEASE_SECONDS));
        verify(outboxMapper).findClaimed(queriedBy.capture());
        String id = claimedBy.getValue();
        assertThat(id).isNotBlank().isEqualTo(queriedBy.getValue());

        // 抢到 2 条就发 2 条，并用带 claimed_by 栅栏的条件更新置为 SENT
        verify(rocketMQTemplate, times(2)).syncSend(eq(TOPIC), any(Message.class));
        verify(outboxMapper).markSent(1L, id);
        verify(outboxMapper).markSent(2L, id);
        verify(outboxMapper, never()).updateById(any());
        // 成功路径不需要补偿
        verifyNoInteractions(redisTemplate);
    }

    // ==================== 单条发送失败，未到重试上限 ====================

    @Test
    void shouldResetToPendingWhenSendFailsBeforeMaxRetry() {
        when(outboxMapper.claimPending(anyString(), eq(BATCH_SIZE), eq(LEASE_SECONDS))).thenReturn(1);
        when(outboxMapper.findClaimed(anyString())).thenReturn(List.of(outbox(1L, 0)));
        doThrow(new RuntimeException("mq unavailable"))
                .when(rocketMQTemplate).syncSend(eq(TOPIC), any(Message.class));

        publisher.publishPending();

        ArgumentCaptor<String> claimedBy = ArgumentCaptor.forClass(String.class);
        verify(outboxMapper).claimPending(claimedBy.capture(), eq(BATCH_SIZE), eq(LEASE_SECONDS));
        // retry_count 0 → 1，带实例 ID 栅栏放回 PENDING 等下一轮
        verify(outboxMapper).markRetry(1L, claimedBy.getValue(), 1);
        // 未到上限不能回补库存，否则同一份库存会被重复回补
        verifyNoInteractions(redisTemplate);
    }

    // ==================== 单条发送失败，达到重试上限 ====================

    @Test
    void shouldCompensateWhenSendFailsAtMaxRetry() {
        // retryCount=9，本次失败后变成 10 == maxRetry，触发补偿
        when(outboxMapper.claimPending(anyString(), eq(BATCH_SIZE), eq(LEASE_SECONDS))).thenReturn(1);
        when(outboxMapper.findClaimed(anyString())).thenReturn(List.of(outbox(1L, 9)));
        when(outboxMapper.markFailed(eq(1L), anyString(), eq(MAX_RETRY))).thenReturn(1);
        when(redisTemplate.hasKey(STOCK_KEY)).thenReturn(true);
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        doThrow(new RuntimeException("mq unavailable"))
                .when(rocketMQTemplate).syncSend(eq(TOPIC), any(Message.class));

        publisher.publishPending();

        ArgumentCaptor<String> claimedBy = ArgumentCaptor.forClass(String.class);
        verify(outboxMapper).claimPending(claimedBy.capture(), eq(BATCH_SIZE), eq(LEASE_SECONDS));
        verify(outboxMapper).markFailed(1L, claimedBy.getValue(), MAX_RETRY);

        // 库存 +1（仅当 stock key 仍存在），并删掉 ordered / limit 两个标记，允许用户重新抢
        verify(valueOperations, times(1)).increment(STOCK_KEY);
        verify(redisTemplate, times(1)).delete(ORDERED_KEY);
        verify(redisTemplate, times(1)).delete(LIMIT_KEY);
    }

    @Test
    void shouldSkipCompensationWhenLeaseLostOnMaxRetry() {
        // 租约过期被其他实例接管：markFailed 返回 0，本实例不能重复回补 Redis 库存
        when(outboxMapper.claimPending(anyString(), eq(BATCH_SIZE), eq(LEASE_SECONDS))).thenReturn(1);
        when(outboxMapper.findClaimed(anyString())).thenReturn(List.of(outbox(1L, 9)));
        when(outboxMapper.markFailed(eq(1L), anyString(), eq(MAX_RETRY))).thenReturn(0);
        doThrow(new RuntimeException("mq unavailable"))
                .when(rocketMQTemplate).syncSend(eq(TOPIC), any(Message.class));

        publisher.publishPending();

        verifyNoInteractions(redisTemplate);
    }

    // ==================== 总开关关闭 ====================

    @Test
    void shouldSkipWholeRoundWhenDisabled() {
        ReflectionTestUtils.setField(publisher, "enabled", false);

        publisher.publishPending();

        // 关闭时连 releaseExpired/claimPending 都不该发，避免多实例里唯一没关的实例之外还抢消息
        verifyNoInteractions(outboxMapper, rocketMQTemplate);
    }

    // ==================== 没抢到 / 没查到消息 ====================

    @Test
    void shouldNotSendWhenNothingClaimed() {
        when(outboxMapper.claimPending(anyString(), eq(BATCH_SIZE), eq(LEASE_SECONDS))).thenReturn(0);
        when(outboxMapper.findClaimed(anyString())).thenReturn(List.of());

        publisher.publishPending();

        verify(outboxMapper).findClaimed(anyString());
        verify(outboxMapper, never()).markSent(any(), anyString());
        verifyNoInteractions(rocketMQTemplate);
        verifyNoInteractions(redisTemplate);
    }

    // ==================== 测试数据 ====================

    /** 模拟 findClaimed 查出的一行：已经被本实例抢占（status=3 且带 claim/lease） */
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
