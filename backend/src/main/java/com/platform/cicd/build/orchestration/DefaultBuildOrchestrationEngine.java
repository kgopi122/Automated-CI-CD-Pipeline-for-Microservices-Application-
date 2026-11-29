package com.platform.cicd.build.orchestration;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildService;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.build.log.BuildLogCollector;
import com.platform.cicd.build.log.BuildLogStreamType;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.docker.resource.BuildAdmissionGate;
import com.platform.cicd.docker.resource.BuildAdmissionRejectedException;
import com.platform.cicd.docker.resource.BuildConcurrencyLimiter;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.repository.Repository;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Concrete implementation of {@link BuildOrchestrationEngine}.
 *
 * <p>Orchestrates the build execution lifecycle under strict tenant ownership,
 * atomic database state transitions, fail-closed admission controls, ordered
 * stage coordination, structured build log capture, and concurrency slot management.
 *
 * <p>Critical Security & Reliability Invariants:
 * <ul>
 *   <li>Only accepts trusted authenticated user ID and build ID.</li>
 *   <li>Enforces tenant repository scoping (build, repository, pipeline, user).</li>
 *   <li>Evaluates {@link BuildAdmissionGate} BEFORE invoking any adapter execution.</li>
 *   <li>Enforces {@link BuildConcurrencyLimiter} execution quotas with bounded timeouts.</li>
 *   <li>Coordinates discrete stages: VALIDATION (1), WORKSPACE_PREPARATION (2), BUILD (3), FINALIZATION (4).</li>
 *   <li>Preserves mandatory FINALIZATION (Stage 4) across all terminal paths (SUCCESS, FAILED, ABORTED, UNCERTAIN, BLOCKED).</li>
 *   <li>Distinguishes required database persistence from best-effort diagnostic log persistence.</li>
 *   <li>Releases concurrency slot on confirmed terminal outcome or authoritative cancellation; retains slot indefinitely on UNCERTAIN.</li>
 *   <li>Supports asynchronous lifecycle completion via {@link #completeBuildExecution(Long, Long, BuildExecutionResult)}.</li>
 *   <li>Executes adapter outside of database transactions to prevent connection exhaustion.</li>
 * </ul>
 */
@Service
@Slf4j
public class DefaultBuildOrchestrationEngine implements BuildOrchestrationEngine {

    private final BuildRepository buildRepository;
    private final BuildService buildService;
    private final BuildAdmissionGate admissionGate;
    private final BuildConcurrencyLimiter concurrencyLimiter;
    private final BuildExecutionAdapterRegistry adapterRegistry;
    private final BuildStageExecutionCoordinator stageCoordinator;
    private final BuildLogCollector logCollector;
    private final BuildEngineType configuredEngineType;

    private static final int STRIPE_COUNT = 128;
    private final ReentrantLock[] completionStripes = new ReentrantLock[STRIPE_COUNT];

    @Autowired(required = false)
    private com.platform.cicd.jenkins.JenkinsLogIngestionService logIngestionService;

    @Autowired
    public DefaultBuildOrchestrationEngine(BuildRepository buildRepository,
                                          BuildService buildService,
                                          @Autowired(required = false) BuildAdmissionGate admissionGate,
                                          @Autowired(required = false) BuildConcurrencyLimiter concurrencyLimiter,
                                          BuildExecutionAdapterRegistry adapterRegistry,
                                          BuildStageExecutionCoordinator stageCoordinator,
                                          BuildLogCollector logCollector,
                                          @Value("${app.build.orchestration.default-engine:JENKINS}") String defaultEngineName) {
        this.buildRepository = buildRepository;
        this.buildService = buildService;
        this.admissionGate = admissionGate;
        this.concurrencyLimiter = concurrencyLimiter;
        this.adapterRegistry = adapterRegistry;
        this.stageCoordinator = stageCoordinator;
        this.logCollector = logCollector;
        this.configuredEngineType = parseConfiguredEngine(defaultEngineName);

        for (int i = 0; i < STRIPE_COUNT; i++) {
            completionStripes[i] = new ReentrantLock();
        }
    }

    public DefaultBuildOrchestrationEngine(BuildRepository buildRepository,
                                          BuildService buildService,
                                          BuildAdmissionGate admissionGate,
                                          BuildExecutionAdapterRegistry adapterRegistry,
                                          BuildStageExecutionCoordinator stageCoordinator,
                                          BuildLogCollector logCollector,
                                          String defaultEngineName) {
        this(buildRepository, buildService, admissionGate, null, adapterRegistry, stageCoordinator, logCollector, defaultEngineName);
    }

    public DefaultBuildOrchestrationEngine(BuildRepository buildRepository,
                                          BuildService buildService,
                                          BuildAdmissionGate admissionGate,
                                          BuildExecutionAdapterRegistry adapterRegistry,
                                          BuildStageExecutionCoordinator stageCoordinator,
                                          BuildLogCollector logCollector) {
        this(buildRepository, buildService, admissionGate, null, adapterRegistry, stageCoordinator, logCollector, "JENKINS");
    }

    @PostConstruct
    public void validateEngineRegistration() {
        if (adapterRegistry != null && adapterRegistry.getAdapter(this.configuredEngineType).isEmpty()) {
            throw new IllegalStateException("Configured build engine '" + this.configuredEngineType
                    + "' is not registered in the BuildExecutionAdapterRegistry");
        }
    }

    public BuildEngineType getConfiguredEngineType() {
        return configuredEngineType;
    }

    private static BuildEngineType parseConfiguredEngine(String engineName) {
        if (engineName == null || engineName.isBlank()) {
            return BuildEngineType.JENKINS;
        }
        try {
            return BuildEngineType.valueOf(engineName.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Unsupported or invalid build engine type: " + engineName, e);
        }
    }

    public void setLogIngestionService(com.platform.cicd.jenkins.JenkinsLogIngestionService logIngestionService) {
        this.logIngestionService = logIngestionService;
    }

    @Override
    public BuildExecutionResult orchestrateBuild(Long trustedUserId, Long buildId) {
        if (trustedUserId == null || trustedUserId <= 0) {
            throw new IllegalArgumentException("Invalid trustedUserId: " + trustedUserId);
        }
        if (buildId == null || buildId <= 0) {
            throw new IllegalArgumentException("Invalid buildId: " + buildId);
        }

        // 1. Verify build and tenant ownership via database lookup
        Build build = buildRepository.findByIdAndUserId(buildId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Build not found or tenant access denied for build ID: " + buildId));

        Pipeline pipeline = build.getPipeline();
        Repository repository = build.getRepository();

        if (pipeline == null || !pipeline.getUser().getId().equals(trustedUserId)) {
            throw new ResourceNotFoundException("Pipeline not found or tenant access denied for build ID: " + buildId);
        }
        if (repository == null || !repository.getUser().getId().equals(trustedUserId)) {
            throw new ResourceNotFoundException("Repository not found or tenant access denied for build ID: " + buildId);
        }

        // 2. Validate current build status
        BuildStatus currentStatus = build.getStatus();
        if (currentStatus != BuildStatus.PENDING && currentStatus != BuildStatus.TRIGGERING) {
            throw new IllegalStateException("Build " + buildId + " cannot be orchestrated from status " + currentStatus);
        }

        // 3. Initialize build stages idempotently
        stageCoordinator.initializeStages(trustedUserId, buildId, null);

        // Guard: prevent repeated execution if stages were already finalized (e.g. legacy/recovered PENDING build)
        if (stageCoordinator.isStageCompleted(trustedUserId, buildId, 4)
                || stageCoordinator.isStageCompleted(trustedUserId, buildId, 1)) {
            log.warn("Build ID {} is PENDING but stages are already completed/finalized; reconciling terminal state to prevent repeat execution", buildId);
            BuildStatus reconciledStatus = BuildStatus.FAILED;
            try {
                Build reconciled = buildService.transitionStatus(trustedUserId, buildId, reconciledStatus);
                if (reconciled != null) {
                    build = reconciled;
                }
            } catch (Exception reconcileEx) {
                log.debug("Reconciliation transition skipped for build ID {}: {}", buildId, reconcileEx.getMessage());
            }
            if (concurrencyLimiter != null) {
                concurrencyLimiter.releaseOrRecoverSlot(buildId, "Reconciled already-finalized build");
            }
            return BuildExecutionResult.failure(
                    buildId,
                    configuredEngineType,
                    build.getStartedAt() != null ? build.getStartedAt() : Instant.now(),
                    build.getCompletedAt() != null ? build.getCompletedAt() : Instant.now(),
                    build.getErrorMessage() != null ? build.getErrorMessage() : "Build already finalized",
                    null,
                    Collections.emptyMap()
            );
        }

        LogTrackingContext logContext = new LogTrackingContext();

        // Record initial orchestration event
        safelyAppendLog(trustedUserId, buildId, BuildLogStreamType.STAGE_EVENT, "ORCHESTRATOR",
                String.format("Build #%d orchestration initiated for repository '%s/%s' on branch '%s'",
                        build.getBuildNumber(), repository.getOwnerName(), repository.getRepoName(), build.getBranch()), logContext);

        // 4. Stage 1: VALIDATION
        stageCoordinator.startStage(trustedUserId, buildId, 1);
        safelyAppendLog(trustedUserId, buildId, BuildLogStreamType.STAGE_EVENT, "VALIDATION",
                "Validating build parameters, pipeline triggers, and security admission gate", logContext);

        // 5. Evaluate Platform Admission Gate
        BuildEngineType engineType = configuredEngineType;
        if (admissionGate != null) {
            try {
                admissionGate.checkAdmission("build-" + buildId);
                safelyAppendLog(trustedUserId, buildId, BuildLogStreamType.STAGE_EVENT, "VALIDATION",
                        "Security admission gate check PASSED", logContext);
            } catch (BuildAdmissionRejectedException e) {
                String rejectionMsg = e.getMessage();
                log.warn("Build orchestration rejected by admission gate for build ID {}: category=ADMISSION_REJECTED, details={}",
                        buildId, com.platform.cicd.common.SecureLogSanitizer.sanitize(rejectionMsg));
                safelyAppendLog(trustedUserId, buildId, BuildLogStreamType.STDERR, "VALIDATION",
                        "Build admission rejected: " + com.platform.cicd.common.SecureLogSanitizer.sanitize(rejectionMsg), logContext);

                stageCoordinator.completeStageFailure(trustedUserId, buildId, 1, rejectionMsg);
                stageCoordinator.skipStage(trustedUserId, buildId, 2);
                stageCoordinator.skipStage(trustedUserId, buildId, 3);

                return executeFinalization(
                        trustedUserId,
                        buildId,
                        engineType,
                        BuildStatus.FAILED,
                        Instant.now(),
                        null,
                        rejectionMsg,
                        true,
                        Map.of("rejectionReason", rejectionMsg),
                        logContext
                );
            }
        }

        // 6. Acquire Concurrency Execution Slot
        boolean permitAcquiredByThisCall = false;
        if (concurrencyLimiter != null) {
            try {
                concurrencyLimiter.acquireSlot(buildId, Duration.ofSeconds(5));
                permitAcquiredByThisCall = true;
                safelyAppendLog(trustedUserId, buildId, BuildLogStreamType.STAGE_EVENT, "VALIDATION",
                        "Build concurrency slot acquired successfully", logContext);
            } catch (IllegalStateException e) {
                if (concurrencyLimiter.isBuildTracked(buildId)) {
                    log.info("Build ID {} is already tracked in concurrency limiter; proceeding with existing slot", buildId);
                } else {
                    String quotaMsg = "Build concurrency quota exhausted: " + com.platform.cicd.common.SecureLogSanitizer.sanitize(e.getMessage());
                    log.warn("Build orchestration concurrency rejected for build ID {}: category=CONCURRENCY_EXHAUSTED, details={}",
                            buildId, quotaMsg);
                    safelyAppendLog(trustedUserId, buildId, BuildLogStreamType.STDERR, "VALIDATION", quotaMsg, logContext);

                    stageCoordinator.completeStageFailure(trustedUserId, buildId, 1, quotaMsg);
                    stageCoordinator.skipStage(trustedUserId, buildId, 2);
                    stageCoordinator.skipStage(trustedUserId, buildId, 3);

                    return executeFinalization(
                            trustedUserId,
                            buildId,
                            engineType,
                            BuildStatus.FAILED,
                            Instant.now(),
                            null,
                            quotaMsg,
                            false,
                            Map.of("rejectionReason", quotaMsg),
                            logContext
                    );
                }
            }
        }

        stageCoordinator.completeStageSuccess(trustedUserId, buildId, 1);

        // 7. Stage 2: WORKSPACE_PREPARATION
        stageCoordinator.startStage(trustedUserId, buildId, 2);
        safelyAppendLog(trustedUserId, buildId, BuildLogStreamType.STAGE_EVENT, "WORKSPACE_PREPARATION",
                String.format("Preparing workspace for commit '%s'", build.getCommitHash()), logContext);

        // Construct trusted BuildExecutionContext
        String executionToken = UUID.randomUUID().toString();
        BuildExecutionContext context = BuildExecutionContext.builder()
                .buildId(build.getId())
                .buildNumber(build.getBuildNumber())
                .tenantUserId(trustedUserId)
                .repositoryId(repository.getId())
                .repositoryName(repository.getOwnerName() + "/" + repository.getRepoName())
                .pipelineId(pipeline.getId())
                .pipelineName(pipeline.getName())
                .commitHash(build.getCommitHash())
                .commitMessage(build.getCommitMessage())
                .commitAuthor(build.getCommitAuthor())
                .branch(build.getBranch())
                .webhookDeliveryId(build.getWebhookDelivery() != null ? build.getWebhookDelivery().getId() : null)
                .executionToken(executionToken)
                .targetImageTag(build.getImageTag())
                .build();

        stageCoordinator.completeStageSuccess(trustedUserId, buildId, 2);

        // 8. Stage 3: BUILD (Adapter Execution)
        stageCoordinator.startStage(trustedUserId, buildId, 3);
        safelyAppendLog(trustedUserId, buildId, BuildLogStreamType.STAGE_EVENT, "BUILD",
                String.format("Selecting execution engine '%s'", engineType), logContext);

        BuildExecutionAdapter adapter = adapterRegistry.getAdapter(engineType).orElse(null);
        if (adapter == null) {
            String errorMsg = "Build execution engine " + engineType + " is not registered";
            log.error("Build execution engine {} is not registered for build ID {}", engineType, buildId);
            safelyAppendLog(trustedUserId, buildId, BuildLogStreamType.STDERR, "BUILD", errorMsg, logContext);
            stageCoordinator.completeStageFailure(trustedUserId, buildId, 3, errorMsg);
            return executeFinalization(
                    trustedUserId,
                    buildId,
                    engineType,
                    BuildStatus.FAILED,
                    Instant.now(),
                    null,
                    errorMsg,
                    false,
                    Collections.emptyMap(),
                    logContext
            );
        }

        if (!adapter.isAvailable()) {
            String errorMsg = "Build execution engine " + engineType + " is unavailable or unverified";
            log.error("Build execution engine {} is unavailable or unverified for build ID {}", engineType, buildId);
            safelyAppendLog(trustedUserId, buildId, BuildLogStreamType.STDERR, "BUILD", errorMsg, logContext);
            stageCoordinator.completeStageFailure(trustedUserId, buildId, 3, errorMsg);
            return executeFinalization(
                    trustedUserId,
                    buildId,
                    engineType,
                    BuildStatus.FAILED,
                    Instant.now(),
                    null,
                    errorMsg,
                    false,
                    Collections.emptyMap(),
                    logContext
            );
        }

        // Execute adapter outside of transactional boundaries
        BuildExecutionResult adapterResult;
        try {
            log.info("Dispatching build ID {} to adapter {}", buildId, adapter.getEngineType());
            safelyAppendLog(trustedUserId, buildId, BuildLogStreamType.STDOUT, "BUILD",
                    "Dispatching build execution to " + adapter.getEngineType() + " adapter", logContext);

            adapterResult = adapter.execute(context);
            if (adapterResult == null) {
                throw new IllegalStateException("Adapter returned null result for build ID: " + buildId);
            }

            // Asynchronous engine handoff: when adapter returns nonterminal QUEUED status,
            // Stage 3 remains in-flight, concurrency permit is held, and Stage 4 finalization
            // is deferred until confirmed completion.
            if (adapterResult.getFinalStatus() == BuildStatus.QUEUED) {
                log.info("Build ID {} accepted into queue by adapter {} (asynchronous execution handoff)",
                        buildId, adapter.getEngineType());
                safelyAppendLog(trustedUserId, buildId, BuildLogStreamType.STAGE_EVENT, "BUILD",
                        "Build accepted into queue by " + adapter.getEngineType() + " adapter", logContext);
                return adapterResult;
            }

            if (adapterResult.getFinalStatus() == BuildStatus.SUCCESS) {
                stageCoordinator.completeStageSuccess(trustedUserId, buildId, 3);
                safelyAppendLog(trustedUserId, buildId, BuildLogStreamType.STAGE_EVENT, "BUILD",
                        "Build stage completed successfully", logContext);
            } else if (adapterResult.getFinalStatus() == BuildStatus.ABORTED) {
                stageCoordinator.completeStageFailure(trustedUserId, buildId, 3, "Build aborted: " + adapterResult.getErrorMessage());
                safelyAppendLog(trustedUserId, buildId, BuildLogStreamType.STDERR, "BUILD",
                        "Build aborted: " + adapterResult.getErrorMessage(), logContext);
            } else {
                stageCoordinator.completeStageFailure(trustedUserId, buildId, 3, adapterResult.getErrorMessage());
                safelyAppendLog(trustedUserId, buildId, BuildLogStreamType.STDERR, "BUILD",
                        "Build failed: " + adapterResult.getErrorMessage(), logContext);
            }
        } catch (com.platform.cicd.common.ResourceConflictException e) {
            log.info("Build ID {} was claimed by another worker instance or cancelled: {}", buildId, e.getMessage());
            // Invariant: Only release the concurrency slot if this specific call acquired it.
            // Never release another worker's active permit for the same build.
            if (concurrencyLimiter != null && permitAcquiredByThisCall) {
                concurrencyLimiter.releaseOrRecoverSlot(buildId, "Resource conflict during orchestration");
            }
            throw e;
        } catch (Exception e) {
            log.error("Unexpected error during build execution for build ID {}: category=EXECUTION_ERROR, exception={}, details={}",
                    buildId, e.getClass().getSimpleName(), com.platform.cicd.common.SecureLogSanitizer.sanitize(e.getMessage()));

            // Do not override a build that was already accepted or dispatched on the remote engine
            Build currentBuild = buildRepository.findById(buildId).orElse(null);
            if (currentBuild != null && (currentBuild.getStatus() == BuildStatus.QUEUED || currentBuild.getStatus() == BuildStatus.BUILDING)) {
                log.warn("Build ID {} was already accepted into status {} remotely; skipping FAILED override",
                        buildId, currentBuild.getStatus());
                return BuildExecutionResult.queued(
                        buildId,
                        engineType,
                        Instant.now(),
                        currentBuild.getJenkinsQueueId(),
                        currentBuild.getJenkinsQueueUrl(),
                        Collections.emptyMap()
                );
            }
            if (currentBuild != null && currentBuild.getStatus() == BuildStatus.UNCERTAIN) {
                log.warn("Build ID {} outcome is UNCERTAIN remotely; skipping FAILED override", buildId);
                return BuildExecutionResult.uncertain(buildId, engineType, Instant.now(), e.getMessage());
            }
            if (currentBuild != null && (currentBuild.getStatus() == BuildStatus.SUCCESS || currentBuild.getStatus() == BuildStatus.FAILED || currentBuild.getStatus() == BuildStatus.ABORTED)) {
                log.warn("Build ID {} is already in terminal status {}; preserving terminal state", buildId, currentBuild.getStatus());
                return BuildExecutionResult.builder()
                        .buildId(buildId)
                        .finalStatus(currentBuild.getStatus())
                        .engineType(engineType)
                        .startedAt(currentBuild.getStartedAt() != null ? currentBuild.getStartedAt() : Instant.now())
                        .completedAt(currentBuild.getCompletedAt() != null ? currentBuild.getCompletedAt() : Instant.now())
                        .errorMessage(currentBuild.getErrorMessage())
                        .build();
            }
            if (currentBuild != null && currentBuild.getStatus() == BuildStatus.CANCELLATION_REQUESTED) {
                log.warn("Build ID {} is in CANCELLATION_REQUESTED status; preserving cancellation state", buildId);
                return BuildExecutionResult.aborted(buildId, engineType, Instant.now(), "Cancellation requested");
            }

            String failMsg = "Unexpected execution failure: " + com.platform.cicd.common.SecureLogSanitizer.sanitize(e.getMessage());
            safelyAppendLog(trustedUserId, buildId, BuildLogStreamType.STDERR, "BUILD", failMsg, logContext);
            stageCoordinator.completeStageFailure(trustedUserId, buildId, 3, failMsg);
            return executeFinalization(
                    trustedUserId,
                    buildId,
                    engineType,
                    BuildStatus.FAILED,
                    Instant.now(),
                    null,
                    failMsg,
                    false,
                    Collections.emptyMap(),
                    logContext,
                    false
            );
        }

        // 9. Mandatory Stage 4 Finalization
        return executeFinalization(
                trustedUserId,
                buildId,
                engineType,
                adapterResult.getFinalStatus(),
                adapterResult.getStartedAt() != null ? adapterResult.getStartedAt() : Instant.now(),
                adapterResult.getImageTag(),
                adapterResult.getErrorMessage(),
                adapterResult.isAdmissionBlocked(),
                adapterResult.getExecutionMetadata(),
                logContext
        );
    }

    @Override
    public BuildExecutionResult completeBuildExecution(Long trustedUserId, Long buildId, BuildExecutionResult terminalResult) {
        if (trustedUserId == null || trustedUserId <= 0) {
            throw new IllegalArgumentException("Invalid trustedUserId: " + trustedUserId);
        }
        if (buildId == null || buildId <= 0) {
            throw new IllegalArgumentException("Invalid buildId: " + buildId);
        }
        if (terminalResult == null) {
            throw new IllegalArgumentException("Terminal result must not be null for build ID: " + buildId);
        }
        if (!terminalResult.isTerminal()) {
            throw new IllegalArgumentException("Cannot complete build execution with non-terminal status: " + terminalResult.getFinalStatus());
        }

        ReentrantLock lock = getCompletionLock(buildId);
        lock.lock();
        try {
            // 1. Verify build and tenant ownership via database lookup
            Build build = buildRepository.findByIdAndUserId(buildId, trustedUserId)
                    .orElseThrow(() -> new ResourceNotFoundException("Build not found or tenant access denied for build ID: " + buildId));

            Pipeline pipeline = build.getPipeline();
            Repository repository = build.getRepository();

            if (pipeline == null || !pipeline.getUser().getId().equals(trustedUserId)) {
                throw new ResourceNotFoundException("Pipeline not found or tenant access denied for build ID: " + buildId);
            }
            if (repository == null || !repository.getUser().getId().equals(trustedUserId)) {
                throw new ResourceNotFoundException("Repository not found or tenant access denied for build ID: " + buildId);
            }

            BuildStatus currentStatus = build.getStatus();
            boolean stage4Completed = stageCoordinator != null && stageCoordinator.isStageCompleted(trustedUserId, buildId, 4);
            boolean stagesEmpty = stageCoordinator != null && stageCoordinator.getStagesForBuild(trustedUserId, buildId).isEmpty();

            // Check for idempotency: if already in a terminal state AND (stage 4 is already completed OR stages were never initialized), return existing terminal result
            if ((currentStatus == BuildStatus.SUCCESS || currentStatus == BuildStatus.FAILED ||
                    currentStatus == BuildStatus.ABORTED || currentStatus == BuildStatus.UNCERTAIN) &&
                    (stage4Completed || stagesEmpty)) {
                log.info("Build ID {} is already in terminal status {} and finalized (stage4Completed={}, stagesEmpty={}), returning idempotent result",
                        buildId, currentStatus, stage4Completed, stagesEmpty);
                if (concurrencyLimiter != null && currentStatus != BuildStatus.UNCERTAIN) {
                    concurrencyLimiter.releaseOrRecoverSlot(buildId, "Idempotent terminal completion");
                }
                Instant completedAt = build.getCompletedAt() != null ? build.getCompletedAt() : Instant.now();
                Instant startedAt = build.getStartedAt() != null ? build.getStartedAt() : completedAt;
                Duration duration = (startedAt != null && completedAt != null) ? Duration.between(startedAt, completedAt) : Duration.ZERO;
                return BuildExecutionResult.builder()
                        .buildId(buildId)
                        .finalStatus(currentStatus)
                        .engineType(terminalResult.getEngineType() != null ? terminalResult.getEngineType() : configuredEngineType)
                        .startedAt(startedAt)
                        .completedAt(completedAt)
                        .duration(duration)
                        .imageTag(build.getImageTag())
                        .logStorageUri(build.getLogStorageUri())
                        .errorMessage(build.getErrorMessage())
                        .executionMetadata(terminalResult.getExecutionMetadata())
                        .build();
            }

            LogTrackingContext logContext = new LogTrackingContext();

            // 2. Complete Stage 3 (BUILD) if not already completed
            BuildStatus targetStatus = terminalResult.getFinalStatus();
            BuildEngineType engineType = terminalResult.getEngineType() != null ? terminalResult.getEngineType() : configuredEngineType;

            try {
                if (targetStatus == BuildStatus.SUCCESS) {
                    stageCoordinator.completeStageSuccess(trustedUserId, buildId, 3);
                    safelyAppendLog(trustedUserId, buildId, BuildLogStreamType.STAGE_EVENT, "BUILD",
                            "Build stage completed successfully via " + engineType, logContext);
                } else if (targetStatus == BuildStatus.ABORTED) {
                    String abortMsg = terminalResult.getErrorMessage() != null ? terminalResult.getErrorMessage() : "Build aborted";
                    stageCoordinator.completeStageFailure(trustedUserId, buildId, 3, abortMsg);
                    safelyAppendLog(trustedUserId, buildId, BuildLogStreamType.STDERR, "BUILD",
                            "Build aborted: " + abortMsg, logContext);
                } else if (targetStatus == BuildStatus.UNCERTAIN) {
                    String uncertainMsg = terminalResult.getErrorMessage() != null ? terminalResult.getErrorMessage() : "Build execution outcome uncertain";
                    stageCoordinator.completeStageFailure(trustedUserId, buildId, 3, uncertainMsg);
                    safelyAppendLog(trustedUserId, buildId, BuildLogStreamType.STDERR, "BUILD",
                            "Build outcome uncertain: " + uncertainMsg, logContext);
                } else {
                    String failMsg = terminalResult.getErrorMessage() != null ? terminalResult.getErrorMessage() : "Build execution failed";
                    stageCoordinator.completeStageFailure(trustedUserId, buildId, 3, failMsg);
                    safelyAppendLog(trustedUserId, buildId, BuildLogStreamType.STDERR, "BUILD",
                            "Build failed: " + failMsg, logContext);
                }
            } catch (Exception e) {
                log.warn("Stage 3 completion threw exception for build ID {}: exception={}, details={}",
                        buildId, e.getClass().getSimpleName(), com.platform.cicd.common.SecureLogSanitizer.sanitize(e.getMessage()));
            }

            // 3. Handle intermediate transition if transitioning from QUEUED to SUCCESS or UNCERTAIN
            if (build.getStatus() == BuildStatus.QUEUED && (targetStatus == BuildStatus.SUCCESS || targetStatus == BuildStatus.UNCERTAIN)) {
                try {
                    buildService.transitionStatus(trustedUserId, buildId, BuildStatus.BUILDING);
                } catch (Exception e) {
                    log.debug("Intermediate transition to BUILDING ignored for build ID {}: {}", buildId, e.getMessage());
                }
            }

            // 4. Final Progressive Log Drain for Jenkins execution
            if (logIngestionService != null && build.getJenkinsBuildNumber() != null && build.getRepository() != null) {
                try {
                    String jobName = "cicd_u" + trustedUserId + "_r" + build.getRepository().getId() + "_pipeline";
                    logIngestionService.pollFinalProgressiveLog(trustedUserId, buildId, jobName, build.getJenkinsBuildNumber());
                } catch (Exception logEx) {
                    log.debug("Final progressive log poll before finalization skipped for build ID {}: {}", buildId, logEx.getMessage());
                }
            }

            // 5. Mandatory Stage 4 Finalization
            Instant startedAt = terminalResult.getStartedAt() != null ? terminalResult.getStartedAt() : build.getStartedAt();
            if (startedAt == null) {
                startedAt = Instant.now();
            }

            boolean confirmedTerminated = (targetStatus != BuildStatus.UNCERTAIN);
            return executeFinalization(
                    trustedUserId,
                    buildId,
                    engineType,
                    targetStatus,
                    startedAt,
                    terminalResult.getImageTag() != null ? terminalResult.getImageTag() : build.getImageTag(),
                    terminalResult.getErrorMessage(),
                    terminalResult.isAdmissionBlocked(),
                    terminalResult.getExecutionMetadata(),
                    logContext,
                    confirmedTerminated
            );
        } finally {
            lock.unlock();
        }
    }

    private ReentrantLock getCompletionLock(Long buildId) {
        int stripeIndex = Math.abs(buildId.hashCode() % STRIPE_COUNT);
        return completionStripes[stripeIndex];
    }

    private BuildExecutionResult executeFinalization(
            Long trustedUserId,
            Long buildId,
            BuildEngineType engineType,
            BuildStatus targetStatus,
            Instant startedAt,
            String imageTag,
            String errorMessage,
            boolean isAdmissionBlocked,
            Map<String, String> executionMetadata,
            LogTrackingContext logContext) {
        return executeFinalization(
                trustedUserId,
                buildId,
                engineType,
                targetStatus,
                startedAt,
                imageTag,
                errorMessage,
                isAdmissionBlocked,
                executionMetadata,
                logContext,
                targetStatus != BuildStatus.UNCERTAIN
        );
    }

    /**
     * Executes mandatory finalization work for Stage 4.
     *
     * <p>Key Guarantees:
     * <ul>
     *   <li>Runs for all terminal outcomes (SUCCESS, FAILED, ABORTED, UNCERTAIN, BLOCKED).</li>
     *   <li>Stage 4 transitions to RUNNING and records terminal outcome.</li>
     *   <li>Mandatory persistence (status, image tag) must succeed for Stage 4 to complete successfully.</li>
     *   <li>If mandatory persistence fails, Stage 4 is marked FAILED and build is never reported as SUCCESS.</li>
     *   <li>Best-effort log finalization failure does not fail an otherwise successful build, but is explicitly tracked.</li>
     *   <li>When log finalization fails, logStorageUri is not claimed or recorded.</li>
     *   <li>Incomplete log persistence records a sanitized diagnostic in execution metadata.</li>
     *   <li>Separates remote execution termination from database persistence outcomes.</li>
     *   <li>Releases concurrency slot ONLY on confirmed remote termination; retains slot if remote execution is active or uncertain.</li>
     * </ul>
     */
    private BuildExecutionResult executeFinalization(
            Long trustedUserId,
            Long buildId,
            BuildEngineType engineType,
            BuildStatus targetStatus,
            Instant startedAt,
            String imageTag,
            String errorMessage,
            boolean isAdmissionBlocked,
            Map<String, String> executionMetadata,
            LogTrackingContext logContext,
            boolean remoteExecutionConfirmedTerminated) {

        // 1. Mandatory Stage 4 execution start
        try {
            stageCoordinator.startStage(trustedUserId, buildId, 4);
        } catch (IllegalStateException e) {
            log.debug("Stage 4 already started or in terminal status for build ID {}: exception={}, details={}",
                    buildId, e.getClass().getSimpleName(), com.platform.cicd.common.SecureLogSanitizer.sanitize(e.getMessage()));
        }
        safelyAppendLog(trustedUserId, buildId, BuildLogStreamType.STAGE_EVENT, "FINALIZATION",
                "Beginning mandatory build finalization for status: " + targetStatus, logContext);

        // 2. Mandatory Build Result & Metadata Persistence
        try {
            Build build = buildRepository.findByIdAndUserId(buildId, trustedUserId)
                    .orElseThrow(() -> new ResourceNotFoundException("Build not found during finalization: " + buildId));

            if (targetStatus != null && build.getStatus() != targetStatus) {
                Build transitioned = buildService.transitionStatus(trustedUserId, buildId, targetStatus);
                build = transitioned != null
                        ? transitioned
                        : buildRepository.findByIdAndUserId(buildId, trustedUserId).orElse(build);
                if (build.getStatus() != targetStatus) {
                    build.setStatus(targetStatus);
                }
            }
            if (imageTag != null) {
                Build updatedImage = buildService.updateImageTag(trustedUserId, buildId, imageTag);
                if (updatedImage != null) {
                    build = updatedImage;
                }
            }
            if (errorMessage != null && !errorMessage.isBlank() && (build.getErrorMessage() == null || build.getErrorMessage().isBlank())) {
                Build latestBuild = buildRepository.findByIdAndUserId(buildId, trustedUserId).orElse(build);
                if (targetStatus != null && latestBuild.getStatus() == BuildStatus.PENDING) {
                    latestBuild.setStatus(targetStatus);
                }
                latestBuild.setErrorMessage(com.platform.cicd.common.SecureLogSanitizer.sanitize(errorMessage));
                build = buildRepository.save(latestBuild);
            }

            // Concurrency permit management: release only on confirmed remote termination
            if (concurrencyLimiter != null) {
                if (!remoteExecutionConfirmedTerminated || targetStatus == BuildStatus.UNCERTAIN) {
                    concurrencyLimiter.retainSlotUnconfirmed(buildId, errorMessage != null ? errorMessage : "Unconfirmed/uncertain remote execution outcome");
                } else {
                    concurrencyLimiter.releaseOrRecoverSlot(buildId, "Terminal finalization: " + targetStatus);
                }
            }
        } catch (Exception persistenceEx) {
            log.error("Mandatory finalization persistence failed for build ID {}: category=DATABASE_PERSISTENCE_ERROR, exception={}, details={}",
                    buildId, persistenceEx.getClass().getSimpleName(), com.platform.cicd.common.SecureLogSanitizer.sanitize(persistenceEx.getMessage()));
            String persistFailMsg = "Mandatory persistence failed during finalization: " + com.platform.cicd.common.SecureLogSanitizer.sanitize(persistenceEx.getMessage());
            stageCoordinator.completeStageFailure(trustedUserId, buildId, 4, persistFailMsg);

            // Separate remote execution termination from database finalization failure:
            // Never release permit merely because Stage 4 persistence failed!
            // If remote execution is still active or uncertain, retain permit unconfirmed.
            // Release only if remote execution was positively confirmed terminated.
            if (concurrencyLimiter != null) {
                if (!remoteExecutionConfirmedTerminated || targetStatus == BuildStatus.UNCERTAIN) {
                    concurrencyLimiter.retainSlotUnconfirmed(buildId, "Stage 4 persistence failed; remote execution active or uncertain: " + persistFailMsg);
                } else {
                    concurrencyLimiter.releaseOrRecoverSlot(buildId, "Confirmed remote termination (Stage 4 persistence failed): " + targetStatus);
                }
            }

            // Required persistence failed: we MUST NOT report SUCCESS even if targetStatus was SUCCESS!
            BuildStatus terminalStatus = (targetStatus == BuildStatus.SUCCESS) ? BuildStatus.FAILED : targetStatus;
            Instant completedAt = Instant.now();
            Duration duration = (startedAt != null) ? Duration.between(startedAt, completedAt) : Duration.ZERO;
            return BuildExecutionResult.builder()
                    .buildId(buildId)
                    .finalStatus(terminalStatus)
                    .engineType(engineType)
                    .startedAt(startedAt)
                    .completedAt(completedAt)
                    .duration(duration)
                    .errorMessage(persistFailMsg)
                    .admissionBlocked(isAdmissionBlocked)
                    .executionMetadata(Map.of("finalizationFailure", persistFailMsg))
                    .build();
        }

        // 3. Best-Effort Log Finalization
        String finalLogUri = null;
        if (logCollector != null) {
            try {
                finalLogUri = logCollector.finalizeLog(trustedUserId, buildId);
                if (finalLogUri != null) {
                    buildService.updateLogStorageUri(trustedUserId, buildId, finalLogUri);
                }
            } catch (Exception logFinalizeEx) {
                log.warn("Failed to finalize build log for build ID {}: category=LOG_FINALIZATION_ERROR, exception={}, details={}",
                        buildId, logFinalizeEx.getClass().getSimpleName(), com.platform.cicd.common.SecureLogSanitizer.sanitize(logFinalizeEx.getMessage()));
                if (logContext != null) {
                    logContext.recordFinalizeFailure(logFinalizeEx);
                }
                // Never claim logs were successfully finalized when storage finalization failed
                finalLogUri = null;
            }
        }

        if (logIngestionService != null) {
            try {
                logIngestionService.clearBuildTracking(buildId);
            } catch (Exception ignored) {
            }
        }

        // 4. Compile execution metadata and record log persistence status
        Map<String, String> finalMetadata = new HashMap<>(executionMetadata != null ? executionMetadata : Collections.emptyMap());
        if (logContext != null && logContext.hasAnyFailure()) {
            finalMetadata.put("logPersistenceStatus", "INCOMPLETE");
            finalMetadata.put("logFailureDiagnostic", logContext.getDiagnostic());
            log.warn("Build ID {} finalized with incomplete log persistence: details={}",
                    buildId, com.platform.cicd.common.SecureLogSanitizer.sanitize(logContext.getDiagnostic()));
        } else {
            finalMetadata.put("logPersistenceStatus", "COMPLETE");
        }

        // 5. Complete Stage 4 Successfully
        try {
            stageCoordinator.completeStageSuccess(trustedUserId, buildId, 4);
        } catch (IllegalStateException e) {
            log.debug("Stage 4 already completed for build ID {}: exception={}, details={}",
                    buildId, e.getClass().getSimpleName(), com.platform.cicd.common.SecureLogSanitizer.sanitize(e.getMessage()));
        }

        // 6. Return Structured Execution Result
        Instant completedAt = Instant.now();
        Duration duration = (startedAt != null) ? Duration.between(startedAt, completedAt) : Duration.ZERO;

        return BuildExecutionResult.builder()
                .buildId(buildId)
                .finalStatus(targetStatus)
                .engineType(engineType)
                .startedAt(startedAt)
                .completedAt(completedAt)
                .duration(duration)
                .imageTag(imageTag)
                .logStorageUri(finalLogUri)
                .errorMessage(errorMessage)
                .admissionBlocked(isAdmissionBlocked)
                .executionMetadata(Collections.unmodifiableMap(finalMetadata))
                .build();
    }

    private void safelyAppendLog(Long userId, Long buildId, BuildLogStreamType streamType, String stageName, String msg, LogTrackingContext logContext) {
        if (logCollector == null) return;
        try {
            logCollector.appendLog(userId, buildId, streamType, stageName, msg);
        } catch (Exception e) {
            log.warn("Failed to append build log for build ID {}: category=LOG_APPEND_ERROR, exception={}, details={}",
                    buildId, e.getClass().getSimpleName(), com.platform.cicd.common.SecureLogSanitizer.sanitize(e.getMessage()));
            if (logContext != null) {
                logContext.recordAppendFailure(e);
            }
        }
    }

    public BuildConcurrencyLimiter getConcurrencyLimiter() {
        return concurrencyLimiter;
    }

    /**
     * Explicit context tracking log collection and storage failures without silencing them.
     */
    public static class LogTrackingContext {
        private boolean appendFailed = false;
        private boolean finalizeFailed = false;
        private String logFailureDiagnostic = null;

        public void recordAppendFailure(Exception e) {
            this.appendFailed = true;
            if (this.logFailureDiagnostic == null) {
                this.logFailureDiagnostic = "Log append incomplete: " + sanitize(e != null ? e.getMessage() : "unknown error");
            }
        }

        public void recordFinalizeFailure(Exception e) {
            this.finalizeFailed = true;
            this.logFailureDiagnostic = "Log finalization failed: " + sanitize(e != null ? e.getMessage() : "unknown error");
        }

        public boolean hasAnyFailure() {
            return appendFailed || finalizeFailed;
        }

        public boolean isAppendFailed() {
            return appendFailed;
        }

        public boolean isFinalizeFailed() {
            return finalizeFailed;
        }

        public String getDiagnostic() {
            return logFailureDiagnostic;
        }

        private static String sanitize(String msg) {
            if (msg == null || msg.isBlank()) return "unknown storage error";
            return com.platform.cicd.common.SecureLogSanitizer.sanitize(msg);
        }
    }
}
