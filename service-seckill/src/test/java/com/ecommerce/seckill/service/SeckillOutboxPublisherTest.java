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

        publisher.publishPending();

        // 一轮内的顺序：先回收过期租约 → 再抢占 → 最后只查自己名下的消息
        InOrder order = inOrder(outboxMapper);
        order.verify(outboxMapper).releaseExpired();
        order.verify(outboxMapper).claimPending(anyString(), eq(BATCH_SIZE), eq(LEASE_SECONDS));
        order.verify(outboxMapper).findClaimed(anyString());

        // 抢占与查询必须使用同一个实例标识，否则会去投递别的实例抢到的消息
        ArgumentCaptor<String> claimedBy = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> queriedBy = ArgumentCaptor.forClass(String.class);
        verify(outboxMapper).claimPending(claimedBy.capture(), eq(BATCH_SIZE), eq(LEASE_SECONDS));
        verify(outboxMapper).findClaimed(queriedBy.capture());
        assertThat(claimedBy.getValue()).isNotBlank().isEqualTo(queriedBy.getValue());

        // 抢到 2 条就发 2 条
        verify(rocketMQTemplate, times(2)).syncSend(eq(TOPIC), any(Message.class));

        // 两条都回写 status=1，并清空占用信息，把行彻底交还
        ArgumentCaptor<SeckillOutbox> updated = ArgumentCaptor.forClass(SeckillOutbox.class);
        verify(outboxMapper, times(2)).updateById(updated.capture());
        assertThat(updated.getAllValues()).extracting(SeckillOutbox::getId).containsExactly(1L, 2L);
        assertThat(updated.getAllValues()).allSatisfy(msg -> {
            assertThat(msg.getStatus()).isEqualTo(SeckillOutbox.SENT);
            assertThat(msg.getClaimedBy()).isNull();
            assertThat(msg.getLeaseUntil()).isNull();
        });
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

        ArgumentCaptor<SeckillOutbox> updated = ArgumentCaptor.forClass(SeckillOutbox.class);
        verify(outboxMapper).updateById(updated.capture());
        SeckillOutbox saved = updated.getValue();
        // retry_count 0 → 1，状态放回 PENDING 等下一轮，并释放占用
        assertThat(saved.getRetryCount()).isEqualTo(1);
        assertThat(saved.getStatus()).isEqualTo(SeckillOutbox.PENDING);
        assertThat(saved.getClaimedBy()).isNull();
        assertThat(saved.getLeaseUntil()).isNull();
        // 未到上限不能回补库存，否则同一份库存会被重复回补
        verifyNoInteractions(redisTemplate);
    }

    // ==================== 单条发送失败，达到重试上限 ====================

    @Test
    void shouldCompensateWhenSendFailsAtMaxRetry() {
        // retryCount=9，本次失败后变成 10 == maxRetry，触发补偿
        when(outboxMapper.claimPending(anyString(), eq(BATCH_SIZE), eq(LEASE_SECONDS))).thenReturn(1);
        when(outboxMapper.findClaimed(anyString())).thenReturn(List.of(outbox(1L, 9)));
        when(redisTemplate.opsForValue()).thenReturn(valueOperations);
        doThrow(new RuntimeException("mq unavailable"))
                .when(rocketMQTemplate).syncSend(eq(TOPIC), any(Message.class));

        publisher.publishPending();

        ArgumentCaptor<SeckillOutbox> updated = ArgumentCaptor.forClass(SeckillOutbox.class);
        verify(outboxMapper).updateById(updated.capture());
        SeckillOutbox saved = updated.getValue();
        assertThat(saved.getRetryCount()).isEqualTo(MAX_RETRY);
        assertThat(saved.getStatus()).isEqualTo(SeckillOutbox.FAILED);
        assertThat(saved.getClaimedBy()).isNull();
        assertThat(saved.getLeaseUntil()).isNull();

        // 库存 +1，并删掉 ordered / limit 两个标记，允许用户重新抢
        verify(valueOperations, times(1)).increment(STOCK_KEY);
        verify(redisTemplate, times(1)).delete(ORDERED_KEY);
        verify(redisTemplate, times(1)).delete(LIMIT_KEY);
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
        verify(outboxMapper, never()).updateById(any());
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
