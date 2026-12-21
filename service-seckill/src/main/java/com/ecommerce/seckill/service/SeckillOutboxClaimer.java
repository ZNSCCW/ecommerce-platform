package com.ecommerce.seckill.service;

import com.ecommerce.seckill.mapper.SeckillOutboxMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 本地消息表抢占事务边界（独立 Bean 避免自调用绕过 {@code @Transactional}）。
 *
 * <p>在同一事务内执行 {@code SELECT id ... FOR UPDATE SKIP LOCKED} 与
 * {@code UPDATE ... WHERE id IN (...)}，消除多实例并发抢锁等待。
 */
@Service
@RequiredArgsConstructor
public class SeckillOutboxClaimer {

    private final SeckillOutboxMapper outboxMapper;

    @Transactional
    public int claimPending(String instanceId, int limit, int leaseSeconds) {
        List<Long> ids = outboxMapper.lockPendingIds(limit);
        if (ids == null || ids.isEmpty()) {
            return 0;
        }
        return outboxMapper.claimByIds(ids, instanceId, leaseSeconds);
    }
}
