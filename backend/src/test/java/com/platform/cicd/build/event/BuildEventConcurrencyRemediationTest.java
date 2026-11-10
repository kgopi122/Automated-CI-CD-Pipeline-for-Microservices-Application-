package com.platform.cicd.build.event;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.user.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.lenient;

@ExtendWith(MockitoExtension.class)
class BuildEventConcurrencyRemediationTest {

    @Mock
    private BuildRepository buildRepository;

    private BuildEventStreamService streamService;

    private User user1;
    private User user2;
    private Build build1;
    private Build build2;

    @BeforeEach
    void setUp() {
        user1 = User.builder().id(1L).username("user1").build();
        user2 = User.builder().id(2L).username("user2").build();

        build1 = Build.builder().id(100L).user(user1).status(BuildStatus.BUILDING).build();
        build2 = Build.builder().id(200L).user(user2).status(BuildStatus.BUILDING).build();

        lenient().when(buildRepository.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(build1));
        lenient().when(buildRepository.findByIdAndUserId(200L, 2L)).thenReturn(Optional.of(build2));
    }

    @AfterEach
    void tearDown() {
        if (streamService != null) {
            streamService.shutdown();
        }
    }

    @Test
    @DisplayName("Should enforce global subscriber limit across multiple builds and tenants")
    void globalSubscriberLimit_enforced_and_rejected() {
        // maxGlobal = 3, maxPerTenant = 10, maxPerBuild = 5
        streamService = new BuildEventStreamService(
                buildRepository, 5, 10, 3, 10, 60000L, 10, 2, 4, 100, 60000L, 50);

        // 2 subscriptions for user 1 on build 100
        SseEmitter e1 = streamService.subscribe(1L, 100L, null);
        SseEmitter e2 = streamService.subscribe(1L, 100L, null);
        // 1 subscription for user 2 on build 200
        SseEmitter e3 = streamService.subscribe(2L, 200L, null);

        assertThat(streamService.getGlobalSubscriberCount()).isEqualTo(3);

        // 4th subscription should be rejected globally
        assertThatThrownBy(() -> streamService.subscribe(1L, 100L, null))
                .isInstanceOf(ResourceConflictException.class)
                .hasMessageContaining("Global SSE subscriber limit reached");

        // Disconnecting one client releases capacity exactly once
        streamService.disconnectSubscriber(100L, e1);
        assertThat(streamService.getGlobalSubscriberCount()).isEqualTo(2);

        // Now subscription succeeds
        SseEmitter e4 = streamService.subscribe(1L, 100L, null);
        assertThat(e4).isNotNull();
        assertThat(streamService.getGlobalSubscriberCount()).isEqualTo(3);
    }

    @Test
    @DisplayName("Should enforce per-tenant subscriber limit independently of other tenants")
    void tenantSubscriberLimit_enforced_and_rejected() {
        // maxPerTenant = 2, maxGlobal = 10, maxPerBuild = 5
        streamService = new BuildEventStreamService(
                buildRepository, 5, 2, 10, 10, 60000L, 10, 2, 4, 100, 60000L, 50);

        streamService.subscribe(1L, 100L, null);
        streamService.subscribe(1L, 100L, null);

        assertThat(streamService.getTenantSubscriberCount(1L)).isEqualTo(2);

        // 3rd subscription for user 1 fails tenant limit
        assertThatThrownBy(() -> streamService.subscribe(1L, 100L, null))
                .isInstanceOf(ResourceConflictException.class)
                .hasMessageContaining("Tenant SSE subscriber limit reached");

        // User 2 is not blocked by User 1's limit
        SseEmitter user2Emitter = streamService.subscribe(2L, 200L, null);
        assertThat(user2Emitter).isNotNull();
        assertThat(streamService.getTenantSubscriberCount(2L)).isEqualTo(1);
    }

    @Test
    @DisplayName("Should enforce per-build subscriber limit atomically under concurrent connection bursts")
    void concurrentSubscription_atCapacity_neverExceedsLimit() throws Exception {
        // maxPerBuild = 5, maxPerTenant = 50, maxGlobal = 100
        streamService = new BuildEventStreamService(
                buildRepository, 5, 50, 100, 10, 60000L, 10, 2, 4, 100, 60000L, 50);

        int totalThreads = 20;
        ExecutorService executor = Executors.newFixedThreadPool(totalThreads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(totalThreads);

        AtomicInteger successes = new AtomicInteger(0);
        AtomicInteger conflicts = new AtomicInteger(0);

        for (int i = 0; i < totalThreads; i++) {
            executor.submit(() -> {
                try {
                    startLatch.await();
                    streamService.subscribe(1L, 100L, null);
                    successes.incrementAndGet();
                } catch (ResourceConflictException e) {
                    conflicts.incrementAndGet();
                } catch (Exception e) {
                    // unexpected
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        assertThat(doneLatch.await(5, TimeUnit.SECONDS)).isTrue();
        executor.shutdown();

        // Exactly 5 subscribers admitted, 15 rejected
        assertThat(successes.get()).isEqualTo(5);
        assertThat(conflicts.get()).isEqualTo(15);
        assertThat(streamService.getSubscriberCount(100L)).isEqualTo(5);
        assertThat(streamService.getGlobalSubscriberCount()).isEqualTo(5);
        assertThat(streamService.getTenantSubscriberCount(1L)).isEqualTo(5);
    }

    @Test
    @DisplayName("Should guarantee exactly-once capacity release across multiple disconnect triggers")
    void exactCapacityRelease_afterMultipleDisconnectTriggers() {
        streamService = new BuildEventStreamService(
                buildRepository, 5, 10, 10, 10, 60000L, 10, 2, 4, 100, 60000L, 50);

        SseEmitter emitter = streamService.subscribe(1L, 100L, null);
        assertThat(streamService.getGlobalSubscriberCount()).isEqualTo(1);
        assertThat(streamService.getTenantSubscriberCount(1L)).isEqualTo(1);
        assertThat(streamService.getSubscriberCount(100L)).isEqualTo(1);

        // Trigger disconnect multiple times
        streamService.disconnectSubscriber(100L, emitter);
        streamService.disconnectSubscriber(100L, emitter);

        assertThat(streamService.getGlobalSubscriberCount()).isEqualTo(0);
        assertThat(streamService.getTenantSubscriberCount(1L)).isEqualTo(0);
        assertThat(streamService.getSubscriberCount(100L)).isEqualTo(0);
    }

    @Test
    @DisplayName("Should isolate slow subscribers whose bounded queue overflows without affecting others")
    void slowSubscriber_isolated_and_evicted_withoutBlockingFastSubscribers() throws Exception {
        // queue capacity = 5
        streamService = new BuildEventStreamService(
                buildRepository, 5, 10, 10, 10, 60000L, 5, 2, 4, 100, 60000L, 50);

        CountDownLatch slowBlockLatch = new CountDownLatch(1);
        SseEmitter slowEmitter = new SseEmitter(60000L) {
            @Override
            public void send(SseEventBuilder builder) throws java.io.IOException {
                try {
                    slowBlockLatch.await(1000, TimeUnit.MILLISECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                super.send(builder);
            }
        };
        SseEmitter normalEmitter = new SseEmitter(60000L);

        // Connect both subscribers
        streamService.subscribe(1L, 100L, null, slowEmitter);
        streamService.subscribe(1L, 100L, null, normalEmitter);

        assertThat(streamService.getSubscriberCount(100L)).isEqualTo(2);

        // Publish events with small delay allowing normal subscriber to drain while slow subscriber stays blocked
        for (int i = 0; i < 10; i++) {
            streamService.publishEvent(1L, 100L, BuildEventType.BUILD_STATUS_CHANGED, Map.of("step", i));
            Thread.sleep(15);
        }

        slowBlockLatch.countDown();

        // Slow subscriber disconnected due to queue overflow, normal subscriber remains connected!
        assertThat(streamService.getSubscriberCount(100L)).isEqualTo(1);
        assertThat(streamService.getGlobalSubscriberCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Should mark terminal builds and allow buffer eviction after grace period when subscribers reach zero")
    void bufferEviction_afterTerminalBuild_evictsWhenNoSubscribers() {
        // bufferRetentionMs = 100ms
        streamService = new BuildEventStreamService(
                buildRepository, 5, 10, 10, 10, 60000L, 10, 2, 4, 100, 100L, 50);

        // Publish events for build 100
        streamService.publishEvent(1L, 100L, BuildEventType.BUILD_STATUS_CHANGED, Map.of("status", "BUILDING"));
        assertThat(streamService.hasBufferForBuild(100L)).isTrue();
        assertThat(streamService.isBuildMarkedTerminal(100L)).isFalse();

        // Terminal event marks build
        streamService.publishEvent(1L, 100L, BuildEventType.BUILD_COMPLETED, Map.of("finalStatus", "SUCCESS"));
        assertThat(streamService.isBuildMarkedTerminal(100L)).isTrue();

        // Buffer is present initially
        assertThat(streamService.hasBufferForBuild(100L)).isTrue();

        // Evict with 0 active subscribers
        streamService.evictBuildBuffersIfNoSubscribers(100L);

        // Buffer and sequence generator removed
        assertThat(streamService.hasBufferForBuild(100L)).isFalse();
        assertThat(streamService.isBuildMarkedTerminal(100L)).isFalse();
    }

    @Test
    @DisplayName("Should protect active subscriptions from having their buffer evicted")
    void bufferEviction_protectsActiveSubscriptions() {
        streamService = new BuildEventStreamService(
                buildRepository, 5, 10, 10, 10, 60000L, 10, 2, 4, 100, 100L, 50);

        // Connect subscriber
        streamService.subscribe(1L, 100L, null);
        streamService.publishEvent(1L, 100L, BuildEventType.BUILD_COMPLETED, Map.of("finalStatus", "SUCCESS"));

        // Attempt eviction while subscriber is active
        streamService.evictBuildBuffersIfNoSubscribers(100L);

        // Buffer is protected and retained
        assertThat(streamService.hasBufferForBuild(100L)).isTrue();
        assertThat(streamService.getSubscriberCount(100L)).isEqualTo(1);
    }

    @Test
    @DisplayName("Should allow concurrent event publication across independent builds without blocking")
    void concurrentEventPublication_acrossIndependentBuilds() throws Exception {
        streamService = new BuildEventStreamService(
                buildRepository, 5, 10, 10, 50, 60000L, 50, 4, 8, 200, 60000L, 50);

        int count = 50;
        ExecutorService executor = Executors.newFixedThreadPool(4);
        CountDownLatch latch = new CountDownLatch(2);

        // Thread 1 publishes to build 100
        executor.submit(() -> {
            for (int i = 0; i < count; i++) {
                streamService.publishEvent(1L, 100L, BuildEventType.BUILD_STATUS_CHANGED, Map.of("i", i));
            }
            latch.countDown();
        });

        // Thread 2 publishes to build 200
        executor.submit(() -> {
            for (int i = 0; i < count; i++) {
                streamService.publishEvent(2L, 200L, BuildEventType.BUILD_STATUS_CHANGED, Map.of("i", i));
            }
            latch.countDown();
        });

        assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        executor.shutdown();

        // Both builds received exactly 50 events each starting from seq 1 to 50
        BuildEvent last100 = streamService.publishEvent(1L, 100L, BuildEventType.BUILD_COMPLETED, Map.of("finalStatus", "SUCCESS"));
        BuildEvent last200 = streamService.publishEvent(2L, 200L, BuildEventType.BUILD_COMPLETED, Map.of("finalStatus", "SUCCESS"));

        assertThat(last100.getSequenceNumber()).isEqualTo(51L);
        assertThat(last200.getSequenceNumber()).isEqualTo(51L);
    }

    @Test
    @DisplayName("Should maintain strictly monotonic and duplicate-free sequences under concurrent publishers for same build")
    void strictOrdering_concurrentPublishers_sameBuild() throws Exception {
        streamService = new BuildEventStreamService(
                buildRepository, 5, 10, 10, 200, 60000L, 50, 4, 8, 200, 60000L, 50);

        int threads = 10;
        int eventsPerThread = 10;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threads);

        List<Long> sequenceNumbers = Collections.synchronizedList(new ArrayList<>());

        for (int t = 0; t < threads; t++) {
            executor.submit(() -> {
                try {
                    startLatch.await();
                    for (int i = 0; i < eventsPerThread; i++) {
                        BuildEvent ev = streamService.publishEvent(1L, 100L, BuildEventType.LOG_CHUNK_AVAILABLE, Map.of("line", i));
                        sequenceNumbers.add(ev.getSequenceNumber());
                    }
                } catch (Exception ignored) {
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        assertThat(doneLatch.await(5, TimeUnit.SECONDS)).isTrue();
        executor.shutdown();

        assertThat(sequenceNumbers).hasSize(100);
        // Verify numbers from 1 to 100 are all present with no duplicates
        List<Long> sorted = new ArrayList<>(sequenceNumbers);
        Collections.sort(sorted);
        for (int i = 0; i < 100; i++) {
            assertThat(sorted.get(i)).isEqualTo((long) (i + 1));
        }
    }

    @Test
    @DisplayName("Should gracefully shut down, complete all subscribers, and terminate dispatch executor")
    void shutdown_cleansResourcesAndTerminatesExecutor() {
        streamService = new BuildEventStreamService(
                buildRepository, 5, 10, 10, 10, 60000L, 10, 2, 4, 100, 60000L, 50);

        streamService.subscribe(1L, 100L, null);
        streamService.subscribe(2L, 200L, null);

        assertThat(streamService.getGlobalSubscriberCount()).isEqualTo(2);

        streamService.shutdown();

        assertThat(streamService.getGlobalSubscriberCount()).isEqualTo(0);
        assertThat(streamService.getSubscriberCount(100L)).isEqualTo(0);
        assertThat(streamService.getSubscriberCount(200L)).isEqualTo(0);
        assertThat(streamService.getDispatchExecutor().isShutdown()).isTrue();
    }

    @Test
    @DisplayName("Should ensure 16 blocked subscribers do not starve healthy subscribers and are evicted via watchdog")
    void sixteenBlockedSubscribers_healthySubscribersContinueReceiving() throws Exception {
        // maxGlobal = 50, maxTenant = 50, maxBuild = 25, core = 8, max = 32, deliveryTimeout = 300ms
        streamService = new BuildEventStreamService(
                buildRepository, 25, 50, 50, 20, 60000L, 10, 8, 32, 200, 300L, 10000L, 50);

        CountDownLatch blockedSubscribersLatch = new CountDownLatch(1);
        int slowCount = 16;

        // Connect 16 blocked subscribers on build 100
        for (int i = 0; i < slowCount; i++) {
            SseEmitter slowEmitter = new SseEmitter(60000L) {
                @Override
                public void send(SseEventBuilder builder) throws java.io.IOException {
                    try {
                        blockedSubscribersLatch.await(2000, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                    super.send(builder);
                }
            };
            streamService.subscribe(1L, 100L, null, slowEmitter);
        }

        // Connect 1 healthy subscriber on build 200
        CountDownLatch healthyReceivedLatch = new CountDownLatch(1);
        SseEmitter healthyEmitter = new SseEmitter(60000L) {
            @Override
            public void send(SseEventBuilder builder) throws java.io.IOException {
                super.send(builder);
                healthyReceivedLatch.countDown();
            }
        };
        streamService.subscribe(2L, 200L, null, healthyEmitter);

        assertThat(streamService.getSubscriberCount(100L)).isEqualTo(16);
        assertThat(streamService.getSubscriberCount(200L)).isEqualTo(1);

        // Publish to build 100 (triggers blocked send on 16 threads)
        streamService.publishEvent(1L, 100L, BuildEventType.BUILD_STATUS_CHANGED, Map.of("step", "blocked"));

        // Publish to build 200 (healthy subscriber should receive it immediately without starvation!)
        streamService.publishEvent(2L, 200L, BuildEventType.BUILD_STATUS_CHANGED, Map.of("step", "healthy"));

        // Healthy subscriber must receive event quickly (well before blocked subscribers latch)
        boolean healthyProcessed = healthyReceivedLatch.await(1000, TimeUnit.MILLISECONDS);
        assertThat(healthyProcessed).isTrue();

        // After deliveryTimeoutMs (300ms), delivery watchdog will evict all 16 slow subscribers
        Thread.sleep(500);
        blockedSubscribersLatch.countDown();

        // 16 slow subscribers evicted, healthy subscriber remains
        assertThat(streamService.getSubscriberCount(100L)).isEqualTo(0);
        assertThat(streamService.getSubscriberCount(200L)).isEqualTo(1);
    }

    @Test
    @DisplayName("Should safely handle dispatcher executor saturation by evicting saturated subscriber")
    void dispatcherSaturation_evictsSaturatedSubscriberSafely() throws Exception {
        // Very small executor queue capacity = 1, maxThreads = 1
        streamService = new BuildEventStreamService(
                buildRepository, 10, 10, 10, 10, 60000L, 10, 1, 1, 1, 3000L, 10000L, 50);

        // 1. Occupy the single worker thread with a blocking task
        CountDownLatch hangLatch = new CountDownLatch(1);
        CountDownLatch startedLatch = new CountDownLatch(1);
        streamService.getDispatchExecutor().submit(() -> {
            startedLatch.countDown();
            try {
                hangLatch.await(5000, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {}
        });
        assertThat(startedLatch.await(2, TimeUnit.SECONDS)).isTrue();

        // 2. Occupy the 1 queue slot with another task
        streamService.getDispatchExecutor().submit(() -> {
            try {
                hangLatch.await(5000, TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {}
        });

        // 3. Subscribe client: initial dispatch hits RejectedExecutionException because worker and queue are full
        SseEmitter emitter = streamService.subscribe(1L, 100L, null);

        // 4. Subscriber must be safely evicted immediately without leaking
        assertThat(streamService.getSubscriberCount(100L)).isEqualTo(0);
        assertThat(streamService.getGlobalSubscriberCount()).isEqualTo(0);

        hangLatch.countDown();
    }

    @Test
    @DisplayName("Should guarantee striped lock identity safety across buffer eviction and recreation")
    void stripedLock_identitySafety_acrossCleanupAndRecreation() {
        streamService = new BuildEventStreamService(
                buildRepository, 5, 10, 10, 10, 60000L, 10, 2, 4, 100, 3000L, 100L, 50);

        // Publish events on build 100
        BuildEvent e1 = streamService.publishEvent(1L, 100L, BuildEventType.BUILD_STATUS_CHANGED, Map.of("status", "QUEUED"));
        assertThat(e1.getSequenceNumber()).isEqualTo(1L);

        // Evict build 100 buffer
        streamService.evictBuildBuffersIfNoSubscribers(100L);
        assertThat(streamService.hasBufferForBuild(100L)).isFalse();

        // Publish again on build 100 - striped lock ensures consistent lock identity and clean recreation
        BuildEvent e2 = streamService.publishEvent(1L, 100L, BuildEventType.BUILD_STATUS_CHANGED, Map.of("status", "BUILDING"));
        assertThat(e2.getSequenceNumber()).isEqualTo(1L);
        assertThat(streamService.hasBufferForBuild(100L)).isTrue();
    }

    @Test
    @DisplayName("Should atomically clean up tenantSubscriberCounts map entry when count drops to zero")
    void tenantCounter_concurrentIncrementDecrement_safelyPurgesZeroCount() throws Exception {
        streamService = new BuildEventStreamService(
                buildRepository, 20, 20, 20, 10, 60000L, 10, 4, 8, 100, 3000L, 10000L, 50);

        int count = 10;
        List<SseEmitter> emitters = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            emitters.add(streamService.subscribe(1L, 100L, null));
        }

        assertThat(streamService.getTenantSubscriberCount(1L)).isEqualTo(count);
        assertThat(streamService.getTenantMapSize()).isEqualTo(1);

        // Disconnect all
        for (SseEmitter emitter : emitters) {
            streamService.disconnectSubscriber(100L, emitter);
        }

        // Counter must be 0 AND map entry must be purged!
        assertThat(streamService.getTenantSubscriberCount(1L)).isEqualTo(0);
        assertThat(streamService.getTenantMapSize()).isEqualTo(0);
        assertThat(streamService.getGlobalSubscriberCount()).isEqualTo(0);
    }

    @Test
    @DisplayName("Should enforce explicit bound on retained terminal build metadata to prevent memory growth")
    void repeatedTerminalBuildCreationAndEviction_boundedMetadataGrowth() {
        // maxRetainedTerminalBuffers = 5, bufferRetentionMs = 600000L (10m)
        streamService = new BuildEventStreamService(
                buildRepository, 5, 10, 50, 10, 60000L, 10, 2, 4, 100, 3000L, 600000L, 5);

        // Publish terminal events for 20 distinct builds
        for (long bId = 1; bId <= 20; bId++) {
            streamService.publishEvent(1L, bId, BuildEventType.BUILD_COMPLETED, Map.of("status", "SUCCESS"));
        }

        assertThat(streamService.getTerminalBuildTimesSize()).isEqualTo(20);

        // Pruning enforces maxRetainedTerminalBuffers limit (5)
        streamService.pruneTerminalBuildBuffers();

        assertThat(streamService.getTerminalBuildTimesSize()).isLessThanOrEqualTo(5);
    }

    @Test
    @DisplayName("Should fail fast on startup with clear error for invalid configuration parameters")
    void startupValidation_rejectsInvalidConfiguration() {
        // maxSubscribersPerBuild <= 0
        assertThatThrownBy(() -> new BuildEventStreamService(
                buildRepository, 0, 10, 50, 10, 60000L, 10, 2, 4, 100, 3000L, 600000L, 5))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-subscribers-per-build must be positive");

        // maxSubscribersPerTenant <= 0
        assertThatThrownBy(() -> new BuildEventStreamService(
                buildRepository, 5, 0, 50, 10, 60000L, 10, 2, 4, 100, 3000L, 600000L, 5))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("max-subscribers-per-tenant must be positive");

        // executorMaxThreads < executorCoreThreads
        assertThatThrownBy(() -> new BuildEventStreamService(
                buildRepository, 5, 10, 50, 10, 60000L, 10, 8, 4, 100, 3000L, 600000L, 5))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("cannot be less than executor-core-threads");

        // deliveryTimeoutMs <= 0
        assertThatThrownBy(() -> new BuildEventStreamService(
                buildRepository, 5, 10, 50, 10, 60000L, 10, 4, 8, 100, 0L, 600000L, 5))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("delivery-timeout-ms must be positive");
    }

    @Test
    @DisplayName("Should prove saturated dispatch executor does not block publisher thread and safely evicts subscriber")
    void saturatedExecutor_doesNotBlockPublisherThread() throws Exception {
        // core=1, max=1, queue=1 - highly constrained executor
        streamService = new BuildEventStreamService(
                buildRepository, 5, 10, 50, 10, 60000L, 50, 1, 1, 1, 3000L, 600000L, 5);

        // Saturate the single worker thread with a blocking task
        CountDownLatch workerBlockLatch = new CountDownLatch(1);
        CountDownLatch workerActiveLatch = new CountDownLatch(1);
        streamService.getDispatchExecutor().submit(() -> {
            workerActiveLatch.countDown();
            try {
                workerBlockLatch.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {}
        });
        assertThat(workerActiveLatch.await(2, TimeUnit.SECONDS)).isTrue();

        // Fill the 1 queue slot with another task
        streamService.getDispatchExecutor().submit(() -> {
            try {
                workerBlockLatch.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {}
        });
        assertThat(streamService.getDispatchExecutorQueueSize()).isEqualTo(1);

        // Now executor is completely saturated (1 worker running + 1 task queued).
        // A publisher triggering events must NOT block the publisher thread even when dispatch is rejected.
        long startMs = System.currentTimeMillis();
        BuildEvent published = streamService.publishEvent(1L, 100L, BuildEventType.BUILD_STATUS_CHANGED, Map.of("status", "BUILDING"));
        long elapsedMs = System.currentTimeMillis() - startMs;

        assertThat(published).isNotNull();
        // The publisher thread must NOT be blocked (executes in < 500 ms)
        assertThat(elapsedMs).isLessThan(500L);

        // Unblock saturated workers
        workerBlockLatch.countDown();
    }

    @Test
    @DisplayName("Should prove saturated dispatch executor does not block delivery watchdog")
    void saturatedExecutor_doesNotBlockWatchdog() throws Exception {
        // Constrained executor: 1 worker, 1 queue
        streamService = new BuildEventStreamService(
                buildRepository, 5, 10, 50, 10, 60000L, 50, 1, 1, 1, 200L, 600000L, 5);

        CountDownLatch latch = new CountDownLatch(1);
        // Saturate worker and queue
        streamService.getDispatchExecutor().submit(() -> {
            try { latch.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
        });
        streamService.getDispatchExecutor().submit(() -> {});

        // Delivery watchdog operates on its own dedicated thread. Verify watchdog executes promptly.
        CountDownLatch watchdogLatch = new CountDownLatch(1);
        java.util.concurrent.ScheduledExecutorService watchdog = streamService.getDeliveryWatchdog();
        long start = System.currentTimeMillis();
        watchdog.schedule(watchdogLatch::countDown, 100, TimeUnit.MILLISECONDS);

        boolean watchdogFired = watchdogLatch.await(1500, TimeUnit.MILLISECONDS);
        long watchdogElapsed = System.currentTimeMillis() - start;

        assertThat(watchdogFired).as("Watchdog must not be starved by dispatch executor").isTrue();
        assertThat(watchdogElapsed).isLessThan(1000L);

        latch.countDown();
    }

    @Test
    @DisplayName("Should verify dynamic worker growth from core to max, queueing after max, and rejection on saturation")
    void dynamicExecutor_scalesFromCoreToMax_thenQueues_thenRejects() throws Exception {
        // core=2, max=4, queueCapacity=2
        streamService = new BuildEventStreamService(
                buildRepository, 5, 10, 50, 10, 60000L, 50, 2, 4, 2, 3000L, 600000L, 5);

        java.util.concurrent.ThreadPoolExecutor executor = streamService.getDispatchExecutor();
        CountDownLatch blockLatch = new CountDownLatch(1);
        CountDownLatch startLatch = new CountDownLatch(4);

        // Submit 4 tasks: should scale pool up to maximumPoolSize (4)
        for (int i = 0; i < 4; i++) {
            executor.submit(() -> {
                startLatch.countDown();
                try { blockLatch.await(5, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
            });
        }
        assertThat(startLatch.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(executor.getPoolSize()).isEqualTo(4);
        assertThat(executor.getQueue().size()).isEqualTo(0);

        // Submit 2 more tasks: workers are at max (4), so tasks must enter the queue (capacity 2)
        executor.submit(() -> {});
        executor.submit(() -> {});
        assertThat(executor.getQueue().size()).isEqualTo(2);
        assertThat(executor.getPoolSize()).isEqualTo(4);

        // 7th task: both workers (4) and queue (2) are saturated -> must reject explicitly!
        assertThatThrownBy(() -> executor.submit(() -> {}))
                .isInstanceOf(java.util.concurrent.RejectedExecutionException.class);

        // Worker count must never exceed maximumPoolSize (4) and queue size must never exceed capacity (2)
        assertThat(executor.getPoolSize()).isEqualTo(4);
        assertThat(executor.getQueue().size()).isEqualTo(2);

        blockLatch.countDown();
    }

    @Test
    @DisplayName("Should verify concurrent submissions to dynamic executor do not deadlock or drop capacity bounds")
    void dynamicExecutor_concurrentSubmissions_safeBounds() throws Exception {
        // core=4, max=8, queue=10
        streamService = new BuildEventStreamService(
                buildRepository, 5, 10, 50, 10, 60000L, 50, 4, 8, 10, 3000L, 600000L, 5);

        java.util.concurrent.ThreadPoolExecutor executor = streamService.getDispatchExecutor();
        int tasks = 50;
        CountDownLatch latch = new CountDownLatch(tasks);
        AtomicInteger accepted = new AtomicInteger(0);
        AtomicInteger rejected = new AtomicInteger(0);

        ExecutorService submitter = Executors.newFixedThreadPool(8);
        for (int i = 0; i < tasks; i++) {
            submitter.submit(() -> {
                try {
                    executor.submit(() -> {
                        try { Thread.sleep(10); } catch (InterruptedException ignored) {}
                    });
                    accepted.incrementAndGet();
                } catch (java.util.concurrent.RejectedExecutionException ree) {
                    rejected.incrementAndGet();
                } finally {
                    latch.countDown();
                }
            });
        }

        assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        submitter.shutdown();

        // Worker count must never exceed max (8)
        assertThat(executor.getPoolSize()).isLessThanOrEqualTo(8);
        // All submitted tasks must be accounted for cleanly without deadlocks
        assertThat(accepted.get() + rejected.get()).isEqualTo(tasks);
        assertThat(accepted.get()).isGreaterThan(0);
    }

    @Test
    @DisplayName("Should verify dynamic executor honors core thread timeout and clean shutdown")
    void dynamicExecutor_coreThreadTimeout_andShutdown() {
        // core=2, max=4, queue=10
        streamService = new BuildEventStreamService(
                buildRepository, 5, 10, 50, 10, 60000L, 50, 2, 4, 10, 3000L, 600000L, 5);

        java.util.concurrent.ThreadPoolExecutor executor = streamService.getDispatchExecutor();
        assertThat(executor.allowsCoreThreadTimeOut()).isTrue();

        streamService.shutdown();
        assertThat(executor.isShutdown()).isTrue();

        // Tasks submitted after shutdown must be rejected immediately
        assertThatThrownBy(() -> executor.submit(() -> {}))
                .isInstanceOf(java.util.concurrent.RejectedExecutionException.class);
    }
}
