package com.platform.cicd.jenkins;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.docker.resource.BuildAdmissionGate;
import com.platform.cicd.github.GithubRepositoryService;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.pipeline.PipelineRepository;
import com.platform.cicd.repository.Repository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Slf4j
public class JenkinsService {

    private static final Pattern JOB_NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9_-]{1,128}$");

    private final JenkinsApiClient jenkinsApiClient;
    private final BuildRepository buildRepository;
    private final JenkinsJobRepository jenkinsJobRepository;
    private final JenkinsRecoveryService jenkinsRecoveryService;
    private final JenkinsBuildStateManager jenkinsBuildStateManager;

    @Autowired(required = false)
    private BuildAdmissionGate admissionGate;

    @Autowired(required = false)
    private PipelineRepository pipelineRepository;

    @Autowired(required = false)
    private JenkinsConfiguration jenkinsConfiguration;

    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private GithubRepositoryService githubRepositoryService;

    public void setAdmissionGate(BuildAdmissionGate admissionGate) {
        this.admissionGate = admissionGate;
    }

    public void setPipelineRepository(PipelineRepository pipelineRepository) {
        this.pipelineRepository = pipelineRepository;
    }

    public void setJenkinsConfiguration(JenkinsConfiguration jenkinsConfiguration) {
        this.jenkinsConfiguration = jenkinsConfiguration;
    }

    public void setGithubRepositoryService(GithubRepositoryService githubRepositoryService) {
        this.githubRepositoryService = githubRepositoryService;
    }

    /**
     * Verifies connectivity to the configured Jenkins controller.
     */
    public JenkinsNodeInfo getExecutionEnvironment() {
        return jenkinsApiClient.detectExecutionEnvironment();
    }

    private boolean containsLinuxShellStep(String script) {
        if (script == null) return false;
        for (String line : script.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("//") || trimmed.startsWith("/*")) continue;
            if (trimmed.matches(".*\\bsh\\s*(['\"(]).*")) {
                return true;
            }
        }
        return false;
    }

    public boolean isConnected() {
        return jenkinsApiClient.checkHealth();
    }

    /**
     * Retrieves Jenkins controller metadata and status.
     */
    public JenkinsSystemInfo getSystemInfo() {
        return jenkinsApiClient.getSystemInfo();
    }

    /**
     * Checks if a specified job exists on the Jenkins controller.
     */
    public boolean jobExists(String jobName) {
        validateJobName(jobName);
        return jenkinsApiClient.jobExists(jobName.trim());
    }

    /**
     * Retrieves details for a specific Jenkins job.
     */
    public JenkinsJobDetails getJobDetails(String jobName) {
        validateJobName(jobName);
        return jenkinsApiClient.getJobDetails(jobName.trim());
    }

    /**
     * Retrieves details and status for a specific Jenkins build.
     */
    public JenkinsBuildDetails getBuildDetails(String jobName, int buildNumber) {
        validateJobName(jobName);
        if (buildNumber <= 0) {
            throw new IllegalArgumentException("Build number must be a positive integer");
        }
        return jenkinsApiClient.getBuildDetails(jobName.trim(), buildNumber);
    }

    /**
     * Retrieves console text output for a specific build.
     */
    public String getConsoleOutput(String jobName, int buildNumber) {
        validateJobName(jobName);
        if (buildNumber <= 0) {
            throw new IllegalArgumentException("Build number must be a positive integer");
        }
        return jenkinsApiClient.getConsoleOutput(jobName.trim(), buildNumber);
    }

    /**
     * Retrieves current build queue information.
     */
    public JenkinsQueueInfo getQueue() {
        return jenkinsApiClient.getQueue();
    }

    /**
     * Generates a deterministic, collision-free Jenkins job name for a platform user and repository.
     * Format: cicd_u{userId}_r{repoId}_{jobType}
     */
    public String generateJobName(Long userId, Long repositoryId, String jobType) {
        if (userId == null || userId <= 0) {
            throw new IllegalArgumentException("User ID must be a positive non-null integer");
        }
        if (repositoryId == null || repositoryId <= 0) {
            throw new IllegalArgumentException("Repository ID must be a positive non-null integer");
        }
        String type = (jobType == null || jobType.isBlank()) ? "pipeline" : jobType.trim().toLowerCase();
        if (!type.matches("^[a-z0-9_-]+$")) {
            throw new IllegalArgumentException("Job type may only contain alphanumeric characters, hyphens, and underscores");
        }
        String jobName = String.format("cicd_u%d_r%d_%s", userId, repositoryId, type);
        validateJobName(jobName);
        return jobName;
    }

    /**
     * Creates a Jenkins pipeline job for a linked repository using standard SCM configuration.
     * Returns the generated job name.
     */
    public String createPipelineJob(Long userId, Long repositoryId, String gitUrl, String branch, String jobType) {
        String jobName = generateJobName(userId, repositoryId, jobType);
        String jobXml = JenkinsPipelineXmlGenerator.generateScmPipelineXml(
                gitUrl,
                branch,
                "Jenkinsfile",
                String.format("Automated CI/CD Pipeline for User %d Repo %d", userId, repositoryId)
        );
        jenkinsApiClient.createJob(jobName, jobXml);
        log.info("Successfully created Jenkins pipeline job '{}' for user {} and repository {}", jobName, userId, repositoryId);
        return jobName;
    }

    /**
     * Creates a generic Jenkins job with provided XML configuration.
     */
    public void createJob(String jobName, String jobXml) {
        validateJobName(jobName);
        if (jobXml == null || jobXml.isBlank()) {
            throw new IllegalArgumentException("Job XML configuration cannot be null or blank");
        }
        jenkinsApiClient.createJob(jobName.trim(), jobXml);
    }

    /**
     * Retrieves configuration XML for an existing Jenkins job.
     */
    public String getJobConfigXml(String jobName) {
        validateJobName(jobName);
        return jenkinsApiClient.getJobConfigXml(jobName.trim());
    }

    /**
     * Updates an existing Jenkins job configuration with XML.
     */
    public void updateJobConfigXml(String jobName, String jobXml) {
        validateJobName(jobName);
        if (jobXml == null || jobXml.isBlank()) {
            throw new IllegalArgumentException("Job XML configuration cannot be null or blank");
        }
        jenkinsApiClient.updateJob(jobName.trim(), jobXml);
    }

    /**
     * Updates a pipeline job's repository and branch configuration.
     */
    public void updatePipelineJob(String jobName, String gitUrl, String branch) {
        validateJobName(jobName);
        String jobXml = JenkinsPipelineXmlGenerator.generatePipelineXml(gitUrl, branch);
        jenkinsApiClient.updateJob(jobName.trim(), jobXml);
        log.info("Successfully updated Jenkins pipeline job '{}'", jobName);
    }

    /**
     * Deletes a Jenkins job.
     */
    public void deleteJob(String jobName) {
        validateJobName(jobName);
        jenkinsApiClient.deleteJob(jobName.trim());
        log.info("Successfully deleted Jenkins job '{}'", jobName);
    }

    /**
     * Triggers execution of a specified Jenkins job.
     * Returns the validated queue item URL.
     */
    public String triggerJob(String jobName) {
        validateJobName(jobName);
        return jenkinsApiClient.triggerBuild(jobName.trim());
    }

    /**
     * Triggers execution of a specified Jenkins job with build parameters.
     * Returns the validated queue item URL.
     */
    public String triggerJobWithParameters(String jobName, Map<String, String> parameters) {
        validateJobName(jobName);
        return jenkinsApiClient.triggerBuildWithParameters(jobName.trim(), parameters);
    }

    /**
     * Retrieves queue item details by numeric queue ID.
     */
    public JenkinsQueueItem getQueueItem(Long queueId) {
        return jenkinsApiClient.getQueueItem(queueId);
    }

    /**
     * Retrieves queue item details by validated queue URL.
     */
    public JenkinsQueueItem getQueueItemByUrl(String queueUrl) {
        return jenkinsApiClient.getQueueItemByUrl(queueUrl);
    }

    /**
     * Retrieves the build number from a queue item once executable.
     */
    public Integer getBuildNumberFromQueue(Long queueId) {
        return jenkinsApiClient.getBuildNumberFromQueue(queueId);
    }

    /**
     * Retrieves the build number from a queue item URL once executable.
     */
    public Integer getBuildNumberFromQueueUrl(String queueUrl) {
        return jenkinsApiClient.getBuildNumberFromQueueUrl(queueUrl);
    }

    /**
     * Retrieves build parameters for a specific Jenkins build.
     */
    public Map<String, String> getBuildParameters(String jobName, int buildNumber) {
        validateJobName(jobName);
        if (buildNumber <= 0) {
            throw new IllegalArgumentException("Build number must be a positive integer");
        }
        return jenkinsApiClient.getBuildParameters(jobName.trim(), buildNumber);
    }

    /**
     * Retrieves build parameters for a specific Jenkins queue item.
     */
    public Map<String, String> getQueueItemParameters(Long queueId) {
        if (queueId == null || queueId <= 0) {
            throw new IllegalArgumentException("Queue ID must be a positive integer");
        }
        return jenkinsApiClient.getQueueItemParameters(queueId);
    }

    /**
     * Triggers a Jenkins build for an existing platform build record.
     * Enforces tenant isolation, verifies user ownership, performs atomic database-level claim,
     * resolves configured job, prevents duplicate triggers, triggers Jenkins, and stores queue reference.
     *
     * @param trustedUserId Authenticated platform user ID
     * @param buildId Platform build ID to trigger
     * @return Updated Build record with QUEUED status and dedicated queue fields
     */
    public Build triggerPlatformBuild(Long trustedUserId, Long buildId) {
        return triggerPlatformBuild(trustedUserId, buildId, null);
    }

    /**
     * Triggers a Jenkins build for an existing platform build record with optional parameters.
     * Implements concurrency-safe atomic claim before issuing any network requests to Jenkins.
     * Transaction boundaries:
     * - The atomic claim PENDING -> TRIGGERING commits in a short dedicated transaction.
     * - No DB transaction or lock is held during Jenkins network calls.
     * - The post-trigger update (QUEUED, UNCERTAIN, or FAILED) commits in a short dedicated transaction.
     *
     * @param trustedUserId Authenticated platform user ID
     * @param buildId Platform build ID to trigger
     * @param parameters Optional parameters to pass to Jenkins
     * @return Updated Build record with QUEUED status and dedicated queue fields
     */
    public Build triggerPlatformBuild(Long trustedUserId, Long buildId, Map<String, String> parameters) {
        if (trustedUserId == null || trustedUserId <= 0) {
            throw new IllegalArgumentException("Trusted user ID must be a positive non-null integer");
        }
        if (buildId == null || buildId <= 0) {
            throw new IllegalArgumentException("Build ID must be a positive non-null integer");
        }

        if (admissionGate != null) {
            admissionGate.checkAdmission("jenkins-build-" + buildId);
        }

        // 1. Concurrency-safe atomic database-level claim (commits immediately in short transaction)
        Build build = jenkinsBuildStateManager.claimBuildForTrigger(trustedUserId, buildId);

        Repository repository = build.getRepository();
        Long repositoryId = repository.getId();

        // 2. Resolve configured Jenkins job
        String jobName = resolveJobNameForRepository(trustedUserId, repositoryId);
        Pipeline pipeline = resolvePipelineForBuild(build, trustedUserId, repositoryId);

        // 3. Ensure the Jenkins job exists and is configured for this repository/pipeline
        try {
            ensurePipelineJobProvisioned(trustedUserId, pipeline, repository, jobName);
        } catch (Exception e) {
            jenkinsBuildStateManager.recordTriggerFailure(buildId, e.getMessage());
            throw e;
        }

        // 4. Pre-check: Ensure cancellation was not requested while resolving job
        Build currentBeforeTrigger = buildRepository.findById(buildId).orElse(null);
        if (currentBeforeTrigger != null && currentBeforeTrigger.getStatus() == BuildStatus.CANCELLATION_REQUESTED) {
            log.warn("Cancellation was requested for build ID {} before trigger submission. Aborting without calling Jenkins.", buildId);
            jenkinsBuildStateManager.recordTriggerCancelled(buildId, null, null, "Cancelled by user before trigger was submitted to Jenkins");
            throw new ResourceConflictException("Build #" + build.getBuildNumber() + " was cancelled before trigger was submitted to Jenkins");
        }

        // 5. Trigger on Jenkins with correlation parameter and distinct error handling
        Map<String, String> triggerParams = new java.util.HashMap<>();
        if (parameters != null && !parameters.isEmpty()) {
            triggerParams.putAll(parameters);
        }
        // Always inject and enforce platform build correlation identifier (prevents user tampering)
        triggerParams.put(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME, String.valueOf(build.getId()));

        String queueUrl;
        try {
            queueUrl = jenkinsApiClient.triggerBuildWithParameters(jobName, triggerParams);
        } catch (JenkinsTimeoutException e) {
            // Read timeout / uncertain outcome: outcome on Jenkins controller is unknown
            log.error("Jenkins build trigger timed out for platform build {}. Outcome is UNCERTAIN. Will not auto-retry.", buildId);
            jenkinsBuildStateManager.recordTriggerUncertain(buildId, e.getMessage());
            throw e;
        } catch (Exception e) {
            // Rejection or failure before Jenkins accepted request (e.g. 400 Bad Request, 403 Forbidden, 404, connect error)
            log.error("Jenkins rejected or failed to process trigger for platform build {}: {}", buildId, e.getMessage());
            jenkinsBuildStateManager.recordTriggerFailure(buildId, e.getMessage());
            throw e;
        }

        // 6. Jenkins accepted trigger: extract queue ID and persist in dedicated fields
        Long queueId = jenkinsApiClient.extractQueueId(queueUrl);
        Build savedBuild = jenkinsBuildStateManager.recordTriggerSuccess(buildId, queueUrl, queueId);

        // If savedBuild is null, cancellation was requested while trigger was in-flight!
        if (savedBuild == null) {
            log.warn("Trigger accepted by Jenkins as queue ID {} for build ID {}, but cancellation was requested in-flight. Cancelling remote queue item immediately.", queueId, buildId);
            try {
                boolean cancelled = jenkinsApiClient.cancelQueueItem(queueId);
                if (cancelled) {
                    return jenkinsBuildStateManager.recordTriggerCancelled(buildId, queueUrl, queueId,
                            "Cancelled by user while trigger was in flight; Jenkins queue item #" + queueId + " cancelled");
                } else {
                    return reconcileAndCancelWithJenkins(build.getUser().getId(), build);
                }
            } catch (JenkinsTimeoutException timeoutEx) {
                log.error("Timeout cancelling queue item {} for build ID {}. Marking UNCERTAIN.", queueId, buildId);
                jenkinsBuildStateManager.recordTriggerUncertain(buildId, "Cancellation requested in flight, but remote queue cancellation timed out: " + timeoutEx.getMessage());
                throw timeoutEx;
            } catch (Exception ex) {
                log.error("Failed to cancel queue item {} for build ID {}: {}", queueId, buildId, ex.getMessage());
                jenkinsBuildStateManager.recordTriggerUncertain(buildId, "Cancellation requested in flight, but remote queue cancellation failed: " + ex.getMessage());
                throw new JenkinsServerException("Cancellation requested, but failed to cancel remote queue item #" + queueId + ": " + ex.getMessage(), ex);
            }
        }

        log.info("Triggered Jenkins job '{}' for platform build ID {} (queue ID: {}, queue URL: {})",
                jobName, buildId, queueId, queueUrl);
        return savedBuild;
    }

    /**
     * Concurrency-safe, tenant-isolated build cancellation.
     * Prevents races between in-flight trigger execution and cancellation requests.
     * Cancels remote Jenkins queue items and stops running builds before declaring cancellation confirmed.
     *
     * @param trustedUserId Authenticated tenant user ID
     * @param buildId Platform build ID
     * @return Updated Build entity in terminal ABORTED (or UNCERTAIN if remote response was ambiguous/timed out)
     */
    public Build cancelBuild(Long trustedUserId, Long buildId) {
        if (trustedUserId == null || trustedUserId <= 0) {
            throw new IllegalArgumentException("Trusted user ID must be a positive non-null integer");
        }
        if (buildId == null || buildId <= 0) {
            throw new IllegalArgumentException("Build ID must be a positive non-null integer");
        }

        // 1. Verify tenant ownership
        Build build = buildRepository.findByIdAndUserId(buildId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Build not found with id: " + buildId));

        BuildStatus currentStatus = build.getStatus();

        // 2. Idempotency: If already ABORTED, return immediately without duplicate remote requests
        if (currentStatus == BuildStatus.ABORTED) {
            log.info("Build ID {} is already ABORTED. Returning idempotently without remote calls.", buildId);
            return build;
        }

        // 3. Finished builds cannot be cancelled
        if (currentStatus == BuildStatus.SUCCESS || currentStatus == BuildStatus.FAILED) {
            throw new ResourceConflictException("Cannot cancel build #" + build.getBuildNumber() + " with terminal status " + currentStatus);
        }

        // 4. Handle PENDING: Atomic cancellation
        if (currentStatus == BuildStatus.PENDING) {
            Build cancelled = jenkinsBuildStateManager.recordPendingCancelled(buildId, trustedUserId);
            if (cancelled != null) {
                log.info("Successfully cancelled PENDING build ID {} before worker claimed it", buildId);
                return cancelled;
            }
            // If atomic claim failed, worker concurrently claimed PENDING -> TRIGGERING. Re-fetch and proceed.
            build = buildRepository.findByIdAndUserId(buildId, trustedUserId)
                    .orElseThrow(() -> new ResourceNotFoundException("Build not found with id: " + buildId));
            currentStatus = build.getStatus();
            if (currentStatus == BuildStatus.ABORTED) {
                return build;
            }
        }

        // If already CANCELLATION_REQUESTED, coordinate or reconcile
        if (currentStatus == BuildStatus.CANCELLATION_REQUESTED) {
            log.info("Build ID {} is already in CANCELLATION_REQUESTED state. Coordinating reconciliation.", buildId);
            return reconcileAndCancelWithJenkins(trustedUserId, build);
        }

        // 5. Handle TRIGGERING: In-flight trigger race coordination
        if (currentStatus == BuildStatus.TRIGGERING) {
            // Atomically flag CANCELLATION_REQUESTED
            jenkinsBuildStateManager.requestTriggerCancellation(buildId, trustedUserId);

            // Wait briefly (up to 3 seconds in 100ms increments) for the active worker to observe the flag,
            // cancel the queue item on Jenkins, and commit the terminal state.
            for (int i = 0; i < 30; i++) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
                Build refreshed = buildRepository.findByIdAndUserId(buildId, trustedUserId).orElse(null);
                if (refreshed != null && (refreshed.getStatus() == BuildStatus.ABORTED ||
                                          refreshed.getStatus() == BuildStatus.UNCERTAIN ||
                                          refreshed.getStatus() == BuildStatus.FAILED ||
                                          refreshed.getStatus() == BuildStatus.QUEUED)) {
                    build = refreshed;
                    currentStatus = build.getStatus();
                    break;
                }
            }

            if (currentStatus == BuildStatus.ABORTED || currentStatus == BuildStatus.UNCERTAIN || currentStatus == BuildStatus.FAILED) {
                return build;
            }

            // If the worker did not finalize or the build progressed to QUEUED/UNCERTAIN, reconcile with Jenkins
            if (currentStatus == BuildStatus.TRIGGERING || currentStatus == BuildStatus.CANCELLATION_REQUESTED) {
                return reconcileAndCancelWithJenkins(trustedUserId, build);
            }
        }

        // 6. Handle QUEUED: Remote queue item cancellation
        if (currentStatus == BuildStatus.QUEUED) {
            Long queueId = build.getJenkinsQueueId();
            if (queueId != null) {
                try {
                    boolean cancelled = jenkinsApiClient.cancelQueueItem(queueId);
                    if (cancelled) {
                        return jenkinsBuildStateManager.recordQueueCancelled(buildId);
                    } else {
                        // Queue item not found: may have become executable or departed
                        return reconcileAndCancelWithJenkins(trustedUserId, build);
                    }
                } catch (JenkinsTimeoutException e) {
                    log.error("Timeout cancelling queue item {} for build ID {}. Marking UNCERTAIN.", queueId, buildId);
                    return jenkinsBuildStateManager.recordTriggerUncertain(buildId, "Remote queue item cancellation timed out");
                } catch (ResourceConflictException e) {
                    throw e;
                } catch (Exception e) {
                    log.error("Failed to cancel queue item {} for build ID {}: {}", queueId, buildId, e.getMessage());
                    return jenkinsBuildStateManager.recordTriggerUncertain(buildId, "Remote queue item cancellation failed: " + e.getMessage());
                }
            } else {
                return reconcileAndCancelWithJenkins(trustedUserId, build);
            }
        }

        // 7. Handle BUILDING: Remote running build stop
        if (currentStatus == BuildStatus.BUILDING) {
            Integer buildNumber = build.getJenkinsBuildNumber();
            String jobName = resolveJobNameForRepository(trustedUserId, build.getRepository().getId());
            if (buildNumber != null) {
                try {
                    boolean stopped = jenkinsApiClient.stopBuild(jobName, buildNumber);
                    if (stopped) {
                        return jenkinsBuildStateManager.recordBuildStopped(buildId, "Build stopped by user");
                    } else {
                        // Build already completed
                        return reconcileAndCancelWithJenkins(trustedUserId, build);
                    }
                } catch (JenkinsTimeoutException e) {
                    log.error("Timeout stopping running build [{}] #{} for build ID {}. Marking UNCERTAIN.", jobName, buildNumber, buildId);
                    return jenkinsBuildStateManager.recordTriggerUncertain(buildId, "Remote build stop timed out");
                } catch (ResourceConflictException e) {
                    throw e;
                } catch (Exception e) {
                    log.error("Failed to stop running build [{}] #{} for build ID {}: {}", jobName, buildNumber, buildId, e.getMessage());
                    return jenkinsBuildStateManager.recordTriggerUncertain(buildId, "Remote build stop failed: " + e.getMessage());
                }
            } else {
                return reconcileAndCancelWithJenkins(trustedUserId, build);
            }
        }

        // 8. Handle UNCERTAIN: Reconcile with Jenkins using correlation scan
        if (currentStatus == BuildStatus.UNCERTAIN) {
            return reconcileAndCancelWithJenkins(trustedUserId, build);
        }

        return build;
    }

    private Build reconcileAndCancelWithJenkins(Long trustedUserId, Build build) {
        Long buildId = build.getId();
        String jobName = resolveJobNameForRepository(trustedUserId, build.getRepository().getId());
        String correlationId = String.valueOf(buildId);

        try {
            // 1. Scan active queue for matching correlation ID
            JenkinsQueueInfo queueInfo = jenkinsApiClient.getQueue();
            if (queueInfo != null && queueInfo.getItems() != null) {
                for (JenkinsQueueItem item : queueInfo.getItems()) {
                    if (item.getTask() != null && jobName.equals(item.getTask().getName())) {
                        String itemCorrelation = item.getParameter(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME);
                        if (correlationId.equals(itemCorrelation)) {
                            // Found in active queue: cancel it!
                            jenkinsApiClient.cancelQueueItem(item.getId());
                            return jenkinsBuildStateManager.recordQueueCancelled(buildId);
                        }
                    }
                }
            }

            // 2. Scan recent builds for matching correlation ID
            JenkinsJobDetails jobDetails = jenkinsApiClient.getJobDetails(jobName);
            if (jobDetails != null && jobDetails.getBuilds() != null && !jobDetails.getBuilds().isEmpty()) {
                int limit = Math.min(jobDetails.getBuilds().size(), 50);
                for (int i = 0; i < limit; i++) {
                    JenkinsBuildSummary summary = jobDetails.getBuilds().get(i);
                    if (summary.getNumber() != null) {
                        try {
                            JenkinsBuildDetails details = jenkinsApiClient.getBuildDetails(jobName, summary.getNumber());
                            if (details != null && correlationId.equals(details.getParameter(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME))) {
                                if (Boolean.TRUE.equals(details.getBuilding())) {
                                    jenkinsApiClient.stopBuild(jobName, details.getNumber());
                                    return jenkinsBuildStateManager.recordBuildStopped(buildId, "Running build #" + details.getNumber() + " stopped by user");
                                } else {
                                    // Already finished on Jenkins: handle without falsely reporting cancellation
                                    if ("SUCCESS".equalsIgnoreCase(details.getResult())) {
                                        jenkinsBuildStateManager.recordBuildCompleted(buildId, BuildStatus.SUCCESS, "Build #" + details.getNumber() + " completed on Jenkins as SUCCESS before cancellation took effect");
                                        throw new ResourceConflictException("Cannot cancel build #" + build.getBuildNumber() + ": build already completed on Jenkins with result SUCCESS");
                                    } else if ("FAILURE".equalsIgnoreCase(details.getResult())) {
                                        jenkinsBuildStateManager.recordBuildCompleted(buildId, BuildStatus.FAILED, "Build #" + details.getNumber() + " completed on Jenkins as FAILED before cancellation took effect");
                                        throw new ResourceConflictException("Cannot cancel build #" + build.getBuildNumber() + ": build already completed on Jenkins with result FAILURE");
                                    } else {
                                        return jenkinsBuildStateManager.recordBuildStopped(buildId, "Build #" + details.getNumber() + " was stopped or completed on Jenkins (" + details.getResult() + ")");
                                    }
                                }
                            }
                        } catch (ResourceConflictException e) {
                            throw e;
                        } catch (Exception ignored) {
                        }
                    }
                }
            }

            // 3. Not found in queue or running builds:
            // Absence of a match on an idle Jenkins controller, empty queue, or limited history scan is NOT authoritative proof
            // that Jenkins never accepted the trigger. Outcome cannot be positively established; retain UNCERTAIN.
            return jenkinsBuildStateManager.recordTriggerUncertain(buildId, "Cancellation outcome cannot be positively established: No matching queue item or running build found on Jenkins for correlation ID [" + correlationId + "]. Retained UNCERTAIN to prevent auto-retrigger.");

        } catch (ResourceConflictException e) {
            throw e;
        } catch (JenkinsTimeoutException e) {
            log.error("Timeout during Jenkins correlation scan for build ID {}. Retaining UNCERTAIN status.", buildId);
            return jenkinsBuildStateManager.recordTriggerUncertain(buildId, "Jenkins correlation scan timed out during cancellation: " + e.getMessage());
        } catch (Exception e) {
            log.error("Error during Jenkins correlation scan for build ID {}: {}", buildId, e.getMessage());
            return jenkinsBuildStateManager.recordTriggerUncertain(buildId, "Jenkins correlation scan error during cancellation: " + e.getMessage());
        }
    }

    /**
     * Polls the Jenkins queue for an executable build number and updates the platform build.
     * Uses dedicated jenkinsQueueUrl field instead of logStorageUri.
     * No DB transaction is held during the Jenkins API request.
     *
     * @param trustedUserId Authenticated platform user ID
     * @param buildId Platform build ID to update
     * @return Updated Build entity
     */
    public Build updateBuildFromQueue(Long trustedUserId, Long buildId) {
        if (trustedUserId == null || trustedUserId <= 0) {
            throw new IllegalArgumentException("Trusted user ID must be a positive non-null integer");
        }
        if (buildId == null || buildId <= 0) {
            throw new IllegalArgumentException("Build ID must be a positive non-null integer");
        }

        Build build = buildRepository.findByIdAndUserId(buildId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Build not found with id: " + buildId));

        if (build.getStatus() != BuildStatus.QUEUED) {
            return build;
        }

        String queueUrl = build.getJenkinsQueueUrl();
        if (queueUrl == null || queueUrl.isBlank()) {
            return build;
        }

        try {
            JenkinsQueueItem queueItem = jenkinsApiClient.getQueueItemByUrl(queueUrl);
            if (queueItem != null && queueItem.isExecutable()) {
                return jenkinsBuildStateManager.recordQueueExecutable(buildId, queueItem.getBuildNumber());
            } else if (queueItem != null && Boolean.TRUE.equals(queueItem.getCancelled())) {
                return jenkinsBuildStateManager.recordQueueCancelled(buildId);
            }
        } catch (ResourceNotFoundException e) {
            log.warn("Queue item at [{}] no longer found on Jenkins controller", queueUrl);
        }

        return build;
    }

    /**
     * Provisions or updates the Jenkins job for a newly created or updated pipeline.
     */
    public String provisionPipelineJob(Long trustedUserId, Pipeline pipeline) {
        if (pipeline == null || pipeline.getRepository() == null) {
            throw new IllegalArgumentException("Pipeline and repository must not be null");
        }
        Repository repository = pipeline.getRepository();
        String jobName = resolveJobNameForRepository(trustedUserId, repository.getId());
        ensurePipelineJobProvisioned(trustedUserId, pipeline, repository, jobName);
        return jobName;
    }

    /**
     * Ensures the target Jenkins job exists on the configured controller and matches the repository/pipeline.
     * Creates the job if missing, or verifies ownership and updates configuration if it already exists.
     */
    public void ensurePipelineJobProvisioned(Long trustedUserId, Pipeline pipeline, Repository repository, String jobName) {
        validateJobName(jobName);
        if (repository == null) {
            throw new IllegalArgumentException("Repository must not be null when provisioning Jenkins job");
        }

        String gitUrl = repository.getCloneUrl();
        if (gitUrl == null || gitUrl.isBlank()) {
            gitUrl = "https://github.com/" + repository.getFullName() + ".git";
        }
        String branch = (pipeline != null && pipeline.getBranch() != null && !pipeline.getBranch().isBlank())
                ? pipeline.getBranch().trim()
                : (repository.getDefaultBranch() != null && !repository.getDefaultBranch().isBlank() ? repository.getDefaultBranch().trim() : "");

        if (branch.isBlank()) {
            throw new IllegalArgumentException("No branch selected for repository '" + repository.getFullName() + "'. Select a valid GitHub branch before triggering Jenkins.");
        }

        if (githubRepositoryService != null && repository.getGithubRepoId() != null) {
            List<String> liveBranches;
            try {
                liveBranches = githubRepositoryService.getRepositoryBranches(trustedUserId, repository.getGithubRepoId());
            } catch (org.springframework.security.authentication.BadCredentialsException bce) {
                log.warn("Branch validation failed for repo=[{}] due to GitHub authentication error: {}", repository.getFullName(), bce.getMessage());
                throw bce;
            } catch (Exception ex) {
                log.warn("Branch validation failed for repo=[{}] due to GitHub API error: {}", repository.getFullName(), ex.getMessage());
                throw new IllegalArgumentException(
                        "GitHub API unavailable while verifying branch '" + branch + "' for '" + repository.getFullName() + "': " + ex.getMessage(), ex);
            }
            if (liveBranches != null) {
                if (liveBranches.isEmpty()) {
                    log.warn("Branch validation failed for repo=[{}]: repository is empty (0 branches)", repository.getFullName());
                    throw new IllegalArgumentException(
                            "Repository '" + repository.getFullName() + "' is empty (no branches or commits on GitHub). Push a branch before triggering Jenkins.");
                }
                if (!liveBranches.contains(branch)) {
                    log.warn("Branch validation failed for repo=[{}]: selectedBranch=[{}] not in availableBranches={}",
                            repository.getFullName(), branch, liveBranches);
                    throw new IllegalArgumentException(
                            "Selected branch '" + branch + "' does not exist in repository '" + repository.getFullName()
                                    + "'. Available branches: " + String.join(", ", liveBranches) + ". Please select a valid branch.");
                }
                log.info("Branch validation PASSED for repo=[{}]: selectedBranch=[{}], availableBranches={}",
                        repository.getFullName(), branch, liveBranches);
            }
        }

        log.info("Provisioning/configuring Jenkins job=[{}] for repo=[{}] with branch=[{}]", jobName, repository.getFullName(), branch);

        JenkinsNodeInfo nodeInfo = jenkinsApiClient.detectExecutionEnvironment();
        JenkinsExecutionEnvironment detectedEnv = (nodeInfo != null && nodeInfo.getEnvironment() != null)
                ? nodeInfo.getEnvironment()
                : JenkinsExecutionEnvironment.LINUX;

        if (pipeline != null && pipeline.getJenkinsfileContent() != null && !pipeline.getJenkinsfileContent().isBlank()) {
            if (detectedEnv == JenkinsExecutionEnvironment.WINDOWS
                    && containsLinuxShellStep(pipeline.getJenkinsfileContent())) {
                throw new IllegalStateException(
                        "Jenkinsfile contains Linux `sh` step(s), which cannot execute on Windows Jenkins agent '"
                                + (nodeInfo.getNodeName() != null ? nodeInfo.getNodeName() : "Windows")
                                + "'. Regenerate the Jenkinsfile for Windows (`bat` or `powershell`) before running."
                );
            }
        }

        boolean exists = jenkinsApiClient.jobExists(jobName);

        String jobXml = (pipeline != null)
                ? JenkinsPipelineXmlGenerator.generateConfiguredPipelineXml(
                        pipeline, gitUrl, detectedEnv, com.platform.cicd.pipeline.JenkinsCommandStrategy.WindowsShell.BAT)
                : JenkinsPipelineXmlGenerator.generateScmPipelineXml(
                        gitUrl,
                        branch,
                        "Jenkinsfile",
                        "Automated CI/CD Pipeline for " + repository.getFullName()
                );

        if (!exists) {
            jenkinsApiClient.createJob(jobName, jobXml);
            persistJenkinsJobMappingIfAbsent(repository, jobName);
            log.info("Provisioned missing Jenkins pipeline job '{}' for repository [{}]", jobName, repository.getFullName());
            return;
        }

        String existingXml = jenkinsApiClient.getJobConfigXml(jobName);
        if (existingXml != null && !existingXml.isBlank()) {
            verifyJobBelongsToRepository(jobName, existingXml, repository, gitUrl);
            if (pipeline != null) {
                jenkinsApiClient.updateJob(jobName, jobXml);
                log.info("Verified and updated existing Jenkins pipeline job '{}' for repository [{}]", jobName, repository.getFullName());
            }
        }
        persistJenkinsJobMappingIfAbsent(repository, jobName);
    }

    private void verifyJobBelongsToRepository(String jobName, String existingXml, Repository repository, String gitUrl) {
        String lowerXml = existingXml.toLowerCase();
        String fullName = repository.getFullName() != null ? repository.getFullName().toLowerCase() : "";
        String cleanGitUrl = gitUrl.toLowerCase().replace(".git", "");
        boolean matchesRepo = (!fullName.isBlank() && lowerXml.contains(fullName))
                || (!cleanGitUrl.isBlank() && lowerXml.contains(cleanGitUrl));
        boolean isInlinePlatformJob = lowerXml.contains(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME.toLowerCase())
                && !lowerXml.contains("<hudson.plugins.git.UserRemoteConfig>");

        if (!matchesRepo && !isInlinePlatformJob) {
            throw new ResourceConflictException(
                    "Jenkins job '" + jobName + "' already exists on controller for a different repository and will not be overwritten."
            );
        }
    }

    private void persistJenkinsJobMappingIfAbsent(Repository repository, String jobName) {
        try {
            if (jenkinsJobRepository.findByRepositoryIdAndJobType(repository.getId(), "DEFAULT").isEmpty()
                    && jenkinsJobRepository.findByRepositoryIdAndJobType(repository.getId(), "PIPELINE").isEmpty()
                    && !jenkinsJobRepository.existsByJobName(jobName)) {
                String baseUrl = jenkinsConfiguration != null ? jenkinsConfiguration.getCleanBaseUrl() : "http://localhost:8080";
                String jobUrl = baseUrl + "/job/" + jobName;
                jenkinsJobRepository.save(JenkinsJob.builder()
                        .repository(repository)
                        .jobType("DEFAULT")
                        .jobName(jobName)
                        .jobUrl(jobUrl)
                        .jenkinsfileStrategy("DYNAMIC")
                        .build());
            }
        } catch (Exception e) {
            log.debug("Non-fatal error persisting JenkinsJob mapping for '{}': {}", jobName, e.getMessage());
        }
    }

    private Pipeline resolvePipelineForBuild(Build build, Long trustedUserId, Long repositoryId) {
        try {
            if (build.getPipeline() != null && build.getPipeline().getId() != null) {
                return build.getPipeline();
            }
        } catch (Exception ignored) {
            // Lazy proxy outside transaction
        }
        if (pipelineRepository != null) {
            List<Pipeline> pipelines = pipelineRepository.findByRepositoryIdAndUserId(repositoryId, trustedUserId);
            if (!pipelines.isEmpty()) {
                return pipelines.get(pipelines.size() - 1);
            }
        }
        return null;
    }

    /**
     * Resolves the configured or deterministic job name for a repository and user.
     */
    public String resolveJobNameForRepository(Long trustedUserId, Long repositoryId) {
        return jenkinsJobRepository.findByRepositoryIdAndRepositoryUserIdAndJobType(repositoryId, trustedUserId, "DEFAULT")
                .or(() -> jenkinsJobRepository.findByRepositoryIdAndRepositoryUserIdAndJobType(repositoryId, trustedUserId, "PIPELINE"))
                .map(JenkinsJob::getJobName)
                .orElseGet(() -> generateJobName(trustedUserId, repositoryId, "pipeline"));
    }

    public void validateJobName(String jobName) {
        if (jobName == null || jobName.isBlank()) {
            throw new IllegalArgumentException("Job name cannot be null or blank");
        }
        String trimmed = jobName.trim();
        if (trimmed.contains("..") || trimmed.contains("/") || trimmed.contains("\\")) {
            throw new IllegalArgumentException("Invalid job name: path traversal characters not permitted");
        }
        if (!JOB_NAME_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Job name must be 1-128 characters containing only alphanumeric characters, underscores, and hyphens");
        }
    }

    /**
     * Scans for platform builds that remain in TRIGGERING beyond the configured timeout
     * and safely processes recovery without re-triggering Jenkins.
     */
    public List<Build> recoverStaleTriggerAttempts() {
        return jenkinsRecoveryService.recoverStaleTriggerAttempts();
    }

    /**
     * Attempts safe, idempotent recovery of a specific stale platform build.
     */
    public Optional<Build> recoverStaleBuild(Long buildId) {
        return jenkinsRecoveryService.recoverStaleBuild(buildId);
    }
}
