package com.platform.cicd.jenkins;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.build.event.BuildEventType;
import com.platform.cicd.build.event.InternalBuildDomainEvent;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.common.SecureLogSanitizer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Manages transactional state transitions for Jenkins build triggers.
 *
 * <p>Enforces strict transaction boundaries:
 * <ul>
 *   <li>The atomic PENDING -> TRIGGERING claim commits in a short, dedicated transaction before network calls begin.</li>
 *   <li>No database transaction, row lock, or connection is held while communicating with Jenkins.</li>
 *   <li>Post-trigger updates (QUEUED, UNCERTAIN, FAILED, BUILDING, ABORTED) commit in separate short transactions.</li>
 *   <li>Publishes {@link InternalBuildDomainEvent} upon successful state transitions for AFTER_COMMIT SSE dispatch.</li>
 *   <li>Mandatory constructor injection for {@link ApplicationEventPublisher}; publication failures trigger transaction rollback.</li>
 * </ul>
 */
@Service
@Slf4j
public class JenkinsBuildStateManager {

    private final BuildRepository buildRepository;
    private final ApplicationEventPublisher eventPublisher;

    @Autowired
    public JenkinsBuildStateManager(BuildRepository buildRepository, ApplicationEventPublisher eventPublisher) {
        this.buildRepository = Objects.requireNonNull(buildRepository, "buildRepository must not be null");
        this.eventPublisher = Objects.requireNonNull(eventPublisher, "eventPublisher must not be null");
    }

    /**
     * Atomically claims a PENDING build for triggering and commits the TRIGGERING state
     * in a dedicated short transaction before any external network requests begin.
     *
     * @param trustedUserId Authenticated platform user ID
     * @param buildId Platform build ID
     * @return Claimed build entity in TRIGGERING status
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Build claimBuildForTrigger(Long trustedUserId, Long buildId) {
        Build build = buildRepository.findByIdAndUserId(buildId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Build not found with id: " + buildId));

        if (!build.getUser().getId().equals(trustedUserId)) {
            throw new ResourceNotFoundException("Build not found with id: " + buildId);
        }

        int claimed = buildRepository.claimBuildForTrigger(
                buildId,
                trustedUserId,
                BuildStatus.PENDING,
                BuildStatus.TRIGGERING
        );

        if (claimed == 0) {
            Build current = buildRepository.findByIdAndUserId(buildId, trustedUserId).orElse(build);
            throw new ResourceConflictException(
                    "Cannot trigger build #" + current.getBuildNumber() + " with status " + current.getStatus() +
                    ". Only PENDING builds can be claimed and triggered."
            );
        }

        build = buildRepository.findByIdAndUserId(buildId, trustedUserId).orElse(build);
        build.setStatus(BuildStatus.TRIGGERING);
        log.info("Committed atomic claim PENDING -> TRIGGERING for platform build ID {}", buildId);
        return build;
    }

    /**
     * Atomically cancels a PENDING build in a short dedicated transaction.
     * Prevents any concurrent worker from claiming the build for execution.
     *
     * @param buildId Platform build ID
     * @param userId Authenticated tenant user ID
     * @return Cancelled build if claim succeeded, null if build was already claimed/transitioned
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Build recordPendingCancelled(Long buildId, Long userId) {
        Instant now = Instant.now();
        int updated = buildRepository.cancelPendingBuild(
                buildId, userId, BuildStatus.PENDING, BuildStatus.ABORTED, now, "Build cancelled by user before execution");
        if (updated > 0) {
            Build saved = buildRepository.findById(buildId).orElse(null);
            if (saved != null) {
                log.info("Committed atomic cancellation PENDING -> ABORTED for build ID {}", buildId);
                publishStatusEvent(userId, buildId, BuildStatus.PENDING, BuildStatus.ABORTED, "Build cancelled by user before execution");
            }
            return saved;
        }
        return null;
    }

    /**
     * Atomically transitions an in-flight TRIGGERING build to CANCELLATION_REQUESTED.
     *
     * @param buildId Platform build ID
     * @param userId Authenticated tenant user ID
     * @return true if successfully transitioned, false if build was not in TRIGGERING status
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean requestTriggerCancellation(Long buildId, Long userId) {
        int updated = buildRepository.requestTriggerCancellation(
                buildId, userId, BuildStatus.TRIGGERING, BuildStatus.CANCELLATION_REQUESTED);
        if (updated > 0) {
            log.info("Atomically transitioned TRIGGERING -> CANCELLATION_REQUESTED for build ID {}", buildId);
            publishStatusEvent(userId, buildId, BuildStatus.TRIGGERING, BuildStatus.CANCELLATION_REQUESTED, "Cancellation requested by user");
            return true;
        }
        return false;
    }

    /**
     * Persists accepted trigger details (QUEUED with queue reference) in a separate short transaction.
     * Enforces atomic transition checking that cancellation was NOT requested while the trigger was in flight.
     * If cancellation was requested, does NOT transition to QUEUED, returning null so caller cancels the queue item.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Build recordTriggerSuccess(Long buildId, String queueUrl, Long queueId) {
        Build build = buildRepository.findById(buildId)
                .orElseThrow(() -> new ResourceNotFoundException("Build not found with id: " + buildId));

        if (build.getStatus() == BuildStatus.CANCELLATION_REQUESTED) {
            log.warn("Detected CANCELLATION_REQUESTED while trigger was in-flight for build ID {}. Suppressing QUEUED transition.", buildId);
            return null;
        }

        int updated = buildRepository.transitionTriggeringToQueued(
                buildId, BuildStatus.TRIGGERING, BuildStatus.QUEUED, queueUrl, queueId);
        if (updated == 0) {
            log.warn("transitionTriggeringToQueued updated 0 rows for build ID {} (cancellation requested or status changed)", buildId);
            return null;
        }

        Build saved = buildRepository.findById(buildId).orElse(build);
        log.info("Committed QUEUED status for platform build ID {} (queue ID: {})", buildId, queueId);
        publishStatusEvent(resolveUserId(saved), buildId, BuildStatus.TRIGGERING, BuildStatus.QUEUED, null);
        return saved;
    }

    /**
     * Persists ABORTED status when an in-flight trigger is cancelled and its newly created queue item is removed from Jenkins.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Build recordTriggerCancelled(Long buildId, String queueUrl, Long queueId, String reason) {
        Build build = buildRepository.findById(buildId).orElse(null);
        if (build != null && !isTerminal(build.getStatus())) {
            BuildStatus previousStatus = build.getStatus();
            build.setStatus(BuildStatus.ABORTED);
            build.setCompletedAt(Instant.now());
            if (queueUrl != null) build.setJenkinsQueueUrl(queueUrl);
            if (queueId != null) build.setJenkinsQueueId(queueId);
            if (reason != null && !reason.isBlank()) build.setErrorMessage(reason);
            Build saved = buildRepository.save(build);
            log.info("Committed ABORTED status for cancelled in-flight trigger on build ID {}", buildId);
            publishStatusEvent(resolveUserId(saved), buildId, previousStatus, BuildStatus.ABORTED, reason);
            return saved;
        }
        return build;
    }

    /**
     * Persists ABORTED status when an active running Jenkins build is stopped.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Build recordBuildStopped(Long buildId, String reason) {
        Build build = buildRepository.findById(buildId).orElse(null);
        if (build != null && (build.getStatus() == BuildStatus.BUILDING || build.getStatus() == BuildStatus.CANCELLATION_REQUESTED || build.getStatus() == BuildStatus.UNCERTAIN)) {
            BuildStatus previousStatus = build.getStatus();
            build.setStatus(BuildStatus.ABORTED);
            build.setCompletedAt(Instant.now());
            if (reason != null && !reason.isBlank()) build.setErrorMessage(reason);
            Build saved = buildRepository.save(build);
            log.info("Committed ABORTED status for stopped running build ID {}", buildId);
            publishStatusEvent(resolveUserId(saved), buildId, previousStatus, BuildStatus.ABORTED, reason);
            return saved;
        }
        return build;
    }

    /**
     * Persists terminal status when a build completed on Jenkins before cancellation could take effect.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Build recordBuildCompleted(Long buildId, BuildStatus terminalStatus, String reason) {
        Build build = buildRepository.findById(buildId).orElse(null);
        if (build != null && !isTerminal(build.getStatus())) {
            BuildStatus previousStatus = build.getStatus();
            build.setStatus(terminalStatus);
            build.setCompletedAt(Instant.now());
            if (reason != null && !reason.isBlank()) build.setErrorMessage(reason);
            Build saved = buildRepository.save(build);
            log.info("Committed {} status for completed build ID {} ({})", terminalStatus, buildId, reason);
            publishStatusEvent(resolveUserId(saved), buildId, previousStatus, terminalStatus, reason);
            return saved;
        }
        return build;
    }

    /**
     * Persists authoritative terminal status for an UNCERTAIN build upon positive evidence recovery.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Build recordUncertainResolved(Long buildId, BuildStatus resolvedStatus, String reason) {
        if (resolvedStatus != BuildStatus.SUCCESS && resolvedStatus != BuildStatus.FAILED && resolvedStatus != BuildStatus.ABORTED) {
            throw new IllegalArgumentException("Uncertain build can only be resolved to SUCCESS, FAILED, or ABORTED");
        }
        Build build = buildRepository.findById(buildId).orElse(null);
        if (build != null && build.getStatus() == BuildStatus.UNCERTAIN) {
            BuildStatus previousStatus = build.getStatus();
            build.setStatus(resolvedStatus);
            build.setCompletedAt(Instant.now());
            if (reason != null && !reason.isBlank()) {
                build.setErrorMessage(reason);
            }
            Build saved = buildRepository.save(build);
            log.info("Committed authoritative resolution UNCERTAIN -> {} for build ID {} ({})", resolvedStatus, buildId, reason);
            publishStatusEvent(resolveUserId(saved), buildId, previousStatus, resolvedStatus, reason);
            return saved;
        }
        return build;
    }

    /**
     * Persists UNCERTAIN status upon network read timeout in a separate short transaction.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Build recordTriggerUncertain(Long buildId, String errorMessage) {
        Build build = buildRepository.findById(buildId).orElse(null);
        if (build != null && !isTerminal(build.getStatus())) {
            BuildStatus previousStatus = build.getStatus();
            build.setStatus(BuildStatus.UNCERTAIN);
            if (errorMessage != null && !errorMessage.isBlank()) {
                build.setErrorMessage(errorMessage);
            }
            Build saved = buildRepository.save(build);
            log.warn("Committed UNCERTAIN status for platform build ID {}", buildId);
            publishStatusEvent(resolveUserId(saved), buildId, previousStatus, BuildStatus.UNCERTAIN, errorMessage);
            return saved;
        }
        return build;
    }

    /**
     * Persists FAILED status upon definitive rejection in a separate short transaction.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Build recordTriggerFailure(Long buildId, String errorMessage) {
        Build build = buildRepository.findById(buildId).orElse(null);
        if (build != null && !isTerminal(build.getStatus())) {
            BuildStatus previousStatus = build.getStatus();
            build.setStatus(BuildStatus.FAILED);
            if (errorMessage != null && !errorMessage.isBlank()) {
                build.setErrorMessage(errorMessage);
            }
            Build saved = buildRepository.save(build);
            log.info("Committed FAILED status for platform build ID {}", buildId);
            publishStatusEvent(resolveUserId(saved), buildId, previousStatus, BuildStatus.FAILED, errorMessage);
            return saved;
        }
        return build;
    }

    /**
     * Persists BUILDING status with Jenkins build number in a separate short transaction.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Build recordQueueExecutable(Long buildId, Integer jenkinsBuildNumber) {
        Build build = buildRepository.findById(buildId).orElse(null);
        if (build != null && build.getStatus() == BuildStatus.QUEUED) {
            BuildStatus previousStatus = build.getStatus();
            build.setJenkinsBuildNumber(jenkinsBuildNumber);
            build.setStatus(BuildStatus.BUILDING);
            if (build.getStartedAt() == null) {
                build.setStartedAt(java.time.Instant.now());
            }
            Build saved = buildRepository.save(build);
            log.info("Committed BUILDING status for platform build ID {} (Jenkins build #{})", buildId, jenkinsBuildNumber);
            publishStatusEvent(resolveUserId(saved), buildId, previousStatus, BuildStatus.BUILDING, null);
            return saved;
        }
        return build;
    }

    /**
     * Persists ABORTED status for cancelled Jenkins queue items in a separate short transaction.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Build recordQueueCancelled(Long buildId) {
        Build build = buildRepository.findById(buildId).orElse(null);
        if (build != null && (build.getStatus() == BuildStatus.QUEUED || build.getStatus() == BuildStatus.CANCELLATION_REQUESTED || build.getStatus() == BuildStatus.UNCERTAIN)) {
            BuildStatus previousStatus = build.getStatus();
            build.setStatus(BuildStatus.ABORTED);
            build.setCompletedAt(java.time.Instant.now());
            Build saved = buildRepository.save(build);
            log.info("Committed ABORTED status for cancelled queue item on platform build ID {}", buildId);
            publishStatusEvent(resolveUserId(saved), buildId, previousStatus, BuildStatus.ABORTED, "Queue item cancelled");
            return saved;
        }
        return build;
    }

    private boolean isTerminal(BuildStatus status) {
        return status == BuildStatus.SUCCESS || status == BuildStatus.FAILED || status == BuildStatus.ABORTED || status == BuildStatus.UNCERTAIN;
    }

    private Long resolveUserId(Build build) {
        if (build != null && build.getUser() != null) {
            return build.getUser().getId();
        }
        return null;
    }

    private void publishStatusEvent(Long trustedUserId, Long buildId, BuildStatus previousStatus,
                                    BuildStatus newStatus, String diagnostic) {
        if (trustedUserId == null) {
            throw new IllegalStateException("Cannot publish build status event: trustedUserId is null for build " + buildId);
        }
        if (buildId == null) {
            throw new IllegalStateException("Cannot publish build status event: buildId is null");
        }
        if (newStatus == null) {
            throw new IllegalStateException("Cannot publish build status event: newStatus is null for build " + buildId);
        }

        Map<String, Object> data = new HashMap<>();
        data.put("buildId", buildId);
        data.put("tenantId", trustedUserId);
        data.put("status", newStatus.name());
        if (previousStatus != null) {
            data.put("previousStatus", previousStatus.name());
        }
        data.put("timestamp", Instant.now().toString());
        if (diagnostic != null && !diagnostic.isBlank()) {
            String sanitized = SecureLogSanitizer.sanitize(diagnostic);
            data.put("diagnostic", sanitized);
            data.put("errorMessage", sanitized);
        }

        // Must NOT silently swallow event publication failures; failures roll back the current transaction
        eventPublisher.publishEvent(new InternalBuildDomainEvent(
                trustedUserId, buildId, BuildEventType.BUILD_STATUS_CHANGED, data));
    }
}
