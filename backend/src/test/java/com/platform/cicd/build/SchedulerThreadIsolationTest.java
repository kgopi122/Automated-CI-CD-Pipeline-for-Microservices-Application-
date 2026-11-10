package com.platform.cicd.build;

import com.platform.cicd.build.orchestration.BuildOrchestrationEngine;
import com.platform.cicd.config.SchedulerConfiguration;
import com.platform.cicd.jenkins.JenkinsApiClient;
import com.platform.cicd.jenkins.JenkinsRecoveryService;
import com.platform.cicd.jenkins.JenkinsService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;

import java.util.Collections;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class SchedulerThreadIsolationTest {

    @Mock
    private BuildRepository buildRepository;

    @Mock
    private BuildService buildService;

    @Mock
    private JenkinsService jenkinsService;

    @Mock
    private JenkinsRecoveryService recoveryService;

    @Mock
    private JenkinsApiClient jenkinsApiClient;

    @Mock
    private BuildOrchestrationEngine orchestrationEngine;

    private BuildWorkerProperties properties;
    private BuildExecutionWorker worker;
    private ThreadPoolTaskScheduler taskScheduler;

    @BeforeEach
    void setUp() {
        properties = new BuildWorkerProperties();
        properties.setEnabled(true);
        properties.setTrackingEnabled(true);
        properties.setMaxBuildsPerPoll(10);
        properties.setMaxConcurrentTriggers(2);

        worker = new BuildExecutionWorker(
                properties,
                buildRepository,
                buildService,
                jenkinsService,
                recoveryService,
                jenkinsApiClient,
                orchestrationEngine
        );
        worker.init();

        // Use the application's actual SchedulerConfiguration
        SchedulerConfiguration config = new SchedulerConfiguration();
        taskScheduler = config.taskScheduler();
    }

    @AfterEach
    void tearDown() {
        if (worker != null) {
            worker.shutdown();
        }
        if (taskScheduler != null) {
            taskScheduler.destroy();
        }
    }

    @Test
    @DisplayName("SchedulerConfiguration must configure a bounded thread pool with at least two threads")
    void schedulerConfiguration_HasBoundedPoolWithMultipleThreads() {
        assertNotNull(taskScheduler);
        int corePoolSize = taskScheduler.getScheduledThreadPoolExecutor().getCorePoolSize();
        assertTrue(corePoolSize >= 2, "TaskScheduler core pool size must be at least 2");
        assertEquals(SchedulerConfiguration.SCHEDULER_POOL_SIZE, corePoolSize);
        assertEquals(SchedulerConfiguration.THREAD_NAME_PREFIX, taskScheduler.getThreadNamePrefix());
    }

    @Test
    @DisplayName("Deliberately blocked dispatch cycle must not prevent tracking cycle from starting and completing")
    void blockedDispatchCycle_DoesNotBlockTrackingCycle() throws Exception {
        CountDownLatch dispatchStartedLatch = new CountDownLatch(1);
        CountDownLatch dispatchBlockLatch = new CountDownLatch(1);
        CountDownLatch trackingCompletedLatch = new CountDownLatch(1);

        AtomicReference<String> dispatchThreadName = new AtomicReference<>();
        AtomicReference<String> trackingThreadName = new AtomicReference<>();

        // 1. Simulate blocked dispatch cycle (e.g. slow network/database during stale recovery)
        doAnswer(invocation -> {
            dispatchThreadName.set(Thread.currentThread().getName());
            dispatchStartedLatch.countDown();
            // Block dispatch cycle until explicitly released
            boolean unblocked = dispatchBlockLatch.await(5, TimeUnit.SECONDS);
            assertTrue(unblocked, "Dispatch block latch was not released in time");
            return Collections.emptyList();
        }).when(recoveryService).recoverStaleTriggerAttempts();

        when(buildRepository.findPendingBuildsForExecution(any(), any())).thenReturn(Collections.emptyList());

        // 2. Configure tracking cycle mocks to record thread and signal completion
        doAnswer(invocation -> {
            trackingThreadName.set(Thread.currentThread().getName());
            trackingCompletedLatch.countDown();
            return Collections.emptyList();
        }).when(buildRepository).findBuildsByStatus(eq(BuildStatus.QUEUED), any(Pageable.class));

        when(buildRepository.findBuildsByStatus(eq(BuildStatus.BUILDING), any(Pageable.class)))
                .thenReturn(Collections.emptyList());

        // 3. Submit dispatch cycle to the scheduler
        Future<?> dispatchFuture = taskScheduler.submit(() -> worker.runDispatchCycle());

        // 4. Wait for dispatch cycle to start and enter blocked state
        assertTrue(dispatchStartedLatch.await(3, TimeUnit.SECONDS), "Dispatch cycle failed to start");
        assertNotNull(dispatchThreadName.get());
        assertTrue(dispatchThreadName.get().startsWith(SchedulerConfiguration.THREAD_NAME_PREFIX));

        // 5. Submit tracking cycle to the scheduler WHILE dispatch is still actively blocked
        Future<?> trackingFuture = taskScheduler.submit(() -> worker.runTrackingCycle());

        // 6. Verify tracking cycle starts and completes successfully on a SEPARATE scheduler thread
        boolean trackingFinished = trackingCompletedLatch.await(3, TimeUnit.SECONDS);
        assertTrue(trackingFinished, "Tracking cycle was blocked by the blocked dispatch cycle!");

        assertNotNull(trackingThreadName.get());
        assertTrue(trackingThreadName.get().startsWith(SchedulerConfiguration.THREAD_NAME_PREFIX));
        assertNotEquals(dispatchThreadName.get(), trackingThreadName.get(),
                "Dispatch cycle and tracking cycle must run on distinct scheduler threads");

        // 7. Verify atomic overlap guard: a concurrent dispatch attempt while blocked is skipped
        worker.runDispatchCycle();
        verify(recoveryService, times(1)).recoverStaleTriggerAttempts();

        // 8. Unblock the dispatch cycle and verify clean completion
        dispatchBlockLatch.countDown();
        dispatchFuture.get(3, TimeUnit.SECONDS);
        trackingFuture.get(3, TimeUnit.SECONDS);

        verify(recoveryService, times(1)).recoverStaleTriggerAttempts();
        verify(buildRepository, atLeastOnce()).findBuildsByStatus(eq(BuildStatus.QUEUED), any(Pageable.class));
    }

    @Test
    @DisplayName("Application shutdown must terminate the scheduler cleanly")
    void schedulerShutdown_TerminatesCleanly() {
        taskScheduler.destroy();
        assertTrue(taskScheduler.getScheduledExecutor().isShutdown(),
                "TaskScheduler executor must be shut down after destroy()");
    }
}

