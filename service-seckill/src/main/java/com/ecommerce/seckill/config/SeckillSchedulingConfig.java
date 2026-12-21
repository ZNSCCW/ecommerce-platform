package com.ecommerce.seckill.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * 秒杀服务定时任务独立线程池配置。
 *
 * <p>Spring Boot 默认 {@code @Scheduled} 只有一个单线程调度器，
 * {@code SeckillOutboxPublisher}（200ms 投递）与 {@code SeckillOrderService#reconcile}（60s 对账，含 Feign 调用）
 * 共用单线程会导致对账阻塞 Outbox 投递。此处显式配置多线程 {@link ThreadPoolTaskScheduler} 隔离两者。
 */
@Configuration
public class SeckillSchedulingConfig {

    @Bean(name = "taskScheduler")
    public ThreadPoolTaskScheduler taskScheduler(
            @Value("${seckill.scheduler.pool-size:4}") int poolSize) {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(Math.max(2, poolSize));
        scheduler.setThreadNamePrefix("seckill-sched-");
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(15);
        return scheduler;
    }
}
