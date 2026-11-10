package com.platform.cicd.jenkins;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.build.orchestration.BuildEngineType;
import com.platform.cicd.build.orchestration.BuildExecutionAdapter;
import com.platform.cicd.build.orchestration.BuildExecutionContext;
import com.platform.cicd.build.orchestration.BuildExecutionResult;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.docker.resource.BuildAdmissionGate;
import com.platform.cicd.docker.resource.BuildAdmissionRejectedException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Production implementation of {@link BuildExecutionAdapter} bridging the orchestration layer
 * to existing Jenkins execution and state management services.
 *
 * <p>Key Invariants:
 * <ul>
 *   <li>Registered as {@link BuildEngineType#JENKINS}.</li>
 *   <li>Executes asynchronously: submits trigger to Jenkins queue, captures queue coordinates,
 *       and returns structured {@code QUEUED} result immediately without waiting for build completion.</li>
 *   <li>Preserves platform correlation identifier ({@code PLATFORM_BUILD_ID}) and cancellation-race safety.</li>
 *   <li>Delegates connectivity, triggering, queue tracking, and cancellation directly to {@link JenkinsService}.</li>
 *   <li>Never auto-retries ambiguous trigger outcomes, mapping timeouts to {@link BuildStatus#UNCERTAIN}.</li>
 *   <li>Enforces {@link BuildAdmissionGate} checks prior to trigger dispatch.</li>
 * </ul>
 */
@Component
@Slf4j
public class JenkinsBuildExecutionAdapter implements BuildExecutionAdapter {

    private final JenkinsService jenkinsService;
    private final BuildRepository buildRepository;
    private final BuildAdmissionGate admissionGate;

    private final Map<String, BuildIdentity> tokenRegistry = new ConcurrentHashMap<>();

    public record BuildIdentity(Long userId, Long buildId) {}

    @Autowired
    public JenkinsBuildExecutionAdapter(JenkinsService jenkinsService,
                                       BuildRepository buildRepository,
                                       @Autowired(required = false) BuildAdmissionGate admissionGate) {
        this.jenkinsService = jenkinsService;
        this.buildRepository = buildRepository;
        this.admissionGate = admissionGate;
    }

    @Override
    public BuildEngineType getEngineType() {
        return BuildEngineType.JENKINS;
    }

    @Override
    public boolean isAvailable() {
        try {
            return jenkinsService.isConnected();
        } catch (Exception e) {
            log.warn("Jenkins adapter availability check failed: {}", e.getMessage());
            return false;
        }
    }

    @Override
    public BuildExecutionResult execute(BuildExecutionContext context) {
        if (context == null) {
            throw new IllegalArgumentException("BuildExecutionContext cannot be null");
        }
        Long buildId = context.getBuildId();
        Long userId = context.getTenantUserId();
        if (buildId == null || buildId <= 0 || userId == null || userId <= 0) {
            throw new IllegalArgumentException("Invalid build ID [" + buildId + "] or tenant user ID [" + userId + "] in execution context");
        }

        // Fail-closed admission gate check
        if (admissionGate != null && !admissionGate.isAdmittingBuilds()) {
            String lockReason = admissionGate.getLockReason();
            log.warn("Build admission gate locked, rejecting Jenkins execution for build ID {}: {}", buildId, lockReason);
            return BuildExecutionResult.blocked(buildId, BuildEngineType.JENKINS,
                    lockReason != null ? lockReason : "Admission gate locked");
        }

        if (context.getExecutionToken() != null && !context.getExecutionToken().isBlank()) {
            tokenRegistry.put(context.getExecutionToken().trim(), new BuildIdentity(userId, buildId));
        }

        Instant startedAt = Instant.now();

        try {
            log.info("JenkinsBuildExecutionAdapter submitting asynchronous trigger for build ID {} (user ID {})", buildId, userId);
            Build queuedBuild = jenkinsService.triggerPlatformBuild(userId, buildId, context.getEnvironmentVariables());

            if (queuedBuild == null) {
                log.error("Jenkins trigger returned null build entity for build ID {}", buildId);
                return BuildExecutionResult.failure(
                        buildId, BuildEngineType.JENKINS, startedAt, Instant.now(),
                        "Jenkins trigger returned null build record", null, Collections.emptyMap()
                );
            }

            if (queuedBuild.getStatus() == BuildStatus.ABORTED) {
                log.warn("Build ID {} was cancelled during trigger sequence", buildId);
                return BuildExecutionResult.aborted(
                        buildId, BuildEngineType.JENKINS, startedAt,
                        queuedBuild.getErrorMessage() != null ? queuedBuild.getErrorMessage() : "Build cancelled in flight"
                );
            }

            if (queuedBuild.getStatus() == BuildStatus.UNCERTAIN) {
                log.warn("Build ID {} trigger outcome is UNCERTAIN on Jenkins", buildId);
                return BuildExecutionResult.uncertain(
                        buildId, BuildEngineType.JENKINS, startedAt,
                        queuedBuild.getErrorMessage() != null ? queuedBuild.getErrorMessage() : "Ambiguous Jenkins trigger outcome"
                );
            }

            if (queuedBuild.getStatus() != BuildStatus.QUEUED && queuedBuild.getStatus() != BuildStatus.BUILDING) {
                log.error("Build ID {} entered unexpected status {} after trigger", buildId, queuedBuild.getStatus());
                return BuildExecutionResult.failure(
                        buildId, BuildEngineType.JENKINS, startedAt, Instant.now(),
                        "Unexpected build status after Jenkins trigger: " + queuedBuild.getStatus(), null, Collections.emptyMap()
                );
            }

            // Return non-terminal QUEUED result immediately after successful queue acceptance
            Map<String, String> metadata = new HashMap<>();
            if (queuedBuild.getJenkinsQueueId() != null) {
                metadata.put("jenkinsQueueId", String.valueOf(queuedBuild.getJenkinsQueueId()));
            }
            if (queuedBuild.getJenkinsQueueUrl() != null) {
                metadata.put("jenkinsQueueUrl", queuedBuild.getJenkinsQueueUrl());
            }
            metadata.put(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME, String.valueOf(buildId));
            if (context.getExecutionToken() != null) {
                metadata.put("executionToken", context.getExecutionToken());
            }

            log.info("Build ID {} accepted into Jenkins queue as queue ID {} (URL: {}). Handing off asynchronously.",
                    buildId, queuedBuild.getJenkinsQueueId(), queuedBuild.getJenkinsQueueUrl());

            return BuildExecutionResult.queued(
                    buildId,
                    BuildEngineType.JENKINS,
                    startedAt,
                    queuedBuild.getJenkinsQueueId(),
                    queuedBuild.getJenkinsQueueUrl(),
                    metadata
            );

        } catch (BuildAdmissionRejectedException e) {
            log.warn("Jenkins trigger rejected by admission gate for build ID {}: {}", buildId, e.getMessage());
            return BuildExecutionResult.blocked(buildId, BuildEngineType.JENKINS, e.getMessage());
        } catch (JenkinsTimeoutException e) {
            log.error("Jenkins trigger timed out for build ID {}. Retained UNCERTAIN without auto-retry.", buildId);
            return BuildExecutionResult.uncertain(buildId, BuildEngineType.JENKINS, startedAt, e.getMessage());
        } catch (ResourceConflictException e) {
            log.warn("Jenkins trigger conflict for build ID {}: {}", buildId, e.getMessage());
            Build current = buildRepository.findById(buildId).orElse(null);
            if (current != null && current.getStatus() == BuildStatus.ABORTED) {
                return BuildExecutionResult.aborted(buildId, BuildEngineType.JENKINS, startedAt, e.getMessage());
            }
            if (e.getMessage() != null && e.getMessage().toLowerCase().contains("cancelled")) {
                return BuildExecutionResult.aborted(buildId, BuildEngineType.JENKINS, startedAt, e.getMessage());
            }
            throw e;
        } catch (Exception e) {
            log.error("Failed to execute Jenkins trigger for build ID {}: {}", buildId, e.getMessage());
            Build current = buildRepository.findById(buildId).orElse(null);
            if (current != null && (current.getStatus() == BuildStatus.QUEUED || current.getStatus() == BuildStatus.BUILDING)) {
                log.warn("Build ID {} was already remotely accepted into status {}; returning queued result despite exception",
                        buildId, current.getStatus());
                return BuildExecutionResult.queued(buildId, BuildEngineType.JENKINS, startedAt,
                        current.getJenkinsQueueId(), current.getJenkinsQueueUrl(), Collections.emptyMap());
            }
            if (current != null && current.getStatus() == BuildStatus.UNCERTAIN) {
                return BuildExecutionResult.uncertain(buildId, BuildEngineType.JENKINS, startedAt, e.getMessage());
            }
            if (current != null && (current.getStatus() == BuildStatus.SUCCESS || current.getStatus() == BuildStatus.FAILED || current.getStatus() == BuildStatus.ABORTED)) {
                return BuildExecutionResult.builder()
                        .buildId(buildId)
                        .finalStatus(current.getStatus())
                        .engineType(BuildEngineType.JENKINS)
                        .startedAt(current.getStartedAt() != null ? current.getStartedAt() : startedAt)
                        .completedAt(current.getCompletedAt() != null ? current.getCompletedAt() : Instant.now())
                        .errorMessage(current.getErrorMessage())
                        .build();
            }
            if (current != null && current.getStatus() == BuildStatus.CANCELLATION_REQUESTED) {
                return BuildExecutionResult.aborted(buildId, BuildEngineType.JENKINS, startedAt, "Cancellation requested");
            }
            return BuildExecutionResult.failure(
                    buildId, BuildEngineType.JENKINS, startedAt, Instant.now(),
                    e.getMessage(), null, Collections.emptyMap()
            );
        }
    }

    @Override
    public boolean cancel(String executionToken) {
        if (executionToken == null || executionToken.isBlank()) {
            return false;
        }

        BuildIdentity identity = tokenRegistry.get(executionToken.trim());
        if (identity != null) {
            return cancel(identity.userId(), identity.buildId());
        }

        // Fallback: check if executionToken is a numeric build ID
        try {
            Long buildId = Long.parseLong(executionToken.trim());
            Build build = buildRepository.findById(buildId).orElse(null);
            if (build != null && build.getUser() != null) {
                return cancel(build.getUser().getId(), buildId);
            }
        } catch (NumberFormatException ignored) {
        }

        return false;
    }

    /**
     * Directly cancels an active or queued build using authenticated tenant coordinates.
     */
    public boolean cancel(Long trustedUserId, Long buildId) {
        if (trustedUserId == null || buildId == null || trustedUserId <= 0 || buildId <= 0) {
            return false;
        }
        try {
            Build cancelled = jenkinsService.cancelBuild(trustedUserId, buildId);
            return cancelled != null && cancelled.getStatus() == BuildStatus.ABORTED;
        } catch (Exception e) {
            log.warn("Jenkins cancellation failed for build ID {}: {}", buildId, e.getMessage());
            return false;
        }
    }
}

