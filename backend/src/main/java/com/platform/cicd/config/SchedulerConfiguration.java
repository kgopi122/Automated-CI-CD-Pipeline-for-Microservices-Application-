package com.platform.cicd.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

/**
 * Configures a bounded thread pool task scheduler for Spring's @Scheduled background jobs.
 *
 * <p>Ensures thread isolation between independent cycles:
 * <ul>
 *   <li>The dispatch cycle and the tracking cycle execute concurrently on separate scheduler threads.</li>
 *   <li>A blocked, waiting, or long-running dispatch cycle does not prevent the tracking cycle from starting.</li>
 *   <li>Configures graceful shutdown with task completion timeouts to cleanly terminate during application shutdown.</li>
 * </ul>
 */
@Configuration
public class SchedulerConfiguration {

    public static final int SCHEDULER_POOL_SIZE = 4;
    public static final String THREAD_NAME_PREFIX = "cicd-scheduler-";
    public static final int AWAIT_TERMINATION_SECONDS = 10;

    @Bean(name = "taskScheduler")
    public ThreadPoolTaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(SCHEDULER_POOL_SIZE);
        scheduler.setThreadNamePrefix(THREAD_NAME_PREFIX);
        scheduler.setWaitForTasksToCompleteOnShutdown(true);
        scheduler.setAwaitTerminationSeconds(AWAIT_TERMINATION_SECONDS);
        scheduler.initialize();
        return scheduler;
    }
}

