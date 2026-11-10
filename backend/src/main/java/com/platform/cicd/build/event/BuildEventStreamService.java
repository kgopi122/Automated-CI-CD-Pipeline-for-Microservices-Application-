package com.platform.cicd.build.event;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStage;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.common.SecureLogSanitizer;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionPhase;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Tenant-aware Server-Sent Events (SSE) publishing, subscription, and buffer management service.
 *
 * <p>Key Guarantees & Resource Safeguards:
 * <ul>
 *   <li>Enforces atomic admission across Global, Per-Tenant, and Per-Build limits.</li>
 *   <li>Guarantees exactly-once counter release across all disconnect paths.</li>
 *   <li>Uses atomic {@link ConcurrentHashMap#compute} to ensure zero-count tenant entries are immediately evicted.</li>
 *   <li>Striped Locking: fixed array of 128 {@link ReentrantLock} instances provides fine-grained concurrency with zero lock registry leaks.</li>
 *   <li>Slow-subscriber fairness: bounded per-slice queue draining and delivery timeout watchdog prevent stalled socket writes from blocking shared workers.</li>
 *   <li>Bounded shared {@link ThreadPoolExecutor} dispatch architecture with configurable thread and queue capacities.</li>
 *   <li>Lifecycle-aware buffer eviction prunes terminal build buffers and metadata after a configurable grace period.</li>
 * </ul>
 */
@Service
@Slf4j
public class BuildEventStreamService {

    private static final int STRIPE_COUNT = 128;
    private final ReentrantLock[] buildStripes = new ReentrantLock[STRIPE_COUNT];

    private final BuildRepository buildRepository;
    private final int maxSubscribersPerBuild;
    private final int maxSubscribersPerTenant;
    private final int maxGlobalSubscribers;
    private final int ringBufferSize;
    private final long sseTimeoutMs;
    private final int subscriberQueueCapacity;
    private final long deliveryTimeoutMs;
    private final long bufferRetentionMs;
    private final int maxRetainedTerminalBuffers;

    // Global and tenant subscriber admission counters
    private final AtomicInteger globalSubscriberCount = new AtomicInteger(0);
    private final ConcurrentHashMap<Long, AtomicInteger> tenantSubscriberCounts = new ConcurrentHashMap<>();

    // buildId -> list of active SseSubscription
    private final Map<Long, List<SseSubscription>> buildSubscribers = new ConcurrentHashMap<>();

    // buildId -> monotonically increasing sequence generator
    private final Map<Long, AtomicLong> sequenceGenerators = new ConcurrentHashMap<>();

    // buildId -> fixed-size event replay ring buffer
    private final Map<Long, List<BuildEvent>> eventBuffers = new ConcurrentHashMap<>();

    // buildId -> timestamp when build reached terminal status (for grace period eviction)
    private final Map<Long, Instant> terminalBuildTimes = new ConcurrentHashMap<>();

    // buildId -> most recent delivery diagnostics (for verification, testing, and observability)
    private final ConcurrentHashMap<Long, DeliveryDiagnostics> lastDiagnostics = new ConcurrentHashMap<>();

    // Bounded shared thread pool for asynchronous SSE network dispatch
    private final ThreadPoolExecutor dispatchExecutor;

    // Watchdog executor for bounding slow network writes
    private final ScheduledExecutorService deliveryWatchdog;

    @Autowired
    public BuildEventStreamService(
            BuildRepository buildRepository,
            @Value("${app.build.sse.max-subscribers-per-build:50}") int maxSubscribersPerBuild,
            @Value("${app.build.sse.max-subscribers-per-tenant:50}") int maxSubscribersPerTenant,
            @Value("${app.build.sse.max-global-subscribers:200}") int maxGlobalSubscribers,
            @Value("${app.build.sse.ring-buffer-size:100}") int ringBufferSize,
            @Value("${app.build.sse.timeout-ms:1800000}") long sseTimeoutMs,
            @Value("${app.build.sse.subscriber-queue-capacity:50}") int subscriberQueueCapacity,
            @Value("${app.build.sse.executor-core-threads:8}") int executorCoreThreads,
            @Value("${app.build.sse.executor-max-threads:32}") int executorMaxThreads,
            @Value("${app.build.sse.executor-queue-capacity:500}") int executorQueueCapacity,
            @Value("${app.build.sse.delivery-timeout-ms:3000}") long deliveryTimeoutMs,
            @Value("${app.build.sse.buffer-retention-ms:600000}") long bufferRetentionMs,
            @Value("${app.build.sse.max-retained-terminal-buffers:500}") int maxRetainedTerminalBuffers) {

        validateConfiguration(maxSubscribersPerBuild, maxSubscribersPerTenant, maxGlobalSubscribers,
                ringBufferSize, sseTimeoutMs, subscriberQueueCapacity, executorCoreThreads,
                executorMaxThreads, executorQueueCapacity, deliveryTimeoutMs, bufferRetentionMs,
                maxRetainedTerminalBuffers);

        this.buildRepository = buildRepository;
        this.maxSubscribersPerBuild = maxSubscribersPerBuild;
        this.maxSubscribersPerTenant = maxSubscribersPerTenant;
        this.maxGlobalSubscribers = maxGlobalSubscribers;
        this.ringBufferSize = ringBufferSize;
        this.sseTimeoutMs = sseTimeoutMs;
        this.subscriberQueueCapacity = subscriberQueueCapacity;
        this.deliveryTimeoutMs = deliveryTimeoutMs;
        this.bufferRetentionMs = bufferRetentionMs;
        this.maxRetainedTerminalBuffers = maxRetainedTerminalBuffers;

        for (int i = 0; i < STRIPE_COUNT; i++) {
            buildStripes[i] = new ReentrantLock();
        }

        DispatchTaskQueue taskQueue = new DispatchTaskQueue(executorQueueCapacity);

        this.dispatchExecutor = new ThreadPoolExecutor(
                executorCoreThreads,
                executorMaxThreads,
                60L, TimeUnit.SECONDS,
                taskQueue,
                r -> {
                    Thread t = new Thread(r, "sse-dispatch");
                    t.setDaemon(true);
                    return t;
                },
                (runnable, exec) -> {
                    if (exec.isShutdown()) {
                        throw new RejectedExecutionException("SSE dispatch executor is shutting down");
                    }
                    if (!taskQueue.forceOffer(runnable)) {
                        throw new RejectedExecutionException("SSE dispatch task queue capacity (" + executorQueueCapacity + ") exceeded");
                    }
                }
        );
        taskQueue.setExecutor(this.dispatchExecutor);
        this.dispatchExecutor.allowCoreThreadTimeOut(true);

        this.deliveryWatchdog = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "sse-delivery-watchdog");
            t.setDaemon(true);
            return t;
        });
    }

    public BuildEventStreamService(BuildRepository buildRepository,
                                  int maxSubscribersPerBuild,
                                  int ringBufferSize,
                                  long sseTimeoutMs) {
        this(buildRepository, maxSubscribersPerBuild, 50, 200, ringBufferSize, sseTimeoutMs, 50, 8, 32, 500, 3000L, 600000L, 500);
    }

    public BuildEventStreamService(BuildRepository buildRepository,
                                  int maxSubscribersPerBuild,
                                  int ringBufferSize,
                                  long sseTimeoutMs,
                                  int subscriberQueueCapacity) {
        this(buildRepository, maxSubscribersPerBuild, 50, 200, ringBufferSize, sseTimeoutMs, subscriberQueueCapacity, 8, 32, 500, 3000L, 600000L, 500);
    }

    public BuildEventStreamService(BuildRepository buildRepository,
                                  int maxSubscribersPerBuild,
                                  int maxSubscribersPerTenant,
                                  int maxGlobalSubscribers,
                                  int ringBufferSize,
                                  long sseTimeoutMs,
                                  int subscriberQueueCapacity,
                                  int executorCoreThreads,
                                  int executorMaxThreads,
                                  int executorQueueCapacity,
                                  long bufferRetentionMs,
                                  int maxRetainedTerminalBuffers) {
        this(buildRepository, maxSubscribersPerBuild, maxSubscribersPerTenant, maxGlobalSubscribers, ringBufferSize, sseTimeoutMs,
                subscriberQueueCapacity, executorCoreThreads, executorMaxThreads, executorQueueCapacity, 3000L, bufferRetentionMs, maxRetainedTerminalBuffers);
    }

    private static void validateConfiguration(
            int maxSubscribersPerBuild, int maxSubscribersPerTenant, int maxGlobalSubscribers,
            int ringBufferSize, long sseTimeoutMs, int subscriberQueueCapacity,
            int executorCoreThreads, int executorMaxThreads, int executorQueueCapacity,
            long deliveryTimeoutMs, long bufferRetentionMs, int maxRetainedTerminalBuffers) {

        if (maxSubscribersPerBuild <= 0) {
            throw new IllegalArgumentException("app.build.sse.max-subscribers-per-build must be positive: " + maxSubscribersPerBuild);
        }
        if (maxSubscribersPerTenant <= 0) {
            throw new IllegalArgumentException("app.build.sse.max-subscribers-per-tenant must be positive: " + maxSubscribersPerTenant);
        }
        if (maxGlobalSubscribers <= 0) {
            throw new IllegalArgumentException("app.build.sse.max-global-subscribers must be positive: " + maxGlobalSubscribers);
        }
        if (ringBufferSize <= 0) {
            throw new IllegalArgumentException("app.build.sse.ring-buffer-size must be positive: " + ringBufferSize);
        }
        if (sseTimeoutMs <= 0) {
            throw new IllegalArgumentException("app.build.sse.timeout-ms must be positive: " + sseTimeoutMs);
        }
        if (subscriberQueueCapacity <= 0) {
            throw new IllegalArgumentException("app.build.sse.subscriber-queue-capacity must be positive: " + subscriberQueueCapacity);
        }
        if (executorCoreThreads <= 0) {
            throw new IllegalArgumentException("app.build.sse.executor-core-threads must be positive: " + executorCoreThreads);
        }
        if (executorMaxThreads < executorCoreThreads) {
            throw new IllegalArgumentException("app.build.sse.executor-max-threads (" + executorMaxThreads +
                    ") cannot be less than executor-core-threads (" + executorCoreThreads + ")");
        }
        if (executorQueueCapacity <= 0) {
            throw new IllegalArgumentException("app.build.sse.executor-queue-capacity must be positive: " + executorQueueCapacity);
        }
        if (deliveryTimeoutMs <= 0) {
            throw new IllegalArgumentException("app.build.sse.delivery-timeout-ms must be positive: " + deliveryTimeoutMs);
        }
        if (bufferRetentionMs <= 0) {
            throw new IllegalArgumentException("app.build.sse.buffer-retention-ms must be positive: " + bufferRetentionMs);
        }
        if (maxRetainedTerminalBuffers <= 0) {
            throw new IllegalArgumentException("app.build.sse.max-retained-terminal-buffers must be positive: " + maxRetainedTerminalBuffers);
        }
    }

    private ReentrantLock getBuildLock(Long buildId) {
        if (buildId == null) {
            return buildStripes[0];
        }
        int hash = buildId.hashCode();
        hash ^= (hash >>> 16);
        int index = Math.abs(hash % STRIPE_COUNT);
        return buildStripes[index];
    }

    /**
     * Listens for internal build domain events and publishes them AFTER transaction commit.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    public void onTransactionalBuildEvent(InternalBuildDomainEvent event) {
        if (event == null) return;
        publishEvent(event.getTrustedUserId(), event.getBuildId(), event.getEventType(), event.getData());
    }

    /**
     * Subscribes an authenticated tenant to real-time events for a build.
     * Enforces atomic admission across global, tenant, and per-build limits.
     */
    public SseEmitter subscribe(Long trustedUserId, Long buildId, String lastEventId) {
        return subscribe(trustedUserId, buildId, lastEventId, null);
    }

    /**
     * Subscribes an authenticated tenant to real-time events for a build with an optional custom emitter.
     */
    public SseEmitter subscribe(Long trustedUserId, Long buildId, String lastEventId, SseEmitter customEmitter) {
        if (trustedUserId == null || trustedUserId <= 0) {
            throw new IllegalArgumentException("Invalid trustedUserId: " + trustedUserId);
        }
        if (buildId == null || buildId <= 0) {
            throw new IllegalArgumentException("Invalid buildId: " + buildId);
        }

        // 1. Verify build exists and belongs to the authenticated tenant
        Build build = buildRepository.findByIdAndUserId(buildId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Build not found or access denied for build ID: " + buildId));

        // 2. Reserve Global capacity
        if (globalSubscriberCount.incrementAndGet() > maxGlobalSubscribers) {
            globalSubscriberCount.decrementAndGet();
            log.warn("Subscription rejected: global limit reached ({})", maxGlobalSubscribers);
            throw new ResourceConflictException("Global SSE subscriber limit reached (" + maxGlobalSubscribers + ")");
        }

        // 3. Reserve Tenant capacity atomically
        AtomicInteger tenantCounter = tenantSubscriberCounts.compute(trustedUserId, (k, v) -> {
            if (v == null) {
                return new AtomicInteger(1);
            }
            v.incrementAndGet();
            return v;
        });
        if (tenantCounter.get() > maxSubscribersPerTenant) {
            tenantSubscriberCounts.compute(trustedUserId, (k, v) -> {
                if (v == null || v.decrementAndGet() <= 0) return null;
                return v;
            });
            globalSubscriberCount.decrementAndGet();
            log.warn("Subscription rejected for user ID {}: tenant limit reached ({})", trustedUserId, maxSubscribersPerTenant);
            throw new ResourceConflictException("Tenant SSE subscriber limit reached (" + maxSubscribersPerTenant + ")");
        }

        // 4. Reserve Per-Build capacity and register subscriber atomically under striped build lock
        ReentrantLock lock = getBuildLock(buildId);
        SseSubscription subscription;
        SseEmitter emitter = customEmitter != null ? customEmitter : new SseEmitter(sseTimeoutMs);

        lock.lock();
        try {
            List<SseSubscription> subscribers = buildSubscribers.computeIfAbsent(buildId, k -> new CopyOnWriteArrayList<>());

            if (subscribers.size() >= maxSubscribersPerBuild) {
                tenantSubscriberCounts.compute(trustedUserId, (k, v) -> {
                    if (v == null || v.decrementAndGet() <= 0) return null;
                    return v;
                });
                globalSubscriberCount.decrementAndGet();
                log.warn("Subscription rejected for build ID {}: max subscribers reached ({})", buildId, maxSubscribersPerBuild);
                throw new ResourceConflictException("Maximum concurrent subscribers reached for build ID: " + buildId);
            }

            subscription = new SseSubscription(trustedUserId, buildId, emitter, subscriberQueueCapacity);

            emitter.onCompletion(() -> removeSubscription(buildId, subscription, "completed"));
            emitter.onTimeout(() -> removeSubscription(buildId, subscription, "timeout"));
            emitter.onError(throwable -> removeSubscription(buildId, subscription, "error: " + SecureLogSanitizer.sanitize(throwable.getMessage())));

            // Enqueue initial status event (seq 0)
            Map<String, Object> connData = new HashMap<>();
            connData.put("buildId", buildId);
            connData.put("status", build.getStatus().name());
            connData.put("connectedAt", Instant.now().toString());

            BuildEvent initialEvent = BuildEvent.builder()
                    .sequenceNumber(0)
                    .buildId(buildId)
                    .eventType(BuildEventType.BUILD_STATUS_CHANGED)
                    .timestamp(Instant.now())
                    .data(connData)
                    .build();

            subscription.enqueue(initialEvent);

            // Replay missed events BEFORE adding to subscribers list to eliminate ordering race
            replayMissedEventsUnderLock(subscription, lastEventId);

            // Register in active subscriber broadcast list
            subscribers.add(subscription);
        } finally {
            lock.unlock();
        }

        // Trigger asynchronous bounded dispatch
        triggerDispatch(subscription);

        return emitter;
    }

    /**
     * Explicitly disconnects a subscriber given its SseEmitter instance.
     */
    public void disconnectSubscriber(Long buildId, SseEmitter emitter) {
        if (buildId == null || emitter == null) return;
        List<SseSubscription> subs = buildSubscribers.get(buildId);
        if (subs != null) {
            for (SseSubscription sub : subs) {
                if (sub.emitter == emitter) {
                    removeSubscription(buildId, sub, "explicit-disconnect");
                    break;
                }
            }
        }
    }

    /**
     * Publishes a build status change event.
     */
    public void publishBuildStatusChanged(Long trustedUserId, Long buildId, BuildStatus status, String diagnostic) {
        Map<String, Object> data = new HashMap<>();
        data.put("buildId", buildId);
        data.put("status", status.name());
        if (diagnostic != null && !diagnostic.isBlank()) {
            data.put("diagnostic", SecureLogSanitizer.sanitize(diagnostic));
        }
        publishEvent(trustedUserId, buildId, BuildEventType.BUILD_STATUS_CHANGED, data);
    }

    /**
     * Publishes a stage transition event.
     */
    public void publishStageEvent(Long trustedUserId, Long buildId, BuildStage stage, BuildEventType eventType) {
        Map<String, Object> data = new HashMap<>();
        data.put("buildId", buildId);
        data.put("stageId", stage.getId());
        data.put("stageName", stage.getStageName());
        data.put("stageOrder", stage.getStageOrder());
        data.put("status", stage.getStatus().name());
        if (stage.getStartedAt() != null) {
            data.put("startedAt", stage.getStartedAt().toString());
        }
        if (stage.getCompletedAt() != null) {
            data.put("completedAt", stage.getCompletedAt().toString());
        }
        if (stage.getDurationSeconds() != null) {
            data.put("durationSeconds", stage.getDurationSeconds());
        }
        if (stage.getErrorMessage() != null && !stage.getErrorMessage().isBlank()) {
            data.put("errorMessage", SecureLogSanitizer.sanitize(stage.getErrorMessage()));
        }

        publishEvent(trustedUserId, buildId, eventType, data);
    }

    /**
     * Publishes a notification that new log data has been written to storage.
     */
    public void publishLogAvailable(Long trustedUserId, Long buildId, long currentByteOffset, int lineCount) {
        Map<String, Object> data = new HashMap<>();
        data.put("buildId", buildId);
        data.put("currentByteOffset", currentByteOffset);
        data.put("lineCount", lineCount);

        publishEvent(trustedUserId, buildId, BuildEventType.LOG_CHUNK_AVAILABLE, data);
    }

    /**
     * Publishes terminal build execution outcome.
     */
    public void publishBuildOutcome(Long trustedUserId, Long buildId, BuildStatus terminalStatus, String diagnostic) {
        BuildEventType type;
        if (terminalStatus == BuildStatus.SUCCESS) {
            type = BuildEventType.BUILD_COMPLETED;
        } else if (terminalStatus == BuildStatus.FAILED || terminalStatus == BuildStatus.ABORTED) {
            type = BuildEventType.BUILD_FAILED;
        } else {
            type = BuildEventType.BUILD_UNCERTAIN;
        }

        Map<String, Object> data = new HashMap<>();
        data.put("buildId", buildId);
        data.put("finalStatus", terminalStatus.name());
        if (diagnostic != null && !diagnostic.isBlank()) {
            data.put("diagnostic", SecureLogSanitizer.sanitize(diagnostic));
        }

        publishEvent(trustedUserId, buildId, type, data);
    }

    /**
     * Publishes admission blocked event.
     */
    public void publishAdmissionBlocked(Long trustedUserId, Long buildId, String lockReason) {
        Map<String, Object> data = new HashMap<>();
        data.put("buildId", buildId);
        data.put("reason", SecureLogSanitizer.sanitize(lockReason != null ? lockReason : "Platform admission locked"));

        publishEvent(trustedUserId, buildId, BuildEventType.ADMISSION_BLOCKED, data);
    }

    /**
     * Core event publication logic with striped per-build locking.
     */
    public BuildEvent publishEvent(Long trustedUserId, Long buildId, BuildEventType type, Map<String, Object> data) {
        if (buildId == null || buildId <= 0) {
            return null;
        }

        ReentrantLock lock = getBuildLock(buildId);
        BuildEvent event;
        List<SseSubscription> subscribersToDispatch = new ArrayList<>();
        List<SseSubscription> slowOrDeadSubscriptions = new ArrayList<>();

        lock.lock();
        try {
            AtomicLong seqGen = sequenceGenerators.computeIfAbsent(buildId, k -> new AtomicLong(0));
            long seq = seqGen.incrementAndGet();

            Map<String, Object> sanitizedData = new HashMap<>();
            if (data != null) {
                for (Map.Entry<String, Object> entry : data.entrySet()) {
                    if (entry.getValue() instanceof String strVal) {
                        sanitizedData.put(entry.getKey(), SecureLogSanitizer.sanitize(strVal));
                    } else {
                        sanitizedData.put(entry.getKey(), entry.getValue());
                    }
                }
            }

            event = BuildEvent.builder()
                    .sequenceNumber(seq)
                    .buildId(buildId)
                    .eventType(type)
                    .timestamp(Instant.now())
                    .data(Collections.unmodifiableMap(sanitizedData))
                    .build();

            // Append to in-memory replay ring buffer
            List<BuildEvent> buffer = eventBuffers.computeIfAbsent(buildId, k -> new ArrayList<>());
            buffer.add(event);
            if (buffer.size() > ringBufferSize) {
                buffer.remove(0);
            }

            // Deliver to active subscribers via isolated non-blocking queues
            List<SseSubscription> subscribers = buildSubscribers.get(buildId);
            if (subscribers != null && !subscribers.isEmpty()) {
                for (SseSubscription sub : subscribers) {
                    if (trustedUserId != null && !trustedUserId.equals(sub.userId)) {
                        continue;
                    }
                    boolean enqueued = sub.enqueue(event);
                    if (enqueued) {
                        subscribersToDispatch.add(sub);
                    } else {
                        log.warn("Disconnecting slow SSE subscriber for build ID {}: queue capacity {} exceeded",
                                buildId, subscriberQueueCapacity);
                        slowOrDeadSubscriptions.add(sub);
                    }
                }
            }

            // Track terminal builds for memory eviction
            if (isTerminalOutcome(type, sanitizedData)) {
                terminalBuildTimes.putIfAbsent(buildId, Instant.now());
            }
        } finally {
            lock.unlock();
        }

        // Disconnect slow subscribers outside lock
        for (SseSubscription dead : slowOrDeadSubscriptions) {
            removeSubscription(buildId, dead, "queue-overflow-slow-subscriber");
        }

        // Trigger asynchronous bounded dispatch outside lock
        for (SseSubscription sub : subscribersToDispatch) {
            triggerDispatch(sub);
        }

        return event;
    }

    private boolean isTerminalOutcome(BuildEventType type, Map<String, Object> data) {
        if (type == BuildEventType.BUILD_COMPLETED || type == BuildEventType.BUILD_FAILED || type == BuildEventType.BUILD_UNCERTAIN) {
            return true;
        }
        if (type == BuildEventType.BUILD_STATUS_CHANGED && data != null) {
            Object status = data.get("status");
            if (status != null) {
                String s = status.toString();
                return "SUCCESS".equals(s) || "FAILED".equals(s) || "ABORTED".equals(s) || "UNCERTAIN".equals(s);
            }
        }
        return false;
    }

    /**
     * Replays missed events from buffer if client reconnected with Last-Event-ID.
     * Must be called under buildLock.
     */
    private void replayMissedEventsUnderLock(SseSubscription subscription, String lastEventId) {
        if (lastEventId == null || lastEventId.isBlank()) {
            return;
        }

        long lastSeq = parseAndValidateLastEventSequence(subscription.buildId, lastEventId);
        if (lastSeq < 0) {
            log.debug("Ignoring invalid or mismatched Last-Event-ID [{}] for build ID {}", lastEventId, subscription.buildId);
            return;
        }

        List<BuildEvent> buffer = eventBuffers.get(subscription.buildId);
        if (buffer == null || buffer.isEmpty()) {
            return;
        }

        for (BuildEvent event : buffer) {
            if (event.getSequenceNumber() > lastSeq) {
                boolean enqueued = subscription.enqueue(event);
                if (!enqueued) {
                    log.warn("Subscription replay overflowed queue for build ID {}", subscription.buildId);
                    break;
                }
            }
        }
    }

    /**
     * Validates that Last-Event-ID matches "<buildId>:<seq>" and that seq >= 0.
     */
    public long parseAndValidateLastEventSequence(Long expectedBuildId, String lastEventId) {
        if (lastEventId == null || lastEventId.isBlank() || expectedBuildId == null) {
            return -1;
        }

        try {
            int colonIdx = lastEventId.indexOf(':');
            if (colonIdx > 0 && colonIdx < lastEventId.length() - 1) {
                Long eventBuildId = Long.parseLong(lastEventId.substring(0, colonIdx).trim());
                if (!expectedBuildId.equals(eventBuildId)) {
                    return -1;
                }
                long seq = Long.parseLong(lastEventId.substring(colonIdx + 1).trim());
                return seq >= 0 ? seq : -1;
            }
            long seq = Long.parseLong(lastEventId.trim());
            return seq >= 0 ? seq : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /**
     * Triggers asynchronous processing of a subscriber's queue using the bounded shared executor.
     */
    private void triggerDispatch(SseSubscription subscription) {
        if (!subscription.isActive.get() || subscription.isClosed.get()) {
            return;
        }

        if (subscription.isDispatching.compareAndSet(false, true)) {
            try {
                dispatchExecutor.submit(() -> drainSubscriberQueue(subscription));
            } catch (RejectedExecutionException ree) {
                subscription.isDispatching.set(false);
                log.warn("SSE dispatch executor saturated; disconnecting subscriber for build ID {}", subscription.buildId);
                removeSubscription(subscription.buildId, subscription, "executor-saturated");
            }
        }
    }

    /**
     * Drains a slice of events from the subscriber's bounded queue to the HTTP pipe.
     * Enforces slice fairness and delivery timeout watchdog protection against stalled writes.
     */
    private void drainSubscriberQueue(SseSubscription subscription) {
        subscription.activeDispatchThread.set(Thread.currentThread());
        subscription.diagnostics.workerThreadName = Thread.currentThread().getName();
        subscription.diagnostics.workerThreadId = Thread.currentThread().threadId();
        int eventsProcessed = 0;
        final int maxEventsPerSlice = 5;

        try {
            while (subscription.isActive.get() && !subscription.isClosed.get() && eventsProcessed < maxEventsPerSlice) {
                BuildEvent event = subscription.queue.poll();
                if (event == null) {
                    break;
                }
                eventsProcessed++;

                // Schedule watchdog timeout for network delivery
                subscription.diagnostics.watchdogScheduledNanos = System.nanoTime();
                ScheduledFuture<?> timeoutTask = deliveryWatchdog.schedule(
                        () -> handleDeliveryTimeout(subscription),
                        deliveryTimeoutMs,
                        TimeUnit.MILLISECONDS
                );
                subscription.inFlightTimeoutTask.set(timeoutTask);

                try {
                    subscription.diagnostics.writeStartNanos = System.nanoTime();
                    subscription.emitter.send(SseEmitter.event()
                            .id(event.getEventId())
                            .name(event.getEventType().name())
                            .data(event));
                } catch (Exception writeEx) {
                    subscription.diagnostics.socketWriteTerminationNanos = System.nanoTime();
                    subscription.diagnostics.writeException = writeEx;
                    throw writeEx;
                } finally {
                    ScheduledFuture<?> task = subscription.inFlightTimeoutTask.getAndSet(null);
                    if (task != null) {
                        task.cancel(false);
                    }
                }
            }
        } catch (Exception e) {
            removeSubscription(subscription.buildId, subscription, "dispatch-failure: " + SecureLogSanitizer.sanitize(e.getMessage()));
        } finally {
            subscription.diagnostics.workerExitNanos = System.nanoTime();
            // Clear interrupted status so thread returns cleanly to the pool
            Thread.interrupted();
            subscription.activeDispatchThread.set(null);
            subscription.isDispatching.set(false);
            // If more events arrived and subscriber is still active, schedule next slice
            if (subscription.isActive.get() && !subscription.isClosed.get() && !subscription.queue.isEmpty()) {
                triggerDispatch(subscription);
            }
        }
    }

    /**
     * Watchdog callback when an individual network send exceeds deliveryTimeoutMs.
     */
    private void handleDeliveryTimeout(SseSubscription subscription) {
        if (subscription.isClosed.get() || !subscription.isActive.get()) {
            return;
        }
        subscription.diagnostics.watchdogExecutionNanos = System.nanoTime();
        log.warn("SSE delivery timed out (exceeded {} ms) for build ID {} and user ID {}; disconnecting slow subscriber",
                deliveryTimeoutMs, subscription.buildId, subscription.userId);

        // 1. Interrupt worker FIRST so watchdog never blocks on ResponseBodyEmitter synchronized monitor lock
        Thread worker = subscription.activeDispatchThread.get();
        if (worker != null) {
            subscription.diagnostics.threadInterruptionNanos = System.nanoTime();
            worker.interrupt();
        }

        // 2. Evict subscription and decrement subscriber counters immediately
        removeSubscription(subscription.buildId, subscription, "delivery-timeout");

        // 3. Asynchronously complete emitter with error once worker releases the lock
        dispatchExecutor.execute(() -> {
            try {
                subscription.diagnostics.emitterCompletionNanos = System.nanoTime();
                subscription.emitter.completeWithError(new TimeoutException("SSE network delivery timed out after " + deliveryTimeoutMs + " ms"));
            } catch (Exception ignored) {
            }
        });
    }

    /**
     * Sends periodic heartbeat events to all connected clients.
     */
    @Scheduled(fixedRateString = "${app.build.sse.heartbeat-rate-ms:15000}")
    public void sendHeartbeats() {
        if (buildSubscribers.isEmpty()) {
            return;
        }

        Instant now = Instant.now();
        buildSubscribers.forEach((buildId, subs) -> {
            List<SseSubscription> dead = new ArrayList<>();
            for (SseSubscription sub : subs) {
                try {
                    Map<String, Object> hbData = Map.of(
                            "buildId", buildId,
                            "timestamp", now.toString()
                    );
                    sub.emitter.send(SseEmitter.event()
                            .name("HEARTBEAT")
                            .comment("ping")
                            .data(hbData));
                } catch (Exception e) {
                    dead.add(sub);
                }
            }
            dead.forEach(d -> removeSubscription(buildId, d, "heartbeat-failed"));
        });
    }

    /**
     * Cleans up subscription with guaranteed exactly-once counter decrements and atomic map cleanup.
     */
    private void removeSubscription(Long buildId, SseSubscription subscription, String reason) {
        if (!subscription.isClosed.compareAndSet(false, true)) {
            return; // Already cleaned up
        }
        subscription.isActive.set(false);
        subscription.diagnostics.subscriberCleanupNanos = System.nanoTime();
        subscription.diagnostics.evictionReason = reason;
        subscription.diagnostics.queueSizeAtEviction = subscription.queue.size();
        lastDiagnostics.put(buildId, subscription.diagnostics);

        // Cancel any in-flight delivery timeout watchdog
        ScheduledFuture<?> timeoutTask = subscription.inFlightTimeoutTask.getAndSet(null);
        if (timeoutTask != null) {
            timeoutTask.cancel(false);
        }

        ReentrantLock lock = getBuildLock(buildId);
        lock.lock();
        try {
            List<SseSubscription> list = buildSubscribers.get(buildId);
            if (list != null) {
                list.remove(subscription);
                if (list.isEmpty()) {
                    buildSubscribers.remove(buildId);
                }
            }
        } finally {
            lock.unlock();
        }

        // Atomically decrement tenant counter and remove entry if count drops to <= 0
        tenantSubscriberCounts.compute(subscription.userId, (k, current) -> {
            if (current == null || current.decrementAndGet() <= 0) {
                return null;
            }
            return current;
        });

        // Decrement global counter
        globalSubscriberCount.decrementAndGet();

        try {
            if (!"delivery-timeout".equals(reason)) {
                subscription.emitter.complete();
            }
        } catch (Exception ignored) {
        }
        log.debug("Removed SSE subscription for build ID {}: reason={}", buildId, reason);
    }

    /**
     * Prunes terminal build ring buffers and sequence generators after grace period.
     */
    @Scheduled(fixedRateString = "${app.build.sse.cleanup-interval-ms:60000}")
    public void pruneTerminalBuildBuffers() {
        if (terminalBuildTimes.isEmpty()) {
            return;
        }

        Instant now = Instant.now();
        List<Long> buildsToEvict = new ArrayList<>();

        for (Map.Entry<Long, Instant> entry : terminalBuildTimes.entrySet()) {
            Long bId = entry.getKey();
            Instant termAt = entry.getValue();
            if (Duration.between(termAt, now).toMillis() >= bufferRetentionMs) {
                if (getSubscriberCount(bId) == 0) {
                    buildsToEvict.add(bId);
                }
            }
        }

        // Bounded capacity check: evict oldest terminal builds if buffer cache exceeds limit
        if (terminalBuildTimes.size() > maxRetainedTerminalBuffers) {
            terminalBuildTimes.entrySet().stream()
                    .sorted(Map.Entry.comparingByValue())
                    .map(Map.Entry::getKey)
                    .filter(id -> getSubscriberCount(id) == 0 && !buildsToEvict.contains(id))
                    .limit(terminalBuildTimes.size() - maxRetainedTerminalBuffers)
                    .forEach(buildsToEvict::add);
        }

        for (Long bId : buildsToEvict) {
            evictBuildBuffersIfNoSubscribers(bId);
        }
    }

    /**
     * Evicts in-memory buffer, sequence generator, and terminal metadata for a terminal build if no active subscribers exist.
     */
    public void evictBuildBuffersIfNoSubscribers(Long buildId) {
        ReentrantLock lock = getBuildLock(buildId);
        lock.lock();
        try {
            if (getSubscriberCount(buildId) == 0) {
                eventBuffers.remove(buildId);
                sequenceGenerators.remove(buildId);
                terminalBuildTimes.remove(buildId);
                log.debug("Evicted ring buffer and sequence generator for terminal build ID {}", buildId);
            }
        } finally {
            lock.unlock();
        }
    }

    public int getSubscriberCount(Long buildId) {
        List<SseSubscription> list = buildSubscribers.get(buildId);
        return list != null ? list.size() : 0;
    }

    /**
     * Inspects the active dispatch worker thread for a build, if one is currently processing a write slice.
     * Package-private for testing and diagnostic inspection.
     */
    public Thread getActiveDispatchThread(Long buildId) {
        List<SseSubscription> list = buildSubscribers.get(buildId);
        if (list != null && !list.isEmpty()) {
            return list.get(0).activeDispatchThread.get();
        }
        return null;
    }

    public int getGlobalSubscriberCount() {
        return globalSubscriberCount.get();
    }

    public int getTenantSubscriberCount(Long userId) {
        AtomicInteger count = tenantSubscriberCounts.get(userId);
        return count != null ? count.get() : 0;
    }

    public int getTenantMapSize() {
        return tenantSubscriberCounts.size();
    }

    public int getTerminalBuildTimesSize() {
        return terminalBuildTimes.size();
    }

    public boolean hasBufferForBuild(Long buildId) {
        return eventBuffers.containsKey(buildId);
    }

    public boolean isBuildMarkedTerminal(Long buildId) {
        return terminalBuildTimes.containsKey(buildId);
    }

    public int getDispatchExecutorQueueSize() {
        return dispatchExecutor.getQueue().size();
    }

    public long getDeliveryTimeoutMs() {
        return deliveryTimeoutMs;
    }

    public ThreadPoolExecutor getDispatchExecutor() {
        return dispatchExecutor;
    }

    public ScheduledExecutorService getDeliveryWatchdog() {
        return deliveryWatchdog;
    }

    public DeliveryDiagnostics getLatestDiagnostics(Long buildId) {
        if (buildId == null) return null;
        List<SseSubscription> subs = buildSubscribers.get(buildId);
        if (subs != null && !subs.isEmpty()) {
            return subs.get(0).diagnostics;
        }
        return lastDiagnostics.get(buildId);
    }

    @PreDestroy
    public void shutdown() {
        buildSubscribers.values().forEach(subs -> subs.forEach(sub -> {
            removeSubscription(sub.buildId, sub, "application-shutdown");
        }));
        buildSubscribers.clear();
        eventBuffers.clear();
        sequenceGenerators.clear();
        terminalBuildTimes.clear();
        lastDiagnostics.clear();
        globalSubscriberCount.set(0);
        tenantSubscriberCounts.clear();

        deliveryWatchdog.shutdownNow();
        dispatchExecutor.shutdown();
        try {
            if (!dispatchExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                dispatchExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            dispatchExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    public static class DeliveryDiagnostics {
        public volatile long watchdogScheduledNanos = 0;
        public volatile long writeStartNanos = 0;
        public volatile long watchdogExecutionNanos = 0;
        public volatile long emitterCompletionNanos = 0;
        public volatile long threadInterruptionNanos = 0;
        public volatile long socketWriteTerminationNanos = 0;
        public volatile long workerExitNanos = 0;
        public volatile long subscriberCleanupNanos = 0;
        public volatile String evictionReason = null;
        public volatile Throwable writeException = null;
        public volatile String workerThreadName = null;
        public volatile long workerThreadId = 0;
        public volatile int queueCapacity = 0;
        public volatile int queueSizeAtEviction = 0;
        public final AtomicInteger totalEnqueued = new AtomicInteger(0);
        public volatile StackTraceElement[] blockedStackTrace = null;
    }

    static class SseSubscription {
        final Long userId;
        final Long buildId;
        final SseEmitter emitter;
        final BlockingQueue<BuildEvent> queue;
        final AtomicBoolean isActive = new AtomicBoolean(true);
        final AtomicBoolean isClosed = new AtomicBoolean(false);
        final AtomicBoolean isDispatching = new AtomicBoolean(false);
        final AtomicReference<ScheduledFuture<?>> inFlightTimeoutTask = new AtomicReference<>(null);
        final AtomicReference<Thread> activeDispatchThread = new AtomicReference<>(null);
        final DeliveryDiagnostics diagnostics = new DeliveryDiagnostics();

        SseSubscription(Long userId, Long buildId, SseEmitter emitter, int capacity) {
            this.userId = userId;
            this.buildId = buildId;
            this.emitter = emitter;
            this.queue = new LinkedBlockingQueue<>(capacity);
            this.diagnostics.queueCapacity = capacity;
        }

        boolean enqueue(BuildEvent event) {
            boolean enqueued = queue.offer(event);
            if (enqueued) {
                diagnostics.totalEnqueued.incrementAndGet();
            }
            return enqueued;
        }
    }

    private static class DispatchTaskQueue extends LinkedBlockingQueue<Runnable> {
        private ThreadPoolExecutor executor;

        public DispatchTaskQueue(int capacity) {
            super(capacity);
        }

        public void setExecutor(ThreadPoolExecutor executor) {
            this.executor = executor;
        }

        @Override
        public boolean offer(Runnable o) {
            if (executor == null || executor.isShutdown()) {
                return super.offer(o);
            }
            int currentPoolSize = executor.getPoolSize();
            int maxPoolSize = executor.getMaximumPoolSize();
            // Force worker thread creation up to maximumPoolSize before queuing tasks
            if (currentPoolSize < maxPoolSize) {
                return false;
            }
            return super.offer(o);
        }

        boolean forceOffer(Runnable o) {
            if (executor != null && executor.isShutdown()) {
                return false;
            }
            return super.offer(o);
        }
    }
}
