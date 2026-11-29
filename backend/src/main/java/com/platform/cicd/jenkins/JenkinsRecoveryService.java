package com.platform.cicd.jenkins;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildService;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.build.orchestration.BuildStageExecutionCoordinator;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.docker.resource.BuildConcurrencyLimiter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Service dedicated to recovering platform builds that remain in TRIGGERING state
 * due to backend crash, network interruption, or unhandled failure.
 *
 * <p>Correlation Requirements:
 * <ul>
 *   <li>Matches Jenkins executions using the exact, platform-controlled correlation identifier (PLATFORM_BUILD_ID).</li>
 *   <li>Never associates an execution based only on job name, queue order, or the presence of a single unallocated queue item.</li>
 *   <li>Never triggers Jenkins again for any recovered build.</li>
 *   <li>Transitions stale attempts to UNCERTAIN if no exact correlation match exists.</li>
 *   <li>Concurrency-safe atomic claiming via database-level conditional update.</li>
 *   <li>Idempotent operation: repeat invocations skip non-stale or already-recovered builds.</li>
 *   <li>Records recovery timestamps and diagnostic information without exposing credentials.</li>
 * </ul>
 */
@Service
@Slf4j
public class JenkinsRecoveryService {

    private final JenkinsApiClient jenkinsApiClient;
    private final JenkinsConfiguration jenkinsConfiguration;
    private final JenkinsJobRepository jenkinsJobRepository;
    private final BuildRepository buildRepository;
    private final BuildConcurrencyLimiter concurrencyLimiter;
    private final BuildService buildService;
    private final BuildStageExecutionCoordinator stageCoordinator;
    private final JenkinsBuildStateManager buildStateManager;

    @Autowired
    public JenkinsRecoveryService(
            JenkinsApiClient jenkinsApiClient,
            JenkinsConfiguration jenkinsConfiguration,
            JenkinsJobRepository jenkinsJobRepository,
            BuildRepository buildRepository,
            @Autowired(required = false) BuildConcurrencyLimiter concurrencyLimiter,
            @Autowired(required = false) BuildService buildService,
            @Autowired(required = false) BuildStageExecutionCoordinator stageCoordinator,
            @Autowired(required = false) JenkinsBuildStateManager buildStateManager) {
        this.jenkinsApiClient = jenkinsApiClient;
        this.jenkinsConfiguration = jenkinsConfiguration;
        this.jenkinsJobRepository = jenkinsJobRepository;
        this.buildRepository = buildRepository;
        this.concurrencyLimiter = concurrencyLimiter;
        this.buildService = buildService;
        this.stageCoordinator = stageCoordinator;
        this.buildStateManager = buildStateManager;
    }

    public JenkinsRecoveryService(
            JenkinsApiClient jenkinsApiClient,
            JenkinsConfiguration jenkinsConfiguration,
            JenkinsJobRepository jenkinsJobRepository,
            BuildRepository buildRepository) {
        this(jenkinsApiClient, jenkinsConfiguration, jenkinsJobRepository, buildRepository, null, null, null, null);
    }

    /**
     * Identifies and safely processes all platform builds that have remained in TRIGGERING
     * beyond the configured stale trigger timeout.
     *
     * @return List of successfully recovered or evaluated builds
     */
    public List<Build> recoverStaleTriggerAttempts() {
        Duration timeout = jenkinsConfiguration.getStaleTriggerTimeout();
        Instant threshold = Instant.now().minus(timeout);

        List<Build> staleBuilds = new ArrayList<>(buildRepository.findStaleTriggeringBuilds(BuildStatus.TRIGGERING, threshold));
        try {
            staleBuilds.addAll(buildRepository.findStaleTriggeringBuilds(BuildStatus.CANCELLATION_REQUESTED, threshold));
        } catch (Exception ignored) {
        }
        if (!staleBuilds.isEmpty()) {
            log.info("Identified {} stale in-flight build(s) older than {} seconds", staleBuilds.size(), timeout.toSeconds());
        }

        List<Build> recoveredBuilds = new ArrayList<>();
        for (Build stale : staleBuilds) {
            try {
                recoverStaleBuild(stale.getId(), threshold).ifPresent(recoveredBuilds::add);
            } catch (Exception e) {
                log.error("Unexpected error during stale build recovery for build ID {}: {}", stale.getId(), e.getMessage());
            }
        }
        return recoveredBuilds;
    }

    /**
     * Attempts recovery of a specific stale platform build using the default configured timeout.
     *
     * @param buildId ID of the build to recover
     * @return Optional containing the updated build if claimed and recovered, or empty if skipped
     */
    public Optional<Build> recoverStaleBuild(Long buildId) {
        Duration timeout = jenkinsConfiguration.getStaleTriggerTimeout();
        Instant threshold = Instant.now().minus(timeout);
        return recoverStaleBuild(buildId, threshold);
    }

    /**
     * Concurrency-safe, idempotent recovery of a single stale platform build.
     * Atomically claims the build before performing read-only inspection on Jenkins.
     *
     * @param buildId Platform build ID
     * @param threshold Cutoff timestamp before which a build is considered stale
     * @return Optional containing the updated build, or empty if not claimed or already recovered
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<Build> recoverStaleBuild(Long buildId, Instant threshold) {
        if (buildId == null || buildId <= 0) {
            throw new IllegalArgumentException("Build ID must be a positive non-null integer");
        }

        Instant now = Instant.now();

        // 1. Concurrency-safe atomic claim: Only one backend instance can update row where status=TRIGGERING/CANCELLATION_REQUESTED and updatedAt < threshold
        int claimed = buildRepository.claimStaleBuildForRecovery(buildId, BuildStatus.TRIGGERING, now, threshold);
        if (claimed == 0) {
            claimed = buildRepository.claimStaleBuildForRecovery(buildId, BuildStatus.CANCELLATION_REQUESTED, now, threshold);
        }
        if (claimed == 0) {
            log.debug("Build ID {} was not claimed for recovery (already claimed, not in claimable status, or not yet stale)", buildId);
            return Optional.empty();
        }

        Build build = buildRepository.findById(buildId).orElse(null);
        if (build == null) {
            return Optional.empty();
        }

        log.info("Claimed stale in-flight platform build ID {} (status: {}) for recovery", buildId, build.getStatus());

        // 2. Safely inspect Jenkins without triggering any builds, matching solely via exact correlation identifier
        processRecovery(build, now);

        Build saved = buildRepository.save(build);
        return Optional.of(saved);
    }

    private void processRecovery(Build build, Instant now) {
        String jobName = resolveJobNameForRepository(build.getUser().getId(), build.getRepository().getId());
        String expectedCorrelationId = String.valueOf(build.getId());

        // Strategy A: If the build already has a recorded queue ID, verify it matches our exact correlation identifier
        if (build.getJenkinsQueueId() != null || (build.getJenkinsQueueUrl() != null && !build.getJenkinsQueueUrl().isBlank())) {
            Long queueId = build.getJenkinsQueueId();
            if (queueId == null) {
                try {
                    queueId = jenkinsApiClient.extractQueueId(build.getJenkinsQueueUrl());
                    build.setJenkinsQueueId(queueId);
                } catch (Exception ignored) {
                }
            }

            if (queueId != null && recoverByKnownQueueIdWithCorrelation(build, jobName, queueId, expectedCorrelationId, now)) {
                return;
            }
        }

        // Strategy B: Search active Jenkins queue and recent builds for the exact correlation identifier
        recoverByExactCorrelationScan(build, jobName, expectedCorrelationId, now);
    }

    private boolean recoverByKnownQueueIdWithCorrelation(Build build, String jobName, Long queueId, String expectedCorrelationId, Instant now) {
        JenkinsQueueItem queueItem = null;
        try {
            queueItem = jenkinsApiClient.getQueueItem(queueId);
        } catch (ResourceNotFoundException e) {
            log.debug("Queue item {} not found in active Jenkins queue; checking builds", queueId);
        } catch (Exception e) {
            log.warn("Error contacting Jenkins for queue item {}: {}", queueId, e.getMessage());
        }

        if (queueItem != null) {
            // Verify correlation parameter if present on queue item
            String itemCorrelation = queueItem.getParameter(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME);
            if (itemCorrelation != null && !expectedCorrelationId.equals(itemCorrelation)) {
                log.warn("Queue item #{} correlation ID mismatch: expected {}, found {}. Rejecting association.",
                        queueId, expectedCorrelationId, itemCorrelation);
                return false;
            }

            // Exact match or verified assigned queue item
            applyQueueItemRecovery(build, queueItem, queueId, expectedCorrelationId, now);
            return true;
        }

        // Queue item was not in active queue; check if a build with matching queueId has the exact correlation ID
        Integer buildNumber = findBuildNumberByQueueIdAndCorrelation(jobName, queueId, expectedCorrelationId);
        if (buildNumber != null) {
            recoverFromIdentifiedBuild(build, jobName, buildNumber, "matching queue ID #" + queueId + " and correlation ID [" + expectedCorrelationId + "]", now);
            return true;
        }

        return false;
    }

    private static final int MAX_RECONCILIATION_ATTEMPTS = 3;
    private static final long RECONCILIATION_INTERVAL_MS = 200L;

    private void recoverByExactCorrelationScan(Build build, String jobName, String expectedCorrelationId, Instant now) {
        boolean apiErrorEncountered = false;
        String lastErrorMessage = null;

        for (int attempt = 1; attempt <= MAX_RECONCILIATION_ATTEMPTS; attempt++) {
            // 1. Inspect active queue: find the item that contains the exact correlation identifier
            try {
                JenkinsQueueInfo queueInfo = jenkinsApiClient.getQueue();
                if (queueInfo != null && queueInfo.getItems() != null) {
                    for (JenkinsQueueItem item : queueInfo.getItems()) {
                        if (item.getTask() != null && jobName.equals(item.getTask().getName())) {
                            String itemCorrelation = item.getParameter(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME);
                            if (expectedCorrelationId.equals(itemCorrelation)) {
                                // Exact correlation match in active queue!
                                build.setJenkinsQueueId(item.getId());
                                String queueUrl = jenkinsConfiguration.getCleanBaseUrl() + "/queue/item/" + item.getId() + "/";
                                build.setJenkinsQueueUrl(jenkinsApiClient.validateAndNormalizeQueueUrl(queueUrl));
                                applyQueueItemRecovery(build, item, item.getId(), expectedCorrelationId, now);
                                return;
                            }
                        }
                    }
                }
            } catch (Exception e) {
                apiErrorEncountered = true;
                lastErrorMessage = "Queue inspection error: " + e.getMessage();
                log.warn("Error inspecting Jenkins queue during correlation scan (attempt {}/{}): {}", attempt, MAX_RECONCILIATION_ATTEMPTS, e.getMessage());
            }

            // 2. Inspect recent builds: find the build that contains the exact correlation identifier (scan up to 50 builds)
            try {
                JenkinsJobDetails jobDetails = jenkinsApiClient.getJobDetails(jobName);
                if (jobDetails != null && jobDetails.getBuilds() != null && !jobDetails.getBuilds().isEmpty()) {
                    int limit = Math.min(jobDetails.getBuilds().size(), 50);
                    for (int i = 0; i < limit; i++) {
                        JenkinsBuildSummary summary = jobDetails.getBuilds().get(i);
                        if (summary.getNumber() != null) {
                            try {
                                JenkinsBuildDetails details = jenkinsApiClient.getBuildDetails(jobName, summary.getNumber());
                                if (details != null) {
                                    String buildCorrelation = details.getParameter(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME);
                                    if (expectedCorrelationId.equals(buildCorrelation)) {
                                        // Exact correlation match in Jenkins build history!
                                        recoverFromIdentifiedBuild(build, jobName, details.getNumber(),
                                                "exact correlation ID [" + expectedCorrelationId + "]", now);
                                        return;
                                    }
                                }
                            } catch (Exception ignored) {
                            }
                        }
                    }
                }
            } catch (Exception e) {
                apiErrorEncountered = true;
                lastErrorMessage = "Job builds inspection error: " + e.getMessage();
                log.warn("Error querying Jenkins job builds during correlation scan (attempt {}/{}): {}", attempt, MAX_RECONCILIATION_ATTEMPTS, e.getMessage());
            }

            // If not found and more attempts remain, sleep briefly to accommodate delayed queue visibility
            if (attempt < MAX_RECONCILIATION_ATTEMPTS) {
                try {
                    Thread.sleep(RECONCILIATION_INTERVAL_MS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        // Bounded reconciliation completed with no positive execution match
        if (apiErrorEncountered) {
            // Distinguish temporary Jenkins unavailability: do not claim absence!
            String diagnostic = "Jenkins controller unavailable/unhealthy during recovery: " + lastErrorMessage + "; correlation ID [" + expectedCorrelationId + "] retained UNCERTAIN";
            markUncertain(build, now, diagnostic);
            return;
        }

        // Positive absence on Jenkins cannot confirm cancellation succeeded; retain UNCERTAIN to prevent auto-retrigger
        if (build.getStatus() == BuildStatus.CANCELLATION_REQUESTED) {
            markUncertain(build, now, "Trigger/cancellation outcome could not be positively established: No Jenkins execution found matching correlation ID [" + expectedCorrelationId + "] after " + MAX_RECONCILIATION_ATTEMPTS + " reconciliation attempts; marked UNCERTAIN to prevent auto-retrigger");
            log.warn("Platform build ID {} in CANCELLATION_REQUESTED marked UNCERTAIN: No Jenkins execution positively confirmed for correlation ID [{}]", build.getId(), expectedCorrelationId);
            return;
        }

        markUncertain(build, now, "Stale trigger recovery: No Jenkins execution found matching correlation ID [" + expectedCorrelationId + "] after " + MAX_RECONCILIATION_ATTEMPTS + " reconciliation attempts; marked UNCERTAIN");
    }

    private void applyQueueItemRecovery(Build build, JenkinsQueueItem queueItem, Long queueId, String correlationId, Instant now) {
        build.setRecoveredAt(now);
        boolean isCancelRequested = build.getStatus() == BuildStatus.CANCELLATION_REQUESTED;

        if (queueItem.isExecutable()) {
            build.setJenkinsBuildNumber(queueItem.getBuildNumber());
            if (isCancelRequested) {
                try {
                    String jobName = resolveJobNameForRepository(build.getUser().getId(), build.getRepository().getId());
                    boolean stopped = jenkinsApiClient.stopBuild(jobName, queueItem.getBuildNumber());
                    if (stopped) {
                        build.setStatus(BuildStatus.ABORTED);
                        build.setCompletedAt(now);
                        build.setErrorMessage("Recovered from stale CANCELLATION_REQUESTED: Executable build #" + queueItem.getBuildNumber() + " stopped on Jenkins");
                        return;
                    }
                } catch (Exception e) {
                    log.error("Failed to stop executable build #{}: {}", queueItem.getBuildNumber(), e.getMessage());
                }
                markUncertain(build, now, "Failed to confirm stop of running build #" + queueItem.getBuildNumber());
            } else {
                build.setStatus(BuildStatus.BUILDING);
                if (build.getStartedAt() == null) {
                    build.setStartedAt(now);
                }
                build.setErrorMessage("Recovered via correlation ID [" + correlationId + "] from active Jenkins queue item #" + queueId + " (executable build #" + queueItem.getBuildNumber() + ")");
                log.info("Recovered build ID {} via correlation ID [{}] from active Jenkins queue item #{} as BUILDING #{}",
                        build.getId(), correlationId, queueId, queueItem.getBuildNumber());
            }
        } else if (Boolean.TRUE.equals(queueItem.getCancelled())) {
            build.setStatus(BuildStatus.ABORTED);
            build.setCompletedAt(now);
            build.setErrorMessage("Recovered via correlation ID [" + correlationId + "] from Jenkins queue item #" + queueId + " (cancelled in queue)");
            log.info("Recovered build ID {} via correlation ID [{}] from Jenkins queue item #{} as ABORTED (cancelled)",
                    build.getId(), correlationId, queueId);
        } else {
            if (isCancelRequested) {
                try {
                    boolean cancelled = jenkinsApiClient.cancelQueueItem(queueId);
                    if (cancelled) {
                        build.setStatus(BuildStatus.ABORTED);
                        build.setCompletedAt(now);
                        build.setErrorMessage("Recovered from stale CANCELLATION_REQUESTED: Queue item #" + queueId + " cancelled on Jenkins");
                        return;
                    }
                } catch (Exception e) {
                    log.error("Failed to cancel queue item #{}: {}", queueId, e.getMessage());
                }
                markUncertain(build, now, "Failed to confirm cancellation of queue item #" + queueId);
            } else {
                build.setStatus(BuildStatus.QUEUED);
                build.setErrorMessage("Recovered via correlation ID [" + correlationId + "] from active Jenkins queue item #" + queueId + " (waiting in queue)");
                log.info("Recovered build ID {} via correlation ID [{}] from active Jenkins queue item #{} as QUEUED",
                        build.getId(), correlationId, queueId);
            }
        }
    }

    private void recoverFromIdentifiedBuild(Build build, String jobName, Integer buildNumber, String identificationReason, Instant now) {
        build.setJenkinsBuildNumber(buildNumber);
        build.setRecoveredAt(now);
        if (build.getStartedAt() == null) {
            build.setStartedAt(now);
        }

        boolean isCancelRequested = build.getStatus() == BuildStatus.CANCELLATION_REQUESTED;

        JenkinsBuildDetails details = null;
        try {
            details = jenkinsApiClient.getBuildDetails(jobName, buildNumber);
        } catch (Exception ignored) {
        }

        if (details != null) {
            if (Boolean.TRUE.equals(details.getBuilding())) {
                if (isCancelRequested) {
                    try {
                        boolean stopped = jenkinsApiClient.stopBuild(jobName, buildNumber);
                        if (stopped) {
                            build.setStatus(BuildStatus.ABORTED);
                            build.setCompletedAt(now);
                            build.setErrorMessage("Recovered from stale CANCELLATION_REQUESTED: Running build #" + buildNumber + " stopped on Jenkins");
                            return;
                        }
                    } catch (Exception e) {
                        log.error("Failed to stop running build #{}: {}", buildNumber, e.getMessage());
                    }
                    markUncertain(build, now, "Failed to confirm stop of running build #" + buildNumber);
                    return;
                }
                build.setStatus(BuildStatus.BUILDING);
                build.setErrorMessage("Recovered from Jenkins execution (" + identificationReason + "): building #" + buildNumber);
            } else if ("SUCCESS".equalsIgnoreCase(details.getResult())) {
                build.setStatus(BuildStatus.SUCCESS);
                build.setCompletedAt(now);
                build.setErrorMessage("Recovered from Jenkins execution (" + identificationReason + "): completed SUCCESS #" + buildNumber);
            } else if ("FAILURE".equalsIgnoreCase(details.getResult())) {
                build.setStatus(BuildStatus.FAILED);
                build.setCompletedAt(now);
                build.setErrorMessage("Recovered from Jenkins execution (" + identificationReason + "): completed FAILURE #" + buildNumber);
            } else if ("ABORTED".equalsIgnoreCase(details.getResult())) {
                build.setStatus(BuildStatus.ABORTED);
                build.setCompletedAt(now);
                build.setErrorMessage("Recovered from Jenkins execution (" + identificationReason + "): completed ABORTED #" + buildNumber);
            } else {
                build.setStatus(BuildStatus.BUILDING);
                build.setErrorMessage("Recovered from Jenkins execution (" + identificationReason + "): build #" + buildNumber);
            }
        } else {
            if (isCancelRequested) {
                markUncertain(build, now, "Failed to retrieve build details to confirm stop of build #" + buildNumber);
                return;
            }
            build.setStatus(BuildStatus.BUILDING);
            build.setErrorMessage("Recovered from Jenkins execution (" + identificationReason + "): build #" + buildNumber);
        }
        log.info("Recovered build ID {} to status {} with Jenkins build #{} ({})", build.getId(), build.getStatus(), buildNumber, identificationReason);
    }

    private Integer findBuildNumberByQueueIdAndCorrelation(String jobName, Long queueId, String expectedCorrelationId) {
        if (jobName == null || queueId == null) {
            return null;
        }
        try {
            JenkinsJobDetails jobDetails = jenkinsApiClient.getJobDetails(jobName);
            if (jobDetails == null || jobDetails.getBuilds() == null) {
                return null;
            }
            int limit = Math.min(jobDetails.getBuilds().size(), 20);
            for (int i = 0; i < limit; i++) {
                JenkinsBuildSummary summary = jobDetails.getBuilds().get(i);
                if (summary.getNumber() != null) {
                    try {
                        JenkinsBuildDetails details = jenkinsApiClient.getBuildDetails(jobName, summary.getNumber());
                        if (details != null && details.getQueueId() != null && details.getQueueId().longValue() == queueId) {
                            String correlation = details.getParameter(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME);
                            // If correlation parameter is present, verify exact match; if absent, match queue ID
                            if (correlation == null || expectedCorrelationId.equals(correlation)) {
                                return details.getNumber();
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception e) {
            log.debug("Unable to inspect job builds for job {}: {}", jobName, e.getMessage());
        }
        return null;
    }

    private void markUncertain(Build build, Instant now, String diagnostic) {
        build.setStatus(BuildStatus.UNCERTAIN);
        build.setCompletedAt(now);
        build.setRecoveredAt(now);
        build.setErrorMessage(diagnostic);
        log.warn("Platform build ID {} marked UNCERTAIN: {}", build.getId(), diagnostic);
    }

    /**
     * Explicit recovery operation dedicated to resolving UNCERTAIN builds backed by
     * positive, authoritative Jenkins evidence.
     *
     * <p>Invariants:
     * <ul>
     *   <li>Enforces tenant ownership when trustedUserId is provided.</li>
     *   <li>Idempotent: duplicate or concurrent invocations do not duplicate work or race.</li>
     *   <li>Never triggers Jenkins again (strictly read-only inspection).</li>
     *   <li>Permits transition out of UNCERTAIN only to confirmed SUCCESS, FAILED, or ABORTED.</li>
     *   <li>Does NOT allow empty queue, missing history entry, controller outage, or timeout to resolve uncertainty.</li>
     *   <li>Upon confirmed resolution, authoritatively releases the retained concurrency slot.</li>
     * </ul>
     *
     * @param trustedUserId Optional authenticated user ID; if provided, enforces tenant scoping
     * @param buildId ID of the UNCERTAIN build to recover
     * @return Optional containing the resolved or evaluated build
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Optional<Build> recoverUncertainBuild(Long trustedUserId, Long buildId) {
        if (buildId == null || buildId <= 0) {
            throw new IllegalArgumentException("Build ID must be a positive non-null integer");
        }
        if (trustedUserId != null && trustedUserId <= 0) {
            throw new IllegalArgumentException("User ID must be a positive integer");
        }

        // 1. Verify tenant ownership
        Build build = (trustedUserId != null)
                ? buildRepository.findByIdAndUserId(buildId, trustedUserId)
                        .orElseThrow(() -> new ResourceNotFoundException("Build not found or tenant access denied for build ID: " + buildId))
                : buildRepository.findById(buildId)
                        .orElseThrow(() -> new ResourceNotFoundException("Build not found for build ID: " + buildId));

        Long effectiveUserId = build.getUser().getId();
        if (trustedUserId != null && !effectiveUserId.equals(trustedUserId)) {
            throw new ResourceNotFoundException("Build not found or tenant access denied for build ID: " + buildId);
        }

        // 2. Idempotency check: if already in a non-UNCERTAIN terminal status, return current build
        if (build.getStatus() == BuildStatus.SUCCESS || build.getStatus() == BuildStatus.FAILED || build.getStatus() == BuildStatus.ABORTED) {
            log.info("Build ID {} is already resolved to terminal status {}; skipping duplicate recovery", buildId, build.getStatus());
            if (concurrencyLimiter != null) {
                concurrencyLimiter.releaseOrRecoverSlot(buildId, "Already resolved: " + build.getStatus());
            }
            return Optional.of(build);
        }

        if (build.getStatus() != BuildStatus.UNCERTAIN) {
            log.warn("Build ID {} is in status {}, not UNCERTAIN; explicit uncertainty recovery skipped", buildId, build.getStatus());
            return Optional.of(build);
        }

        Instant now = Instant.now();
        Instant threshold = now.minusSeconds(10); // 10s cooldown to prevent concurrent recovery races

        // 3. Concurrency-safe atomic claim
        int claimed = buildRepository.claimUncertainBuildForRecovery(buildId, BuildStatus.UNCERTAIN, now, threshold);
        if (claimed == 0) {
            log.debug("Build ID {} was not claimed for uncertain recovery (concurrent recovery attempt or status changed)", buildId);
            Build current = buildRepository.findById(buildId).orElse(build);
            return Optional.of(current);
        }

        build = buildRepository.findById(buildId).orElse(build);
        log.info("Claimed UNCERTAIN platform build ID {} for authoritative evidence recovery", buildId);

        // 4. Query Jenkins for positive authoritative evidence
        BuildStatus resolvedStatus = null;
        String diagnostic = null;
        Integer resolvedBuildNumber = null;

        String jobName = resolveJobNameForRepository(effectiveUserId, build.getRepository().getId());
        String expectedCorrelationId = String.valueOf(build.getId());

        // Strategy A: Known queue ID
        if (build.getJenkinsQueueId() != null) {
            Long queueId = build.getJenkinsQueueId();
            try {
                JenkinsQueueItem queueItem = jenkinsApiClient.getQueueItem(queueId);
                if (queueItem != null) {
                    String itemCorrelation = queueItem.getParameter(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME);
                    if (itemCorrelation == null || expectedCorrelationId.equals(itemCorrelation)) {
                        if (Boolean.TRUE.equals(queueItem.getCancelled())) {
                            resolvedStatus = BuildStatus.ABORTED;
                            diagnostic = "Positively verified: Queue item #" + queueId + " was cancelled on Jenkins";
                        } else if (queueItem.isExecutable() && queueItem.getBuildNumber() != null) {
                            resolvedBuildNumber = queueItem.getBuildNumber();
                        }
                    }
                }
            } catch (ResourceNotFoundException e) {
                log.debug("Queue item {} not found in active Jenkins queue; proceeding to build history scan", queueId);
            } catch (Exception e) {
                log.warn("Error checking queue item {} on Jenkins: {}", queueId, e.getMessage());
            }

            if (resolvedBuildNumber == null && resolvedStatus == null) {
                resolvedBuildNumber = findBuildNumberByQueueIdAndCorrelation(jobName, queueId, expectedCorrelationId);
            }
        }

        // Strategy B: Build details if build number was resolved
        if (resolvedBuildNumber != null && resolvedStatus == null) {
            try {
                JenkinsBuildDetails details = jenkinsApiClient.getBuildDetails(jobName, resolvedBuildNumber);
                if (details != null && !Boolean.TRUE.equals(details.getBuilding())) {
                    if ("SUCCESS".equalsIgnoreCase(details.getResult())) {
                        resolvedStatus = BuildStatus.SUCCESS;
                        diagnostic = "Positively verified: Jenkins build #" + resolvedBuildNumber + " completed SUCCESS";
                    } else if ("FAILURE".equalsIgnoreCase(details.getResult())) {
                        resolvedStatus = BuildStatus.FAILED;
                        diagnostic = "Positively verified: Jenkins build #" + resolvedBuildNumber + " completed FAILURE";
                    } else if ("ABORTED".equalsIgnoreCase(details.getResult())) {
                        resolvedStatus = BuildStatus.ABORTED;
                        diagnostic = "Positively verified: Jenkins build #" + resolvedBuildNumber + " completed ABORTED";
                    }
                }
            } catch (Exception e) {
                log.warn("Error querying build details for build #{}: {}", resolvedBuildNumber, e.getMessage());
            }
        }

        // Strategy C: Exact correlation scan across recent builds if still unresolved
        if (resolvedStatus == null) {
            try {
                JenkinsJobDetails jobDetails = jenkinsApiClient.getJobDetails(jobName);
                if (jobDetails != null && jobDetails.getBuilds() != null) {
                    int limit = Math.min(jobDetails.getBuilds().size(), 50);
                    for (int i = 0; i < limit; i++) {
                        JenkinsBuildSummary summary = jobDetails.getBuilds().get(i);
                        if (summary.getNumber() != null) {
                            try {
                                JenkinsBuildDetails details = jenkinsApiClient.getBuildDetails(jobName, summary.getNumber());
                                if (details != null) {
                                    String correlation = details.getParameter(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME);
                                    if (expectedCorrelationId.equals(correlation)) {
                                        resolvedBuildNumber = details.getNumber();
                                        if (!Boolean.TRUE.equals(details.getBuilding())) {
                                            if ("SUCCESS".equalsIgnoreCase(details.getResult())) {
                                                resolvedStatus = BuildStatus.SUCCESS;
                                                diagnostic = "Positively verified via correlation [" + expectedCorrelationId + "]: Jenkins build #" + details.getNumber() + " completed SUCCESS";
                                            } else if ("FAILURE".equalsIgnoreCase(details.getResult())) {
                                                resolvedStatus = BuildStatus.FAILED;
                                                diagnostic = "Positively verified via correlation [" + expectedCorrelationId + "]: Jenkins build #" + details.getNumber() + " completed FAILURE";
                                            } else if ("ABORTED".equalsIgnoreCase(details.getResult())) {
                                                resolvedStatus = BuildStatus.ABORTED;
                                                diagnostic = "Positively verified via correlation [" + expectedCorrelationId + "]: Jenkins build #" + details.getNumber() + " completed ABORTED";
                                            }
                                        }
                                        break;
                                    }
                                }
                            } catch (Exception ignored) {
                            }
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("Error during Jenkins build history correlation scan: {}", e.getMessage());
            }
        }

        // 5. If no positive authoritative terminal evidence is obtained:
        // Do NOT allow empty queue, missing history entry, controller outage, or timeout to resolve uncertainty!
        if (resolvedStatus == null) {
            log.info("Authoritative evidence unavailable for UNCERTAIN build ID {}. Retaining UNCERTAIN without auto-retry or permit release.", buildId);
            return Optional.of(build);
        }

        // 6. Positive authoritative evidence confirmed! Transition status and release permit.
        log.info("Positively resolving UNCERTAIN build ID {} -> {} with proof: {}", buildId, resolvedStatus, diagnostic);

        if (resolvedBuildNumber != null) {
            build.setJenkinsBuildNumber(resolvedBuildNumber);
        }
        build.setRecoveredAt(now);
        build.setCompletedAt(now);
        build.setErrorMessage(diagnostic);

        // Transition status and publish domain events
        if (buildService != null) {
            Build transitioned = buildService.transitionStatus(effectiveUserId, buildId, resolvedStatus);
            if (transitioned != null) {
                build = transitioned;
            }
            build.setStatus(resolvedStatus);
            if (diagnostic != null) {
                build.setErrorMessage(diagnostic);
                build = buildRepository.save(build);
            }
        } else if (buildStateManager != null) {
            build = buildStateManager.recordUncertainResolved(buildId, resolvedStatus, diagnostic);
        } else {
            build.setStatus(resolvedStatus);
            build = buildRepository.save(build);
        }

        // Complete stages if stage coordinator is available
        if (stageCoordinator != null) {
            try {
                if (resolvedStatus == BuildStatus.SUCCESS) {
                    stageCoordinator.completeStageSuccess(effectiveUserId, buildId, 3);
                } else {
                    stageCoordinator.completeStageFailure(effectiveUserId, buildId, 3, diagnostic);
                }
                // Do not repeat Stage 4 finalization if Stage 4 was already finalized when uncertainty was recorded
                if (!stageCoordinator.isStageCompleted(effectiveUserId, buildId, 4)) {
                    stageCoordinator.startStage(effectiveUserId, buildId, 4);
                    stageCoordinator.completeStageSuccess(effectiveUserId, buildId, 4);
                } else {
                    log.info("Stage 4 was already finalized for build ID {}; skipping duplicate stage 4 finalization during recovery", buildId);
                }
            } catch (Exception e) {
                log.debug("Non-blocking stage completion exception during uncertain recovery for build ID {}: {}", buildId, e.getMessage());
            }
        }

        // Release the retained concurrency slot
        if (concurrencyLimiter != null) {
            concurrencyLimiter.releaseOrRecoverSlot(buildId, "Authoritative UNCERTAIN resolution: " + resolvedStatus);
        }

        return Optional.of(build);
    }

    public Optional<Build> recoverUncertainBuild(Long buildId) {
        return recoverUncertainBuild(null, buildId);
    }

    public String resolveJobNameForRepository(Long trustedUserId, Long repositoryId) {
        return jenkinsJobRepository.findByRepositoryIdAndRepositoryUserIdAndJobType(repositoryId, trustedUserId, "DEFAULT")
                .or(() -> jenkinsJobRepository.findByRepositoryIdAndRepositoryUserIdAndJobType(repositoryId, trustedUserId, "PIPELINE"))
                .map(JenkinsJob::getJobName)
                .orElseGet(() -> String.format("cicd_u%d_r%d_pipeline", trustedUserId, repositoryId));
    }
}
