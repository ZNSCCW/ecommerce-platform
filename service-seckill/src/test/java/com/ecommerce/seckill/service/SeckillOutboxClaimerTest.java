package com.ecommerce.seckill.service;

import com.ecommerce.seckill.mapper.SeckillOutboxMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link SeckillOutboxClaimer} 单元测试：验证事务内先 SKIP LOCKED 锁 ID 再批量更新。
 */
@ExtendWith(MockitoExtension.class)
class SeckillOutboxClaimerTest {

    @Mock
    private SeckillOutboxMapper outboxMapper;

    @InjectMocks
    private SeckillOutboxClaimer claimer;

    @Test
    void claimPending_locksIdsWithSkipLockedAndClaimsThem() {
        List<Long> ids = List.of(10L, 11L, 12L);
        when(outboxMapper.lockPendingIds(200)).thenReturn(ids);
        when(outboxMapper.claimByIds(ids, "inst-1", 30)).thenReturn(3);

        int claimed = claimer.claimPending("inst-1", 200, 30);

        assertThat(claimed).isEqualTo(3);
        InOrder order = inOrder(outboxMapper);
        order.verify(outboxMapper).lockPendingIds(200);
        order.verify(outboxMapper).claimByIds(ids, "inst-1", 30);
    }

    @Test
    void claimPending_whenNoIdsLocked_returnsZeroWithoutClaimUpdate() {
        when(outboxMapper.lockPendingIds(200)).thenReturn(List.of());

        int claimed = claimer.claimPending("inst-1", 200, 30);

        assertThat(claimed).isZero();
        verify(outboxMapper, never()).claimByIds(anyList(), anyString(), anyInt());
    }
}
