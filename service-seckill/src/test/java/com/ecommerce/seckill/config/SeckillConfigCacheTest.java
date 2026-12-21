package com.ecommerce.seckill.config;

import com.ecommerce.seckill.entity.SeckillActivity;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * {@link SeckillConfigCache} 有界容量与过期清理测试，及 {@link SeckillSchedulingConfig} 线程池测试。
 */
class SeckillConfigCacheTest {

    @Test
    void shouldEnforceMaxEntriesBoundAndProtectHotEntriesFromNullPenetrationFlood() {
        SeckillConfigCache cache = new SeckillConfigCache(16);

        // 先写入 8 个有效热点活动
        for (long i = 1; i <= 8; i++) {
            long id = i;
            SeckillActivity a = new SeckillActivity();
            a.setId(id);
            cache.getActivity(id, ignored -> a);
        }

        // 模拟随机不存在 ID 穿透攻击（远超容量上限）
        for (long i = 1000; i < 1200; i++) {
            cache.getActivity(i, ignored -> null);
        }

        assertThat(cache.size()).isLessThanOrEqualTo(cache.getMaxEntries());

        // 有效热点活动未被空值洪峰挤出缓存
        for (long i = 1; i <= 8; i++) {
            SeckillActivity cached = cache.getActivity(i, ignored -> {
                throw new AssertionError("热配置不应被空值缓存驱逐: id=" + ignored);
            });
            assertThat(cached).isNotNull();
        }
    }

    @Test
    void shouldBoundSizeEvenForValidEntriesBeyondMaxEntries() {
        SeckillConfigCache cache = new SeckillConfigCache(16);

        for (long i = 1; i <= 50; i++) {
            long id = i;
            SeckillActivity a = new SeckillActivity();
            a.setId(id);
            cache.getActivity(id, ignored -> a);
        }

        assertThat(cache.size()).isLessThanOrEqualTo(16);
    }

    @Test
    void schedulingConfigShouldProvideDedicatedMultiThreadTaskScheduler() {
        SeckillSchedulingConfig config = new SeckillSchedulingConfig();
        ThreadPoolTaskScheduler scheduler = config.taskScheduler(4);

        assertThat(scheduler.getPoolSize()).isEqualTo(4);
        assertThat(scheduler.getThreadNamePrefix()).isEqualTo("seckill-sched-");
    }
}
