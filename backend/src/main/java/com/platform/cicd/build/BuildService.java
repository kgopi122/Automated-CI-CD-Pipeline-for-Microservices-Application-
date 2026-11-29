package com.platform.cicd.build;

import com.platform.cicd.build.event.BuildEventStreamService;
import com.platform.cicd.build.event.BuildEventType;
import com.platform.cicd.build.event.InternalBuildDomainEvent;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.docker.resource.BuildAdmissionGate;
import com.platform.cicd.github.WebhookDelivery;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.pipeline.PipelineRepository;
import com.platform.cicd.pipeline.PipelineStatus;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Service
public class BuildService {

    private final BuildRepository buildRepository;
    private final PipelineRepository pipelineRepository;
    private final EntityManager entityManager;
    private final BuildAdmissionGate admissionGate;
    private final ApplicationEventPublisher eventPublisher;

    @Autowired
    public BuildService(BuildRepository buildRepository,
                        PipelineRepository pipelineRepository,
                        EntityManager entityManager,
                        @Autowired(required = false) BuildAdmissionGate admissionGate,
                        ApplicationEventPublisher eventPublisher) {
        this.buildRepository = buildRepository;
        this.pipelineRepository = pipelineRepository;
        this.entityManager = entityManager;
        this.admissionGate = admissionGate;
        this.eventPublisher = eventPublisher;
    }

    public BuildService(BuildRepository buildRepository,
                        PipelineRepository pipelineRepository,
                        EntityManager entityManager,
                        BuildAdmissionGate admissionGate) {
        this(buildRepository, pipelineRepository, entityManager, admissionGate, null);
    }

    public BuildService(BuildRepository buildRepository,
                        PipelineRepository pipelineRepository,
                        EntityManager entityManager) {
        this(buildRepository, pipelineRepository, entityManager, null, null);
    }

    @Transactional
    public Build createBuild(Long trustedUserId,
                             Long pipelineId,
                             String commitHash,
                             String commitMessage,
                             String commitAuthor,
                             String branch) {
        return createBuild(trustedUserId, pipelineId, commitHash, commitMessage, commitAuthor, branch, null);
    }

    @Transactional
    public Build createBuild(Long trustedUserId,
                             Long pipelineId,
                             String commitHash,
                             String commitMessage,
                             String commitAuthor,
                             String branch,
                             WebhookDelivery webhookDelivery) {
        if (admissionGate != null) {
            admissionGate.checkAdmission("pipeline-" + pipelineId);
        }

        if (commitHash == null || commitHash.isBlank()) {
            throw new IllegalArgumentException("Commit hash is required");
        }
        if (branch == null || branch.isBlank()) {
            throw new IllegalArgumentException("Branch name is required");
        }

        // Database-backed pessimistic write lock on the Pipeline row to prevent concurrent duplicate build numbers
        Pipeline pipeline = entityManager.find(Pipeline.class, pipelineId, LockModeType.PESSIMISTIC_WRITE);
        if (pipeline == null || !pipeline.getUser().getId().equals(trustedUserId)) {
            throw new ResourceNotFoundException("Pipeline not found with id: " + pipelineId);
        }

        Integer nextBuildNumber = buildRepository.findTopByPipelineIdAndUserIdOrderByBuildNumberDesc(pipelineId, trustedUserId)
                .map(latest -> latest.getBuildNumber() + 1)
                .orElse(1);

        Build build = Build.builder()
                .buildNumber(nextBuildNumber)
                .pipeline(pipeline)
                .user(pipeline.getUser())
                .repository(pipeline.getRepository())
                .commitHash(commitHash.trim())
                .commitMessage(commitMessage)
                .commitAuthor(commitAuthor)
                .branch(branch.trim())
                .status(BuildStatus.PENDING)
                .webhookDelivery(webhookDelivery)
                .build();

        pipeline.setStatus(PipelineStatus.RUNNING);
        pipeline.setLastRunAt(Instant.now());
        pipelineRepository.save(pipeline);

        Build saved = buildRepository.save(build);
        if (saved.getPipeline() != null) {
            saved.getPipeline().getName();
        }
        if (saved.getRepository() != null) {
            saved.getRepository().getOwnerName();
            saved.getRepository().getRepoName();
        }
        publishStatusEventSafely(trustedUserId, saved.getId(), BuildStatus.PENDING, null);
        return saved;
    }

    @Transactional(readOnly = true)
    public Build getBuild(Long trustedUserId, Long buildId) {
        return buildRepository.findByIdAndUserId(buildId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Build not found with id: " + buildId));
    }

    @Transactional(readOnly = true)
    public List<Build> getBuildsByPipeline(Long trustedUserId, Long pipelineId) {
        if (!pipelineRepository.existsByIdAndUserId(pipelineId, trustedUserId)) {
            throw new ResourceNotFoundException("Pipeline not found with id: " + pipelineId);
        }
        return buildRepository.findByPipelineIdAndUserIdOrderByBuildNumberDesc(pipelineId, trustedUserId);
    }

    @Transactional(readOnly = true)
    public Build getLatestBuild(Long trustedUserId, Long pipelineId) {
        return buildRepository.findTopByPipelineIdAndUserIdOrderByBuildNumberDesc(pipelineId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("No builds found for pipeline id: " + pipelineId));
    }

    @Transactional
    public Build transitionStatus(Long trustedUserId, Long buildId, BuildStatus newStatus) {
        Build build = getBuild(trustedUserId, buildId);
        BuildStatus currentStatus = build.getStatus();

        if (!isValidTransition(currentStatus, newStatus)) {
            throw new IllegalStateException("Invalid build status transition from " + currentStatus + " to " + newStatus);
        }

        build.setStatus(newStatus);
        Instant now = Instant.now();

        if (newStatus == BuildStatus.BUILDING && build.getStartedAt() == null) {
            build.setStartedAt(now);
        } else if (isTerminal(newStatus)) {
            if (build.getStartedAt() == null) {
                build.setStartedAt(now);
            }
            build.setCompletedAt(now);
            long seconds = Duration.between(build.getStartedAt(), now).toSeconds();
            build.setDurationSeconds((int) Math.max(0, seconds));

            // Synchronize parent pipeline status upon build completion
            Pipeline pipeline = build.getPipeline();
            if (newStatus == BuildStatus.SUCCESS) {
                pipeline.setStatus(PipelineStatus.SUCCESS);
            } else if (newStatus == BuildStatus.FAILED || newStatus == BuildStatus.ABORTED || newStatus == BuildStatus.UNCERTAIN) {
                pipeline.setStatus(PipelineStatus.FAILED);
            }
            pipelineRepository.save(pipeline);
        }

        Build saved = buildRepository.save(build);
        publishStatusEventSafely(trustedUserId, buildId, newStatus, null);
        return saved;
    }

    @Transactional
    public Build updateJenkinsBuildNumber(Long trustedUserId, Long buildId, Integer jenkinsBuildNumber) {
        Build build = getBuild(trustedUserId, buildId);
        build.setJenkinsBuildNumber(jenkinsBuildNumber);
        return buildRepository.save(build);
    }

    @Transactional
    public Build updateImageTag(Long trustedUserId, Long buildId, String imageTag) {
        Build build = getBuild(trustedUserId, buildId);
        build.setImageTag(imageTag);
        return buildRepository.save(build);
    }

    @Transactional
    public Build updateLogStorageUri(Long trustedUserId, Long buildId, String logStorageUri) {
        Build build = getBuild(trustedUserId, buildId);
        build.setLogStorageUri(logStorageUri);
        return buildRepository.save(build);
    }

    private boolean isValidTransition(BuildStatus current, BuildStatus target) {
        if (current == target) {
            return true;
        }
        return switch (current) {
            case PENDING -> target == BuildStatus.TRIGGERING || target == BuildStatus.QUEUED || target == BuildStatus.BUILDING || target == BuildStatus.ABORTED || target == BuildStatus.FAILED;
            case TRIGGERING -> target == BuildStatus.QUEUED || target == BuildStatus.BUILDING || target == BuildStatus.SUCCESS || target == BuildStatus.FAILED || target == BuildStatus.UNCERTAIN || target == BuildStatus.ABORTED || target == BuildStatus.CANCELLATION_REQUESTED;
            case QUEUED -> target == BuildStatus.BUILDING || target == BuildStatus.ABORTED || target == BuildStatus.FAILED || target == BuildStatus.CANCELLATION_REQUESTED;
            case BUILDING -> target == BuildStatus.SUCCESS || target == BuildStatus.FAILED || target == BuildStatus.ABORTED || target == BuildStatus.UNCERTAIN || target == BuildStatus.CANCELLATION_REQUESTED;
            case CANCELLATION_REQUESTED -> target == BuildStatus.ABORTED || target == BuildStatus.UNCERTAIN || target == BuildStatus.FAILED || target == BuildStatus.SUCCESS || target == BuildStatus.BUILDING || target == BuildStatus.QUEUED;
            case UNCERTAIN -> target == BuildStatus.SUCCESS || target == BuildStatus.FAILED || target == BuildStatus.ABORTED;
            case SUCCESS, FAILED, ABORTED -> false;
        };
    }

    private boolean isTerminal(BuildStatus status) {
        return status == BuildStatus.SUCCESS || status == BuildStatus.FAILED || status == BuildStatus.ABORTED || status == BuildStatus.UNCERTAIN;
    }

    private void publishStatusEventSafely(Long trustedUserId, Long buildId, BuildStatus status, String diagnostic) {
        if (eventPublisher == null) return;
        try {
            Map<String, Object> data = new HashMap<>();
            data.put("buildId", buildId);
            data.put("status", status.name());
            if (diagnostic != null && !diagnostic.isBlank()) {
                data.put("diagnostic", diagnostic);
            }
            eventPublisher.publishEvent(new InternalBuildDomainEvent(
                    trustedUserId, buildId, BuildEventType.BUILD_STATUS_CHANGED, data));
        } catch (Exception ignored) {
        }
    }
}

