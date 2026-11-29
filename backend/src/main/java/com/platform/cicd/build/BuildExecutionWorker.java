package com.platform.cicd.build;

import com.platform.cicd.build.log.BuildLogChunk;
import com.platform.cicd.build.log.BuildLogCollector;
import com.platform.cicd.build.orchestration.BuildEngineType;
import com.platform.cicd.build.orchestration.BuildExecutionResult;
import com.platform.cicd.build.orchestration.BuildOrchestrationEngine;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.deployment.BuildDockerImageExtractor;
import com.platform.cicd.docker.resource.BuildAdmissionGate;
import com.platform.cicd.docker.resource.BuildConcurrencyLimiter;
import com.platform.cicd.jenkins.JenkinsApiClient;
import com.platform.cicd.jenkins.JenkinsBuildDetails;
import com.platform.cicd.jenkins.JenkinsRecoveryService;
import com.platform.cicd.jenkins.JenkinsService;
import com.platform.cicd.jenkins.JenkinsTimeoutException;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.domain.PageRequest;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Asynchronous build execution orchestrator and worker.
 *
 * <p>Responsibilities:
 * <ul>
 *   <li>Runs periodic execution cycles independently of HTTP requests.</li>
 *   <li>Integrates stale-trigger recovery prior to processing new builds (never re-triggering).</li>
 *   <li>Discovers PENDING platform builds in FIFO order.</li>
 *   <li>Delegates build execution to {@link BuildOrchestrationEngine} rather than directly triggering Jenkins.</li>
 *   <li>Constrains concurrent triggers using a strictly bounded thread pool executor and concurrency limiter.</li>
 *   <li>Tracks queued and in-progress builds to terminal statuses via {@link BuildOrchestrationEngine#completeBuildExecution}.</li>
 *   <li>Supports graceful shutdown preserving in-flight TRIGGERING states for restart recovery.</li>
 * </ul>
 */
@Component
@Slf4j
public class BuildExecutionWorker {

    private final BuildWorkerProperties properties;
    private final BuildRepository buildRepository;
    private final BuildService buildService;
    private final JenkinsService jenkinsService;
    private final JenkinsRecoveryService recoveryService;
    private final JenkinsApiClient jenkinsApiClient;
    private final BuildOrchestrationEngine orchestrationEngine;
    private final BuildConcurrencyLimiter concurrencyLimiter;

    @Autowired(required = false)
    private BuildAdmissionGate admissionGate;

    @Autowired(required = false)
    private com.platform.cicd.jenkins.JenkinsLogIngestionService logIngestionService;

    private final AtomicBoolean shuttingDown = new AtomicBoolean(false);
    private final AtomicBoolean dispatchInProgress = new AtomicBoolean(false);
    private final AtomicBoolean trackingInProgress = new AtomicBoolean(false);
    private ThreadPoolExecutor executor;

    @Autowired
    public BuildExecutionWorker(BuildWorkerProperties properties,
                                BuildRepository buildRepository,
                                BuildService buildService,
                                JenkinsService jenkinsService,
                                JenkinsRecoveryService recoveryService,
                                JenkinsApiClient jenkinsApiClient,
                                BuildOrchestrationEngine orchestrationEngine,
                                @Autowired(required = false) BuildConcurrencyLimiter concurrencyLimiter) {
        this.properties = properties;
        this.buildRepository = buildRepository;
        this.buildService = buildService;
        this.jenkinsService = jenkinsService;
        this.recoveryService = recoveryService;
        this.jenkinsApiClient = jenkinsApiClient;
        this.orchestrationEngine = Objects.requireNonNull(orchestrationEngine, "BuildOrchestrationEngine must not be null");
        this.concurrencyLimiter = concurrencyLimiter;
    }

    public BuildExecutionWorker(BuildWorkerProperties properties,
                                BuildRepository buildRepository,
                                BuildService buildService,
                                JenkinsService jenkinsService,
                                JenkinsRecoveryService recoveryService,
                                JenkinsApiClient jenkinsApiClient,
                                BuildOrchestrationEngine orchestrationEngine) {
        this(properties, buildRepository, buildService, jenkinsService, recoveryService, jenkinsApiClient, orchestrationEngine, null);
    }

    public void setAdmissionGate(BuildAdmissionGate admissionGate) {
        this.admissionGate = admissionGate;
    }

    public void setLogIngestionService(com.platform.cicd.jenkins.JenkinsLogIngestionService logIngestionService) {
        this.logIngestionService = logIngestionService;
    }

    @PostConstruct
    public void init() {
        Objects.requireNonNull(orchestrationEngine, "BuildOrchestrationEngine must not be null for worker execution");
        int threads = Math.max(1, properties.getMaxConcurrentTriggers());
        int queueCapacity = Math.max(10, properties.getMaxBuildsPerPoll() * 2);

        this.executor = new ThreadPoolExecutor(
                threads,
                threads,
                60L,
                TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity),
                new ThreadFactory() {
                    private final AtomicInteger threadCount = new AtomicInteger(1);
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "build-worker-exec-" + threadCount.getAndIncrement());
                        t.setDaemon(true);
                        return t;
                    }
                },
                new ThreadPoolExecutor.AbortPolicy()
        );
        log.info("Initialized BuildExecutionWorker with {} concurrent trigger threads and bounded queue capacity {}",
                threads, queueCapacity);
    }

    /**
     * Periodic background dispatch cycle: processes stale recovery and dispatches PENDING builds.
     */
    @Scheduled(fixedDelayString = "${app.build.worker.poll-interval-ms:5000}")
    public void runDispatchCycle() {
        if (!properties.isEnabled() || shuttingDown.get()) {
            return;
        }

        if (admissionGate != null && !admissionGate.isAdmittingBuilds()) {
            log.debug("Build admission gate is not READY ({}: {}), deferring dispatch cycle",
                    admissionGate.getState(), admissionGate.getLockReason());
            return;
        }

        if (!dispatchInProgress.compareAndSet(false, true)) {
            log.debug("Dispatch cycle already in progress, skipping");
            return;
        }

        try {
            // 1. Run stale-trigger recovery (strict invariant: recovery never triggers builds)
            runStaleRecovery();

            // 2. Discover and dispatch PENDING builds with bounded concurrency
            processPendingBuilds();
        } finally {
            dispatchInProgress.set(false);
        }
    }

    /**
     * Independent periodic tracking cycle for QUEUED and BUILDING builds.
     * Runs on its own schedule so a pending build backlog never delays tracking active builds.
     */
    @Scheduled(fixedDelayString = "${app.build.worker.tracking-interval-ms:3000}")
    public void runTrackingCycle() {
        if (!properties.isEnabled() || !properties.isTrackingEnabled() || shuttingDown.get()) {
            return;
        }

        if (!trackingInProgress.compareAndSet(false, true)) {
            log.debug("Tracking cycle already in progress, skipping");
            return;
        }

        try {
            trackActiveBuilds();
        } finally {
            trackingInProgress.set(false);
        }
    }

    /**
     * Periodic background execution orchestrator cycle that runs both dispatch and tracking.
     * Preserved for manual/test invocations.
     */
    public void runExecutionCycle() {
        runDispatchCycle();
        runTrackingCycle();
    }

    /**
     * Executes stale trigger recovery without re-triggering builds.
     */
    public void runStaleRecovery() {
        try {
            List<Build> recovered = recoveryService.recoverStaleTriggerAttempts();
            if (!recovered.isEmpty()) {
                log.info("Stale trigger recovery processed {} build(s)", recovered.size());
            }
        } catch (Exception e) {
            log.error("Error during stale-trigger recovery in worker cycle: {}", e.getMessage());
        }
    }

    /**
     * Discovers PENDING builds in FIFO order and dispatches them to the bounded thread pool.
     */
    public void processPendingBuilds() {
        if (shuttingDown.get()) {
            return;
        }

        if (concurrencyLimiter != null && !concurrencyLimiter.isSlotAvailable()) {
            log.debug("Concurrency limiter quota exhausted ({}/{} available); deferring pending build discovery",
                    concurrencyLimiter.getAvailablePermits(), concurrencyLimiter.getMaxSlots());
            return;
        }

        int maxPoll = Math.max(1, properties.getMaxBuildsPerPoll());
        List<Build> pendingBuilds = buildRepository.findPendingBuildsForExecution(
                BuildStatus.PENDING,
                PageRequest.of(0, maxPoll)
        );

        if (pendingBuilds.isEmpty()) {
            return;
        }

        log.debug("Found {} pending build(s) for execution", pendingBuilds.size());

        for (Build build : pendingBuilds) {
            if (shuttingDown.get()) {
                log.info("Worker is shutting down; halting dispatch of remaining pending builds");
                break;
            }

            if (concurrencyLimiter != null && !concurrencyLimiter.isSlotAvailable()) {
                log.debug("Concurrency limiter slots exhausted during dispatch; remaining builds will be processed in next cycle");
                break;
            }

            Long userId = build.getUser().getId();
            Long buildId = build.getId();

            try {
                executor.submit(() -> processPendingBuild(userId, buildId));
            } catch (RejectedExecutionException e) {
                log.warn("Worker trigger queue is full; build ID {} will remain PENDING until next polling cycle", buildId);
                break;
            }
        }
    }

    /**
     * Worker task executing on a bounded pool thread.
     * Enforces tenant isolation, pipeline/repo checks, atomic database claim, and orchestration dispatch.
     *
     * @param userId Platform user ID owning the build
     * @param buildId Platform build ID to trigger
     */
    public void processPendingBuild(Long userId, Long buildId) {
        if (shuttingDown.get()) {
            log.warn("Application is shutting down; skipping dispatch for build ID {}", buildId);
            return;
        }

        if (admissionGate != null && !admissionGate.isAdmittingBuilds()) {
            log.warn("Build admission gate is not READY ({}: {}), aborting trigger for build ID {}",
                    admissionGate.getState(), admissionGate.getLockReason(), buildId);
            return;
        }

        try {
            log.info("Worker delegating platform build ID {} (user ID {}) to orchestration engine", buildId, userId);
            BuildExecutionResult result = orchestrationEngine.orchestrateBuild(userId, buildId);
            log.info("Worker completed dispatch of build ID {} via orchestration engine: {}",
                    buildId, result != null ? result.getFinalStatus() : "unknown");
        } catch (ResourceConflictException e) {
            // Concurrency control: Another worker instance successfully claimed the build first, or cancelled in flight
            log.info("Build ID {} was claimed by another worker instance or cancelled: {}", buildId, e.getMessage());
        } catch (JenkinsTimeoutException e) {
            log.warn("Jenkins trigger timed out for build ID {}. Marked UNCERTAIN. Will not auto-retry.", buildId);
        } catch (Exception e) {
            log.error("Failed to process pending build ID {}: category=DISPATCH_ERROR, exception={}, details={}",
                    buildId, e.getClass().getSimpleName(), com.platform.cicd.common.SecureLogSanitizer.sanitize(e.getMessage()));
        }
    }

    /**
     * Tracks active QUEUED and BUILDING builds to update their execution state.
     */
    public void trackActiveBuilds() {
        if (shuttingDown.get()) {
            return;
        }

        int maxPoll = Math.max(1, properties.getMaxBuildsPerPoll());

        // 1. Poll QUEUED builds
        try {
            List<Build> queuedBuilds = buildRepository.findBuildsByStatus(BuildStatus.QUEUED, PageRequest.of(0, maxPoll));
            for (Build build : queuedBuilds) {
                if (shuttingDown.get()) break;
                try {
                    Build updated = jenkinsService.updateBuildFromQueue(build.getUser().getId(), build.getId());
                    if (updated != null && updated.getStatus() == BuildStatus.ABORTED) {
                        BuildExecutionResult abortResult = BuildExecutionResult.aborted(
                                build.getId(),
                                BuildEngineType.JENKINS,
                                build.getStartedAt() != null ? build.getStartedAt() : Instant.now(),
                                "Queue item was cancelled on Jenkins"
                        );
                        orchestrationEngine.completeBuildExecution(build.getUser().getId(), build.getId(), abortResult);
                    }
                } catch (Exception e) {
                    log.debug("Error updating queued build ID {}: {}", build.getId(), e.getMessage());
                }
            }
        } catch (Exception e) {
            log.error("Error querying queued builds for tracking: {}", e.getMessage());
        }

        // 2. Poll BUILDING builds for completion
        try {
            List<Build> runningBuilds = buildRepository.findBuildsByStatus(BuildStatus.BUILDING, PageRequest.of(0, maxPoll));
            for (Build build : runningBuilds) {
                if (shuttingDown.get()) break;
                if (build.getJenkinsBuildNumber() == null) continue;

                try {
                    String jobName = recoveryService.resolveJobNameForRepository(build.getUser().getId(), build.getRepository().getId());
                    JenkinsBuildDetails details = jenkinsApiClient.getBuildDetails(jobName, build.getJenkinsBuildNumber());

                    if (details != null) {
                        if (Boolean.TRUE.equals(details.getBuilding())) {
                            // Active build: progressive log poll
                            if (logIngestionService != null) {
                                try {
                                    logIngestionService.pollProgressiveLog(build.getUser().getId(), build.getId(), jobName, build.getJenkinsBuildNumber());
                                } catch (Exception logEx) {
                                    log.debug("Progressive log polling exception for build ID {}: {}", build.getId(), logEx.getMessage());
                                }
                            }
                        } else {
                            // Confirmed completed: final progressive log poll before finalization
                            if (logIngestionService != null) {
                                try {
                                    logIngestionService.pollFinalProgressiveLog(build.getUser().getId(), build.getId(), jobName, build.getJenkinsBuildNumber());
                                } catch (Exception logEx) {
                                    log.debug("Final progressive log polling exception for build ID {}: {}", build.getId(), logEx.getMessage());
                                }
                            }

                            BuildStatus targetStatus = resolveTerminalStatus(details.getResult());
                            Instant startedAt = build.getStartedAt() != null ? build.getStartedAt() : Instant.now();
                            Instant completedAt = Instant.now();
                            Duration duration = Duration.between(startedAt, completedAt);

                            BuildExecutionResult terminalResult;
                            if (targetStatus == BuildStatus.SUCCESS) {
                                String resolvedImageTag = resolveCompletedImageTag(build);
                                terminalResult = BuildExecutionResult.builder()
                                        .buildId(build.getId())
                                        .finalStatus(BuildStatus.SUCCESS)
                                        .engineType(BuildEngineType.JENKINS)
                                        .startedAt(startedAt)
                                        .completedAt(completedAt)
                                        .duration(duration)
                                        .imageTag(resolvedImageTag)
                                        .build();
                            } else if (targetStatus == BuildStatus.ABORTED) {
                                terminalResult = BuildExecutionResult.aborted(
                                        build.getId(),
                                        BuildEngineType.JENKINS,
                                        startedAt,
                                        "Build aborted on Jenkins"
                                );
                            } else {
                                terminalResult = BuildExecutionResult.failure(
                                        build.getId(),
                                        BuildEngineType.JENKINS,
                                        startedAt,
                                        completedAt,
                                        "Jenkins build completed with " + details.getResult(),
                                        null,
                                        Collections.emptyMap()
                                );
                            }
                            orchestrationEngine.completeBuildExecution(build.getUser().getId(), build.getId(), terminalResult);
                            log.info("Build ID {} completed execution through orchestration engine with status {} (Jenkins build #{})",
                                    build.getId(), targetStatus, build.getJenkinsBuildNumber());
                        }
                    }
                } catch (ResourceNotFoundException e) {
                    log.warn("Jenkins build details not found for build ID {}: {}", build.getId(), e.getMessage());
                } catch (Exception e) {
                    log.debug("Error checking running build ID {}: {}", build.getId(), e.getMessage());
                }
            }
        } catch (Exception e) {
            log.error("Error querying running builds for tracking: {}", e.getMessage());
        }
    }

    @Autowired(required = false)
    private BuildLogCollector buildLogCollector;

    private String resolveCompletedImageTag(Build build) {
        if (build.getImageTag() != null && !build.getImageTag().isBlank()) {
            return build.getImageTag().trim();
        }
        String logText = null;
        if (buildLogCollector != null && build.getUser() != null) {
            try {
                BuildLogChunk chunk = buildLogCollector.readLogs(build.getUser().getId(), build.getId(), 0, 5000);
                if (chunk != null && chunk.getLines() != null) {
                    logText = String.join("\n", chunk.getLines());
                }
            } catch (Exception ignored) {
            }
        }
        List<String> candidates = BuildDockerImageExtractor.extractCandidateImageRefs(build, logText);
        return candidates.isEmpty() ? null : candidates.get(0);
    }

    private BuildStatus resolveTerminalStatus(String result) {
        if ("SUCCESS".equalsIgnoreCase(result)) {
            return BuildStatus.SUCCESS;
        } else if ("ABORTED".equalsIgnoreCase(result)) {
            return BuildStatus.ABORTED;
        } else {
            return BuildStatus.FAILED;
        }
    }

    /**
     * Graceful application shutdown handler.
     * Prevents any silent reset or loss of builds already in TRIGGERING status.
     */
    @PreDestroy
    public void shutdown() {
        log.info("Initiating graceful shutdown of BuildExecutionWorker...");
        this.shuttingDown.set(true);

        if (executor != null) {
            executor.shutdown();
            try {
                long timeout = Math.max(1000, properties.getShutdownTimeoutMs());
                if (!executor.awaitTermination(timeout, TimeUnit.MILLISECONDS)) {
                    log.warn("Worker executor did not finish active tasks within {} ms; forcing shutdown", timeout);
                    executor.shutdownNow();
                }
            } catch (InterruptedException e) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        log.info("BuildExecutionWorker shutdown complete. In-flight TRIGGERING builds are preserved for restart recovery.");
    }

    public boolean isShuttingDown() {
        return shuttingDown.get();
    }

    public ThreadPoolExecutor getExecutor() {
        return executor;
    }
}

