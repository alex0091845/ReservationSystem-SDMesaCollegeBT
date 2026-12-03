package com.reservation.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

/**
 * Turns on {@code @Async} (used by EmailService) and {@code @Scheduled} (used by
 * the reminder job), and provides the bounded executor that mail is sent on.
 */
@Configuration
@EnableAsync
@EnableScheduling
public class AsyncConfig {
    public static final String MAIL_EXECUTOR = "mailExecutor";

    private static final Logger log = LoggerFactory.getLogger(AsyncConfig.class);

    // Small fixed pool with a bounded queue: a burst of emails waits in the queue
    // instead of spawning unlimited threads. Each send can block for up to the
    // SMTP timeouts, so two threads keep one slow message from stalling the rest.
    @Bean(name = MAIL_EXECUTOR)
    public ThreadPoolTaskExecutor mailExecutor() {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(2);
        executor.setMaxPoolSize(2);
        executor.setQueueCapacity(500);
        executor.setThreadNamePrefix("mail-");
        // The default policy throws TaskRejectedException into the calling request
        // thread. Email is best-effort, so a full queue drops the message instead.
        executor.setRejectedExecutionHandler((task, pool) ->
            log.warn("Mail queue is full; dropping an email"));
        // Let queued mail finish on a normal shutdown, but never hang a deploy.
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(15);
        return executor;
    }
}
