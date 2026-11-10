package com.platform.cicd.docker.workspace;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.docker.builder.DockerWorkspaceManager;
import com.platform.cicd.jenkins.*;
import jakarta.annotation.Nullable;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.EnumSet;
import java.util.Optional;
import java.util.Set;

/**
 * Startup listener that performs safe, defensive cleanup of orphaned temporary workspaces
 * resulting from unexpected platform crashes or restarts.
 *
 * <p>Preservation Guarantees:
 * <ul>
 *   <li>Never deletes workspaces belonging to active builds (PENDING, TRIGGERING, QUEUED, BUILDING).</li>
 *   <li>Never deletes workspaces eligible for stale-trigger recovery by JenkinsRecoveryService.</li>
 *   <li>Never automatically deletes workspaces for UNCERTAIN builds without positively establishing
 *       that the corresponding Jenkins execution is no longer active or recoverable.</li>
 *   <li>Verifies that ABORTED builds have actually stopped before deleting their workspaces.</li>
 *   <li>Preserves workspaces whenever Jenkins execution status cannot be determined.</li>
 *   <li>Purges workspaces in verified terminal states (SUCCESS, FAILED, confirmed stopped ABORTED,
 *       or positively verified inactive UNCERTAIN) and orphaned directories exceeding the safety grace period.</li>
 *   <li>Guarantees idempotent and safe execution across application restarts.</li>
 * </ul>
 */
@Component
@Slf4j
public class WorkspaceStartupCleanupListener {

    private static final Set<BuildStatus> ACTIVE_STATUSES = EnumSet.of(
            BuildStatus.PENDING,
            BuildStatus.TRIGGERING,
            BuildStatus.QUEUED,
            BuildStatus.BUILDING
    );

    private static final Duration ORPHAN_GRACE_PERIOD = Duration.ofHours(2);

    private final DockerWorkspaceManager workspaceManager;
    private final BuildRepository buildRepository;
    private final JenkinsApiClient jenkinsApiClient;
    private final JenkinsRecoveryService jenkinsRecoveryService;

    @Autowired
    public WorkspaceStartupCleanupListener(
            DockerWorkspaceManager workspaceManager,
            @Nullable @Autowired(required = false) BuildRepository buildRepository,
            @Nullable @Autowired(required = false) JenkinsApiClient jenkinsApiClient,
            @Nullable @Autowired(required = false) JenkinsRecoveryService jenkinsRecoveryService) {
        this.workspaceManager = workspaceManager;
        this.buildRepository = buildRepository;
        this.jenkinsApiClient = jenkinsApiClient;
        this.jenkinsRecoveryService = jenkinsRecoveryService;
    }

    public WorkspaceStartupCleanupListener(
            DockerWorkspaceManager workspaceManager,
            @Nullable BuildRepository buildRepository) {
        this(workspaceManager, buildRepository, null, null);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        try {
            Path basePath = workspaceManager.getCanonicalBasePath();
            if (!Files.exists(basePath, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }

            Path usersDir = basePath.resolve("users").normalize();
            if (!Files.exists(usersDir, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }

            int purgedCount = 0;
            int preservedCount = 0;

            try (DirectoryStream<Path> userStreams = Files.newDirectoryStream(usersDir)) {
                for (Path userPath : userStreams) {
                    if (Files.isDirectory(userPath, LinkOption.NOFOLLOW_LINKS)) {
                        Path reposDir = userPath.resolve("repos");
                        if (Files.exists(reposDir, LinkOption.NOFOLLOW_LINKS)) {
                            try (DirectoryStream<Path> repoStreams = Files.newDirectoryStream(reposDir)) {
                                for (Path repoPath : repoStreams) {
                                    Path buildsDir = repoPath.resolve("builds");
                                    if (Files.exists(buildsDir, LinkOption.NOFOLLOW_LINKS)) {
                                        try (DirectoryStream<Path> buildStreams = Files.newDirectoryStream(buildsDir)) {
                                            for (Path buildPath : buildStreams) {
                                                try {
                                                    Long userId = Long.parseLong(userPath.getFileName().toString());
                                                    Long repoId = Long.parseLong(repoPath.getFileName().toString());
                                                    Long buildId = Long.parseLong(buildPath.getFileName().toString());

                                                    if (shouldPreserveWorkspace(buildId, buildPath)) {
                                                        preservedCount++;
                                                    } else {
                                                        workspaceManager.cleanWorkspace(userId, repoId, buildId);
                                                        purgedCount++;
                                                    }
                                                } catch (NumberFormatException ignored) {
                                                    // Non-standard directory name
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (purgedCount > 0 || preservedCount > 0) {
                log.info("Startup workspace audit: Purged {} terminal/orphaned workspaces; preserved {} active/recoverable workspaces",
                        purgedCount, preservedCount);
            }
        } catch (IOException e) {
            log.warn("Non-fatal error during startup workspace cleanup: {}", e.getMessage());
        }
    }

    /**
     * Evaluates whether a workspace directory should be preserved because its build is active,
     * in-progress, in an uncertain/aborted state requiring verification, or eligible for restart recovery.
     */
    public boolean shouldPreserveWorkspace(Long buildId, Path buildPath) {
        if (buildRepository != null) {
            Optional<Build> buildOpt = buildRepository.findById(buildId);
            if (buildOpt.isPresent()) {
                Build build = buildOpt.get();
                BuildStatus status = build.getStatus();

                // 1. Active and in-progress builds are strictly preserved
                if (ACTIVE_STATUSES.contains(status)) {
                    log.info("Startup cleanup: Preserving active build workspace for build ID {} (status: {})", buildId, status);
                    return true;
                }

                // 2. ABORTED builds: must verify that the build has actually stopped before deleting
                if (status == BuildStatus.ABORTED) {
                    boolean stopped = isAbortedBuildConfirmedStopped(build);
                    if (!stopped) {
                        log.info("Startup cleanup: Preserving ABORTED build workspace for build ID {} (not confirmed stopped)", buildId);
                        return true;
                    }
                    return false;
                }

                // 3. UNCERTAIN builds: never delete without positively establishing that Jenkins execution is no longer active
                if (status == BuildStatus.UNCERTAIN) {
                    boolean inactive = isUncertainBuildConfirmedInactive(build);
                    if (!inactive) {
                        log.info("Startup cleanup: Preserving UNCERTAIN build workspace for build ID {} (not positively established inactive)", buildId);
                        return true;
                    }
                    return false;
                }

                // 4. Verified terminal states: safe to clean
                if (status == BuildStatus.SUCCESS || status == BuildStatus.FAILED) {
                    return false;
                }

                // Any unexpected status: preserve by default
                log.warn("Startup cleanup: Unknown build status {} for build ID {}. Preserving workspace.", status, buildId);
                return true;
            }
        }

        // If build record is missing from database, check if directory is recent (grace period)
        try {
            Instant lastModified = Files.getLastModifiedTime(buildPath, LinkOption.NOFOLLOW_LINKS).toInstant();
            if (Duration.between(lastModified, Instant.now()).compareTo(ORPHAN_GRACE_PERIOD) < 0) {
                log.debug("Startup cleanup: Preserving recent workspace within grace period for build ID {} at {}", buildId, buildPath);
                return true;
            }
        } catch (IOException ignored) {
        }

        return false;
    }

    /**
     * Positively verifies whether an ABORTED build has actually stopped in Jenkins.
     * Returns true if execution is confirmed stopped, false if still active, ambiguous, or cannot be determined.
     */
    public boolean isAbortedBuildConfirmedStopped(Build build) {
        if (jenkinsApiClient == null || jenkinsRecoveryService == null) {
            log.warn("JenkinsApiClient or JenkinsRecoveryService unavailable; cannot determine if ABORTED build ID {} has stopped. Preserving workspace.", build.getId());
            return false; // Preserve whenever status cannot be determined
        }

        Long userId = build.getUser() != null ? build.getUser().getId() : null;
        Long repoId = build.getRepository() != null ? build.getRepository().getId() : null;
        if (userId == null || repoId == null) {
            log.warn("Build ID {} missing user or repository reference; cannot verify Jenkins execution. Preserving workspace.", build.getId());
            return false;
        }

        String jobName = jenkinsRecoveryService.resolveJobNameForRepository(userId, repoId);
        String correlationId = String.valueOf(build.getId());

        try {
            // Check if build has an assigned build number
            if (build.getJenkinsBuildNumber() != null) {
                JenkinsBuildDetails details = jenkinsApiClient.getBuildDetails(jobName, build.getJenkinsBuildNumber());
                if (details == null || details.getBuilding() == null) {
                    log.warn("Incomplete or null build details for ABORTED build #{}. Preserving workspace.", build.getJenkinsBuildNumber());
                    return false; // Incomplete response -> preserve
                }
                if (Boolean.TRUE.equals(details.getBuilding())) {
                    log.info("ABORTED build ID {} is still marked building=true in Jenkins build #{}. Preserving workspace.",
                            build.getId(), build.getJenkinsBuildNumber());
                    return false; // Still active
                }
                // Require positive terminal result
                if (details.getResult() == null) {
                    log.warn("Jenkins build details has null result status for build #{}. Incomplete response; preserving workspace.", build.getJenkinsBuildNumber());
                    return false;
                }
                String buildCorr = details.getParameter(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME);
                if (buildCorr != null && !correlationId.equals(buildCorr)) {
                    log.warn("Jenkins build #{} correlation ID mismatch (expected {}, found {}). Inconsistent response; preserving workspace.",
                            build.getJenkinsBuildNumber(), correlationId, buildCorr);
                    return false; // Inconsistent response -> preserve
                }
                return true;
            }

            // Check if still in active queue
            if (build.getJenkinsQueueId() != null) {
                try {
                    JenkinsQueueItem queueItem = jenkinsApiClient.getQueueItem(build.getJenkinsQueueId());
                    if (queueItem != null && !Boolean.TRUE.equals(queueItem.getCancelled())) {
                        log.info("ABORTED build ID {} is still present in Jenkins queue #{}. Preserving workspace.",
                                build.getId(), build.getJenkinsQueueId());
                        return false; // Still in queue
                    }
                } catch (ResourceNotFoundException ignored) {
                    // Left queue, proceed to build history
                }
            }

            // Inspect active queue for ambiguous items or correlation matches
            JenkinsQueueInfo queueInfo = jenkinsApiClient.getQueue();
            if (queueInfo == null || queueInfo.getItems() == null) {
                log.warn("Jenkins queue response is null or incomplete for ABORTED build ID {}. Preserving workspace.", build.getId());
                return false;
            }
            for (JenkinsQueueItem item : queueInfo.getItems()) {
                if (item.getTask() != null && jobName.equals(item.getTask().getName())) {
                    String itemCorr = item.getParameter(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME);
                    // If queue item belongs to this job and correlation matches or is missing (ambiguous), preserve
                    if (itemCorr == null || correlationId.equals(itemCorr)) {
                        log.info("ABORTED build ID {} matches active or ambiguous queue item #{}. Preserving workspace.",
                                build.getId(), item.getId());
                        return false;
                    }
                }
            }

            // Inspect recent builds for correlation match or ambiguous active builds
            JenkinsJobDetails jobDetails = jenkinsApiClient.getJobDetails(jobName);
            if (jobDetails == null || jobDetails.getBuilds() == null) {
                log.warn("Jenkins job details response is null or incomplete for {}. Preserving workspace.", jobName);
                return false;
            }

            int limit = Math.min(jobDetails.getBuilds().size(), 10);
            for (int i = 0; i < limit; i++) {
                JenkinsBuildSummary summary = jobDetails.getBuilds().get(i);
                if (summary.getNumber() != null) {
                    try {
                        JenkinsBuildDetails details = jenkinsApiClient.getBuildDetails(jobName, summary.getNumber());
                        if (details == null || details.getBuilding() == null) {
                            log.warn("Incomplete build details for build #{} during ABORTED audit. Preserving workspace.", summary.getNumber());
                            return false;
                        }
                        String buildCorr = details.getParameter(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME);
                        if (Boolean.TRUE.equals(details.getBuilding())) {
                            // If a build is actively running and correlation ID matches or is missing (ambiguous), preserve
                            if (buildCorr == null || correlationId.equals(buildCorr)) {
                                log.info("ABORTED build ID {} matches active or ambiguous running Jenkins build #{}. Preserving workspace.",
                                        build.getId(), details.getNumber());
                                return false; // Still running or ambiguous
                            }
                        } else if (correlationId.equals(buildCorr)) {
                            if (details.getResult() == null) {
                                return false; // Missing result
                            }
                            return true; // Found matching build and it is positively stopped
                        }
                    } catch (Exception ignored) {
                        return false; // Error reading build details -> preserve
                    }
                }
            }

            // Queue and build history checked without active execution
            return true;
        } catch (ResourceNotFoundException e) {
            // Job does not exist on Jenkins controller; cannot be executing
            return true;
        } catch (Exception e) {
            log.warn("Failed to contact Jenkins for ABORTED build ID {}: {}. Preserving workspace.", build.getId(), e.getMessage());
            return false; // Status cannot be determined -> preserve
        }
    }

    /**
     * Positively establishes whether Jenkins execution is no longer active or recoverable for an UNCERTAIN build.
     * Returns true if execution is positively confirmed inactive/non-recoverable, false if still active, ambiguous, or cannot be determined.
     */
    public boolean isUncertainBuildConfirmedInactive(Build build) {
        if (jenkinsApiClient == null || jenkinsRecoveryService == null) {
            log.warn("JenkinsApiClient or JenkinsRecoveryService unavailable; cannot determine if UNCERTAIN build ID {} is inactive. Preserving workspace.", build.getId());
            return false; // Preserve whenever status cannot be determined
        }

        Long userId = build.getUser() != null ? build.getUser().getId() : null;
        Long repoId = build.getRepository() != null ? build.getRepository().getId() : null;
        if (userId == null || repoId == null) {
            log.warn("Build ID {} missing user or repository reference; cannot verify Jenkins execution. Preserving workspace.", build.getId());
            return false;
        }

        String jobName = jenkinsRecoveryService.resolveJobNameForRepository(userId, repoId);
        String correlationId = String.valueOf(build.getId());

        try {
            // 1. If assigned build number exists, check whether it is running
            if (build.getJenkinsBuildNumber() != null) {
                JenkinsBuildDetails details = jenkinsApiClient.getBuildDetails(jobName, build.getJenkinsBuildNumber());
                if (details == null || details.getBuilding() == null) {
                    log.warn("Incomplete or null build details for UNCERTAIN build #{}. Preserving workspace.", build.getJenkinsBuildNumber());
                    return false;
                }
                if (Boolean.TRUE.equals(details.getBuilding())) {
                    log.info("UNCERTAIN build ID {} is actively building in Jenkins build #{}. Preserving workspace.",
                            build.getId(), build.getJenkinsBuildNumber());
                    return false;
                }
                if (details.getResult() == null) {
                    log.warn("Jenkins build details has null result status for UNCERTAIN build #{}. Incomplete response; preserving workspace.", build.getJenkinsBuildNumber());
                    return false;
                }
                String buildCorr = details.getParameter(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME);
                if (buildCorr != null && !correlationId.equals(buildCorr)) {
                    log.warn("Jenkins build #{} correlation ID mismatch. Inconsistent response; preserving workspace.", build.getJenkinsBuildNumber());
                    return false;
                }
                return true;
            }

            // 2. Check active queue: verify queue information is complete and no item matches or is ambiguous
            JenkinsQueueInfo queueInfo = jenkinsApiClient.getQueue();
            if (queueInfo == null || queueInfo.getItems() == null) {
                log.warn("Jenkins queue response is null or incomplete for UNCERTAIN build ID {}. Preserving workspace.", build.getId());
                return false;
            }
            for (JenkinsQueueItem item : queueInfo.getItems()) {
                if (item.getTask() != null && jobName.equals(item.getTask().getName())) {
                    String itemCorr = item.getParameter(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME);
                    // If queue item belongs to this job and correlation matches or is missing (ambiguous), preserve
                    if (itemCorr == null || correlationId.equals(itemCorr)) {
                        log.info("UNCERTAIN build ID {} matches active or ambiguous queue item #{}. Preserving workspace.",
                                build.getId(), item.getId());
                        return false;
                    }
                }
            }

            // 3. Check recent builds for correlation match or ambiguous active builds
            JenkinsJobDetails jobDetails = jenkinsApiClient.getJobDetails(jobName);
            if (jobDetails == null || jobDetails.getBuilds() == null) {
                log.warn("Jenkins job details response is null or incomplete for {}. Preserving workspace.", jobName);
                return false;
            }

            int limit = Math.min(jobDetails.getBuilds().size(), 10);
            for (int i = 0; i < limit; i++) {
                JenkinsBuildSummary summary = jobDetails.getBuilds().get(i);
                if (summary.getNumber() != null) {
                    try {
                        JenkinsBuildDetails details = jenkinsApiClient.getBuildDetails(jobName, summary.getNumber());
                        if (details == null || details.getBuilding() == null) {
                            log.warn("Incomplete build details for build #{} during UNCERTAIN audit. Preserving workspace.", summary.getNumber());
                            return false;
                        }
                        String buildCorr = details.getParameter(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME);
                        if (Boolean.TRUE.equals(details.getBuilding())) {
                            // If a build is actively running and correlation ID matches or is missing (ambiguous), preserve
                            if (buildCorr == null || correlationId.equals(buildCorr)) {
                                log.info("UNCERTAIN build ID {} matches active or ambiguous running Jenkins build #{}. Preserving workspace.",
                                        build.getId(), details.getNumber());
                                return false; // Still active or ambiguous
                            }
                        } else if (correlationId.equals(buildCorr)) {
                            if (details.getResult() == null) {
                                return false; // Missing result
                            }
                            return true; // Found matching build and it is positively stopped
                        }
                    } catch (Exception ignored) {
                        return false; // Error reading build details -> preserve
                    }
                }
            }

            // 4. Positive evidence requirement:
            // Queue was successfully inspected and is empty of our job's items,
            // and all recent builds on the job were inspected and NONE are running or ambiguous.
            return true;
        } catch (ResourceNotFoundException e) {
            // Job does not exist on Jenkins controller; cannot be active or recoverable
            return true;
        } catch (Exception e) {
            log.warn("Failed to contact Jenkins for UNCERTAIN build ID {}: {}. Preserving workspace.", build.getId(), e.getMessage());
            return false; // Status cannot be determined -> preserve
        }
    }
}
