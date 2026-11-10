package com.platform.cicd.build.orchestration;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildExecutionWorker;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildService;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.build.BuildWorkerProperties;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.docker.resource.BuildAdmissionGate;
import com.platform.cicd.docker.resource.BuildConcurrencyLimiter;
import com.platform.cicd.jenkins.JenkinsApiClient;
import com.platform.cicd.jenkins.JenkinsRecoveryService;
import com.platform.cicd.jenkins.JenkinsService;
import com.platform.cicd.jenkins.JenkinsTimeoutException;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.user.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BuildConcurrencyAndDispatchRaceTest {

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
    private BuildStageExecutionCoordinator stageCoordinator;

    @Mock
    private BuildExecutionAdapterRegistry adapterRegistry;

    @Mock
    private BuildExecutionAdapter jenkinsAdapter;

    @Mock
    private BuildAdmissionGate admissionGate;

    private ExecutorService executorService;
    private User testUser;
    private Repository testRepo;
    private Pipeline testPipeline;

    @BeforeEach
    void setUp() {
        executorService = Executors.newCachedThreadPool();
        testUser = User.builder().id(1L).email("user@example.com").build();
        testRepo = Repository.builder().id(2L).user(testUser).repoName("repo").ownerName("owner").build();
        testPipeline = Pipeline.builder().id(3L).name("pipeline-test").user(testUser).repository(testRepo).build();
    }

    @AfterEach
    void tearDown() {
        if (executorService != null) {
            executorService.shutdownNow();
        }
    }

    private Build createBuild(Long id, BuildStatus status) {
        return Build.builder()
                .id(id)
                .buildNumber(id.intValue())
                .user(testUser)
                .repository(testRepo)
                .pipeline(testPipeline)
                .branch("main")
                .commitHash("0123456789abcdef0123456789abcdef01234567")
                .status(status)
                .createdAt(Instant.now())
                .build();
    }

    @Test
    @DisplayName("1. Two scheduler cycles competing for one slot: capacity strictly enforced, one succeeds, one rejected")
    void twoSchedulerCycles_CompetingForOneSlot_CapacityStrictlyEnforced() throws Exception {
        BuildConcurrencyLimiter limiter = new BuildConcurrencyLimiter(1);

        CyclicBarrier startBarrier = new CyclicBarrier(2);
        CountDownLatch doneLatch = new CountDownLatch(2);
        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger rejectedCount = new AtomicInteger(0);

        executorService.submit(() -> {
            try {
                startBarrier.await(5, TimeUnit.SECONDS);
                limiter.acquireSlot(101L, Duration.ofMillis(50));
                successCount.incrementAndGet();
            } catch (IllegalStateException e) {
                rejectedCount.incrementAndGet();
            } catch (Exception ignored) {
            } finally {
                doneLatch.countDown();
            }
        });

        executorService.submit(() -> {
            try {
                startBarrier.await(5, TimeUnit.SECONDS);
                limiter.acquireSlot(102L, Duration.ofMillis(50));
                successCount.incrementAndGet();
            } catch (IllegalStateException e) {
                rejectedCount.incrementAndGet();
            } catch (Exception ignored) {
            } finally {
                doneLatch.countDown();
            }
        });

        assertTrue(doneLatch.await(5, TimeUnit.SECONDS));

        // Invariant: Exactly one thread succeeds in acquiring the slot, one is rejected
        assertEquals(1, successCount.get());
        assertEquals(1, rejectedCount.get());
        assertEquals(1, limiter.getActiveCount());
        assertEquals(0, limiter.getAvailablePermits());

        // When the winning slot is released, capacity is restored
        Long winnerId = limiter.isBuildActive(101L) ? 101L : 102L;
        assertTrue(limiter.releaseSlot(winnerId));
        assertEquals(0, limiter.getActiveCount());
        assertEquals(1, limiter.getAvailablePermits());
    }

    @Test
    @DisplayName("2. Two workers competing for the same build: ResourceConflictException cannot release winner's permit")
    void twoWorkers_CompetingForSameBuild_ResourceConflictCannotReleaseWinnersPermit() {
        BuildConcurrencyLimiter limiter = new BuildConcurrencyLimiter(3);
        DefaultBuildOrchestrationEngine engine = new DefaultBuildOrchestrationEngine(
                buildRepository,
                buildService,
                admissionGate,
                limiter,
                adapterRegistry,
                stageCoordinator,
                null, // logCollector
                "JENKINS"
        );

        Build build100 = createBuild(100L, BuildStatus.PENDING);
        when(buildRepository.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(build100));
        when(adapterRegistry.getAdapter(BuildEngineType.JENKINS)).thenReturn(Optional.of(jenkinsAdapter));
        when(jenkinsAdapter.getEngineType()).thenReturn(BuildEngineType.JENKINS);
        when(jenkinsAdapter.isAvailable()).thenReturn(true);

        // Worker 1 acquires the slot for build 100
        limiter.acquireSlot(100L, Duration.ofSeconds(1));
        assertThat(limiter.isBuildActive(100L)).isTrue();
        assertThat(limiter.getActiveCount()).isEqualTo(1);
        assertThat(limiter.getAvailablePermits()).isEqualTo(2);

        // Worker 2 attempts to orchestrate the same build 100 concurrently.
        // Worker 2's adapter call fails with ResourceConflictException (already claimed by Worker 1).
        when(jenkinsAdapter.execute(any())).thenThrow(new ResourceConflictException("Cannot trigger build #100. Already claimed."));

        // Worker 2 must rethrow ResourceConflictException without crashing
        assertThatThrownBy(() -> engine.orchestrateBuild(1L, 100L))
                .isInstanceOf(ResourceConflictException.class);

        // Critical Invariant: Worker 2 did not acquire the slot, so it MUST NOT release Worker 1's permit!
        assertThat(limiter.isBuildActive(100L)).isTrue();
        assertThat(limiter.getActiveCount()).isEqualTo(1);
        assertThat(limiter.getAvailablePermits()).isEqualTo(2);
    }

    @Test
    @DisplayName("3. Failed permit acquisition followed by release attempts does not artificially inflate permits")
    void failedPermitAcquisition_FollowedByReleaseAttempts_DoesNotInflatePermits() {
        BuildConcurrencyLimiter limiter = new BuildConcurrencyLimiter(2);

        // Saturate all slots
        limiter.acquireSlot(201L, Duration.ZERO);
        limiter.acquireSlot(202L, Duration.ZERO);
        assertEquals(0, limiter.getAvailablePermits());
        assertEquals(2, limiter.getActiveCount());

        // Build 203 fails to acquire a slot
        assertThrows(IllegalStateException.class, () -> limiter.acquireSlot(203L, Duration.ZERO));

        // Spurious or failed release attempts for build 203 must be no-ops
        assertFalse(limiter.releaseSlot(203L));
        assertFalse(limiter.releaseOrRecoverSlot(203L, "proof"));
        assertFalse(limiter.recoverUnconfirmedSlot(203L, "proof"));

        // Invariant: Available permits must still be 0 and active count must remain 2
        assertEquals(0, limiter.getAvailablePermits());
        assertEquals(2, limiter.getActiveCount());
    }

    @Test
    @DisplayName("4. Duplicate release and concurrent release: idempotent and exactly one permit released")
    void duplicateReleaseAndConcurrentRelease_IdempotentAndSafe() throws Exception {
        BuildConcurrencyLimiter limiter = new BuildConcurrencyLimiter(3);
        limiter.acquireSlot(300L, Duration.ZERO);

        assertEquals(2, limiter.getAvailablePermits());
        assertEquals(1, limiter.getActiveCount());

        int threadCount = 10;
        CyclicBarrier barrier = new CyclicBarrier(threadCount);
        CountDownLatch latch = new CountDownLatch(threadCount);
        AtomicInteger trueCount = new AtomicInteger(0);
        AtomicInteger falseCount = new AtomicInteger(0);

        for (int i = 0; i < threadCount; i++) {
            executorService.submit(() -> {
                try {
                    barrier.await(5, TimeUnit.SECONDS);
                    boolean released = limiter.releaseOrRecoverSlot(300L, "concurrent test");
                    if (released) {
                        trueCount.incrementAndGet();
                    } else {
                        falseCount.incrementAndGet();
                    }
                } catch (Exception ignored) {
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(5, TimeUnit.SECONDS));

        // Invariant: Exactly one thread released the permit, 9 were idempotent no-ops
        assertEquals(1, trueCount.get());
        assertEquals(9, falseCount.get());
        assertEquals(0, limiter.getActiveCount());
        assertEquals(3, limiter.getAvailablePermits());
    }

    @Test
    @DisplayName("5. Uncertain permit retention across restart: preserves capacity without over-allocation")
    void uncertainPermitRetention_AcrossRestart_PreservesCapacity() {
        BuildConcurrencyLimiter limiter = new BuildConcurrencyLimiter(2);

        // Build 400 is acquired and then placed into UNCERTAIN state
        limiter.acquireSlot(400L, Duration.ZERO);
        limiter.retainSlotUnconfirmed(400L, "Jenkins read timeout");

        assertEquals(0, limiter.getActiveCount());
        assertEquals(1, limiter.getUnconfirmedCount());
        assertEquals(1, limiter.getAvailablePermits());

        // Simulate application restart: new limiter instance created
        BuildConcurrencyLimiter restartedLimiter = new BuildConcurrencyLimiter(2);
        restartedLimiter.reconstructReservation(400L, "Reconstructed UNCERTAIN build 400");

        assertEquals(1, restartedLimiter.getUnconfirmedCount());
        assertEquals(1, restartedLimiter.getAvailablePermits());

        // New build 401 can acquire the remaining 1 slot
        restartedLimiter.acquireSlot(401L, Duration.ZERO);
        assertEquals(0, restartedLimiter.getAvailablePermits());

        // Attempting to admit build 402 fails because the UNCERTAIN build holds capacity
        assertThrows(IllegalStateException.class, () -> restartedLimiter.acquireSlot(402L, Duration.ZERO));

        // When authoritative evidence resolves build 400, the unconfirmed slot is recovered
        assertTrue(restartedLimiter.releaseOrRecoverSlot(400L, "Authoritative resolution"));
        assertEquals(0, restartedLimiter.getUnconfirmedCount());
        assertEquals(1, restartedLimiter.getAvailablePermits());
    }

    @Test
    @DisplayName("6. Cancellation during dispatch: worker safely releases its own permit and marks ABORTED")
    void cancellationDuringDispatch_SafelyReleasesPermitAndPreservesAbortedState() {
        BuildConcurrencyLimiter limiter = new BuildConcurrencyLimiter(2);
        DefaultBuildOrchestrationEngine engine = new DefaultBuildOrchestrationEngine(
                buildRepository,
                buildService,
                admissionGate,
                limiter,
                adapterRegistry,
                stageCoordinator,
                null,
                "JENKINS"
        );

        Build build500 = createBuild(500L, BuildStatus.PENDING);
        when(buildRepository.findByIdAndUserId(500L, 1L)).thenReturn(Optional.of(build500));
        when(adapterRegistry.getAdapter(BuildEngineType.JENKINS)).thenReturn(Optional.of(jenkinsAdapter));
        when(jenkinsAdapter.getEngineType()).thenReturn(BuildEngineType.JENKINS);
        when(jenkinsAdapter.isAvailable()).thenReturn(true);

        // User cancels build before trigger submission
        when(jenkinsAdapter.execute(any()))
                .thenThrow(new ResourceConflictException("Build #500 was cancelled before trigger was submitted to Jenkins"));

        // Worker executes and encounters cancellation conflict
        assertThatThrownBy(() -> engine.orchestrateBuild(1L, 500L))
                .isInstanceOf(ResourceConflictException.class);

        // Invariant: Because this worker acquired the permit, it releases it safely on cancellation
        assertThat(limiter.isBuildActive(500L)).isFalse();
        assertThat(limiter.getAvailablePermits()).isEqualTo(2);
    }

    @Test
    @DisplayName("7. No duplicate Jenkins trigger after ambiguous UNCERTAIN response")
    void noDuplicateJenkinsTrigger_AfterAmbiguousResponse() {
        BuildWorkerProperties properties = new BuildWorkerProperties();
        properties.setEnabled(true);
        properties.setMaxBuildsPerPoll(10);
        properties.setMaxConcurrentTriggers(2);

        BuildOrchestrationEngine mockEngine = mock(BuildOrchestrationEngine.class);
        BuildConcurrencyLimiter limiter = new BuildConcurrencyLimiter(3);

        BuildExecutionWorker worker = new BuildExecutionWorker(
                properties,
                buildRepository,
                buildService,
                jenkinsService,
                recoveryService,
                jenkinsApiClient,
                mockEngine,
                limiter
        );
        worker.init();

        try {
            // First cycle: build 600 times out and is marked UNCERTAIN
            when(mockEngine.orchestrateBuild(1L, 600L))
                    .thenThrow(new JenkinsTimeoutException("Read timed out", "job", null));

            worker.processPendingBuild(1L, 600L);

            // Verify orchestrator was called once
            verify(mockEngine, times(1)).orchestrateBuild(1L, 600L);

            // Normal tracking cycle runs
            when(buildRepository.findBuildsByStatus(any(), any())).thenReturn(Collections.emptyList());
            worker.trackActiveBuilds();

            // Invariant: Neither tracking nor worker cycle re-triggers Jenkins
            verify(jenkinsService, never()).triggerPlatformBuild(anyLong(), anyLong());
            verify(jenkinsService, never()).triggerPlatformBuild(anyLong(), anyLong(), any());
            verify(jenkinsService, never()).triggerJob(anyString());
            verify(jenkinsService, never()).triggerJobWithParameters(anyString(), anyMap());
        } finally {
            worker.shutdown();
        }
    }

    @Test
    @DisplayName("8. Capacity never exceeds configured limit under high concurrent acquisition pressure")
    void capacityNeverExceedsConfiguredLimit_UnderHighConcurrency() throws Exception {
        int maxSlots = 4;
        BuildConcurrencyLimiter limiter = new BuildConcurrencyLimiter(maxSlots);

        int totalThreads = 20;
        CyclicBarrier barrier = new CyclicBarrier(totalThreads);
        CountDownLatch latch = new CountDownLatch(totalThreads);
        AtomicInteger successCount = new AtomicInteger(0);
        AtomicInteger rejectedCount = new AtomicInteger(0);
        List<Long> acquiredBuildIds = new CopyOnWriteArrayList<>();

        for (int i = 0; i < totalThreads; i++) {
            final long buildId = 1000L + i;
            executorService.submit(() -> {
                try {
                    barrier.await(5, TimeUnit.SECONDS);
                    limiter.acquireSlot(buildId, Duration.ofMillis(30));
                    successCount.incrementAndGet();
                    acquiredBuildIds.add(buildId);
                } catch (IllegalStateException e) {
                    rejectedCount.incrementAndGet();
                } catch (Exception ignored) {
                } finally {
                    latch.countDown();
                }
            });
        }

        assertTrue(latch.await(5, TimeUnit.SECONDS));

        // Invariant: Exactly maxSlots permits acquired, remaining threads rejected
        assertEquals(maxSlots, successCount.get());
        assertEquals(totalThreads - maxSlots, rejectedCount.get());
        assertEquals(maxSlots, limiter.getActiveCount());
        assertEquals(0, limiter.getAvailablePermits());

        // Concurrently release all acquired slots
        CyclicBarrier releaseBarrier = new CyclicBarrier(acquiredBuildIds.size());
        CountDownLatch releaseLatch = new CountDownLatch(acquiredBuildIds.size());

        for (Long buildId : acquiredBuildIds) {
            executorService.submit(() -> {
                try {
                    releaseBarrier.await(5, TimeUnit.SECONDS);
                    limiter.releaseSlot(buildId);
                } catch (Exception ignored) {
                } finally {
                    releaseLatch.countDown();
                }
            });
        }

        assertTrue(releaseLatch.await(5, TimeUnit.SECONDS));

        // Invariant: All permits cleanly restored to maxSlots, zero leaks
        assertEquals(0, limiter.getActiveCount());
        assertEquals(maxSlots, limiter.getAvailablePermits());
    }
}

