package com.platform.cicd.build.orchestration;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStage;
import com.platform.cicd.build.BuildStageRepository;
import com.platform.cicd.build.BuildStageStatus;
import com.platform.cicd.build.event.BuildEventType;
import com.platform.cicd.build.event.InternalBuildDomainEvent;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Service responsible for coordinating ordered build stages in the orchestration pipeline.
 *
 * <p>Key Guarantees:
 * <ul>
 *   <li>Enforces tenant ownership before stage initialization or transition.</li>
 *   <li>Guarantees deterministic, 1-based stage ordering.</li>
 *   <li>Idempotent initialization: if stages already exist for a build, preserves existing records.</li>
 *   <li>Uses short, isolated transactions (REQUIRES_NEW) to prevent holding locks during external tasks.</li>
 *   <li>Tracks stage durations, start/completion timestamps, and error messages without secret leakage.</li>
 * </ul>
 */
@Service
@Slf4j
public class BuildStageExecutionCoordinator {

    public static final List<String> STANDARD_STAGES = List.of(
            "VALIDATION",
            "WORKSPACE_PREPARATION",
            "BUILD",
            "FINALIZATION"
    );

    /**
     * Resolves the ordered list of CI/CD stages configured for a given pipeline.
     * Only includes stages that are actually configured on the pipeline.
     */
    public static List<String> resolveConfiguredStageNames(com.platform.cicd.pipeline.Pipeline pipeline) {
        if (pipeline == null || (pipeline.getDetectedTechnology() == null
                && pipeline.getInstallCommand() == null
                && pipeline.getBuildCommand() == null
                && pipeline.getTestCommand() == null
                && pipeline.getDockerImageName() == null)) {
            return STANDARD_STAGES;
        }
        List<String> stages = new ArrayList<>();
        stages.add("Source Checkout");
        if (pipeline.getInstallCommand() != null && !pipeline.getInstallCommand().isBlank()) {
            stages.add("Dependency Installation");
        }
        if (pipeline.getBuildCommand() != null && !pipeline.getBuildCommand().isBlank()) {
            stages.add("Build");
        }
        if (pipeline.getTestCommand() != null && !pipeline.getTestCommand().isBlank()) {
            stages.add("Automated Testing");
        }
        if (pipeline.getDockerImageName() != null && !pipeline.getDockerImageName().isBlank()) {
            stages.add("Docker Build");
            stages.add("Image Validation");
        }
        if (Boolean.TRUE.equals(pipeline.getRequireApproval())) {
            stages.add("Deployment Approval");
        }
        if (Boolean.TRUE.equals(pipeline.getAutoDeployEnabled())) {
            stages.add("Deployment");
        }
        return stages;
    }

    private final BuildStageRepository buildStageRepository;
    private final BuildRepository buildRepository;
    private final ApplicationEventPublisher eventPublisher;

    @Autowired
    public BuildStageExecutionCoordinator(BuildStageRepository buildStageRepository,
                                         BuildRepository buildRepository,
                                         ApplicationEventPublisher eventPublisher) {
        this.buildStageRepository = buildStageRepository;
        this.buildRepository = buildRepository;
        this.eventPublisher = eventPublisher;
    }

    public BuildStageExecutionCoordinator(BuildStageRepository buildStageRepository,
                                         BuildRepository buildRepository) {
        this(buildStageRepository, buildRepository, null);
    }

    /**
     * Initializes the ordered stages for a build if not already initialized.
     *
     * @param trustedUserId Authenticated tenant user ID owning the build
     * @param buildId ID of the build
     * @param stageNames List of ordered stage names, or null/empty to use default standard stages
     * @return List of initialized stages in ascending order
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<BuildStage> initializeStages(Long trustedUserId, Long buildId, List<String> stageNames) {
        if (trustedUserId == null || trustedUserId <= 0) {
            throw new IllegalArgumentException("Invalid trustedUserId: " + trustedUserId);
        }
        if (buildId == null || buildId <= 0) {
            throw new IllegalArgumentException("Invalid buildId: " + buildId);
        }

        Build build = buildRepository.findByIdAndUserId(buildId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Build not found or tenant access denied for build ID: " + buildId));

        // Check if stages already exist (idempotent initialization)
        List<BuildStage> existing = buildStageRepository.findByBuildIdAndBuildUserIdOrderByStageOrderAsc(buildId, trustedUserId);
        if (!existing.isEmpty()) {
            log.debug("Stages already initialized for build ID {}: {} stage(s) present", buildId, existing.size());
            return existing;
        }

        List<String> effectiveNames = (stageNames != null && !stageNames.isEmpty())
                ? stageNames
                : STANDARD_STAGES;

        List<BuildStage> createdStages = new ArrayList<>(effectiveNames.size());
        int order = 1;
        for (String name : effectiveNames) {
            if (name == null || name.isBlank()) {
                throw new IllegalArgumentException("Stage name cannot be null or blank");
            }
            BuildStage stage = BuildStage.builder()
                    .build(build)
                    .stageName(name.trim())
                    .stageOrder(order++)
                    .status(BuildStageStatus.PENDING)
                    .build();
            createdStages.add(buildStageRepository.save(stage));
        }

        log.info("Initialized {} stage(s) for build ID {}", createdStages.size(), buildId);
        return createdStages;
    }

    /**
     * Retrieves all stages for a build in deterministic order.
     */
    @Transactional(readOnly = true)
    public List<BuildStage> getStagesForBuild(Long trustedUserId, Long buildId) {
        if (trustedUserId == null || buildId == null) {
            return Collections.emptyList();
        }
        if (!buildRepository.findByIdAndUserId(buildId, trustedUserId).isPresent()) {
            throw new ResourceNotFoundException("Build not found or tenant access denied for build ID: " + buildId);
        }
        return buildStageRepository.findByBuildIdAndBuildUserIdOrderByStageOrderAsc(buildId, trustedUserId);
    }

    /**
     * Starts a stage: transitions from PENDING to RUNNING and records startedAt timestamp.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public BuildStage startStage(Long trustedUserId, Long buildId, Integer stageOrder) {
        BuildStage stage = getStageByOrder(trustedUserId, buildId, stageOrder);

        if (stage.getStatus() == BuildStageStatus.RUNNING) {
            return stage; // Idempotent start
        }

        if (stage.getStatus() != BuildStageStatus.PENDING) {
            throw new IllegalStateException("Cannot start stage " + stage.getStageName() + " (order " + stageOrder +
                    ") in status " + stage.getStatus());
        }

        stage.setStatus(BuildStageStatus.RUNNING);
        stage.setStartedAt(Instant.now());
        BuildStage saved = buildStageRepository.save(stage);
        publishStageEventSafely(trustedUserId, buildId, saved, BuildEventType.STAGE_STARTED);
        return saved;
    }

    /**
     * Completes a stage successfully: transitions to SUCCESS, computes duration.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public BuildStage completeStageSuccess(Long trustedUserId, Long buildId, Integer stageOrder) {
        BuildStage stage = getStageByOrder(trustedUserId, buildId, stageOrder);

        if (stage.getStatus() == BuildStageStatus.SUCCESS) {
            return stage; // Idempotent completion
        }

        if (stage.getStatus() != BuildStageStatus.RUNNING && stage.getStatus() != BuildStageStatus.PENDING) {
            throw new IllegalStateException("Cannot complete stage " + stage.getStageName() + " (order " + stageOrder +
                    ") in status " + stage.getStatus());
        }

        Instant now = Instant.now();
        if (stage.getStartedAt() == null) {
            stage.setStartedAt(now);
        }
        stage.setStatus(BuildStageStatus.SUCCESS);
        stage.setCompletedAt(now);
        long seconds = Duration.between(stage.getStartedAt(), now).toSeconds();
        stage.setDurationSeconds((int) Math.max(0, seconds));

        BuildStage saved = buildStageRepository.save(stage);
        publishStageEventSafely(trustedUserId, buildId, saved, BuildEventType.STAGE_COMPLETED);
        return saved;
    }

    /**
     * Marks a stage as FAILED with diagnostic error message.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public BuildStage completeStageFailure(Long trustedUserId, Long buildId, Integer stageOrder, String errorMessage) {
        BuildStage stage = getStageByOrder(trustedUserId, buildId, stageOrder);

        if (stage.getStatus() == BuildStageStatus.FAILED) {
            return stage; // Idempotent failure
        }

        Instant now = Instant.now();
        if (stage.getStartedAt() == null) {
            stage.setStartedAt(now);
        }
        stage.setStatus(BuildStageStatus.FAILED);
        stage.setCompletedAt(now);
        long seconds = Duration.between(stage.getStartedAt(), now).toSeconds();
        stage.setDurationSeconds((int) Math.max(0, seconds));
        if (errorMessage != null && !errorMessage.isBlank()) {
            stage.setErrorMessage(sanitizeDiagnostics(errorMessage));
        }

        BuildStage saved = buildStageRepository.save(stage);
        publishStageEventSafely(trustedUserId, buildId, saved, BuildEventType.STAGE_FAILED);
        return saved;
    }

    /**
     * Skips remaining stages if a previous stage failed or build was aborted.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public BuildStage skipStage(Long trustedUserId, Long buildId, Integer stageOrder) {
        BuildStage stage = getStageByOrder(trustedUserId, buildId, stageOrder);

        if (stage.getStatus() == BuildStageStatus.SKIPPED) {
            return stage;
        }

        if (stage.getStatus() != BuildStageStatus.PENDING) {
            throw new IllegalStateException("Cannot skip stage " + stage.getStageName() + " in status " + stage.getStatus());
        }

        stage.setStatus(BuildStageStatus.SKIPPED);
        stage.setCompletedAt(Instant.now());
        stage.setDurationSeconds(0);
        BuildStage saved = buildStageRepository.save(stage);
        publishStageEventSafely(trustedUserId, buildId, saved, BuildEventType.STAGE_SKIPPED);
        return saved;
    }

    /**
     * Checks whether a specific stage has already been completed, failed, or skipped.
     */
    @Transactional(readOnly = true)
    public boolean isStageCompleted(Long trustedUserId, Long buildId, Integer stageOrder) {
        if (trustedUserId == null || buildId == null || stageOrder == null) {
            return false;
        }
        return buildStageRepository.findByBuildIdAndBuildUserIdAndStageOrder(buildId, trustedUserId, stageOrder)
                .map(stage -> stage.getStatus() == BuildStageStatus.SUCCESS ||
                              stage.getStatus() == BuildStageStatus.FAILED ||
                              stage.getStatus() == BuildStageStatus.SKIPPED)
                .orElse(false);
    }

    /**
     * Retrieves a stage record by its 1-based order within the build.
     */
    @Transactional(readOnly = true)
    public Optional<BuildStage> getStage(Long trustedUserId, Long buildId, Integer stageOrder) {
        if (trustedUserId == null || buildId == null || stageOrder == null) {
            return Optional.empty();
        }
        return buildStageRepository.findByBuildIdAndBuildUserIdAndStageOrder(buildId, trustedUserId, stageOrder);
    }

    private BuildStage getStageByOrder(Long trustedUserId, Long buildId, Integer stageOrder) {
        if (trustedUserId == null || buildId == null || stageOrder == null) {
            throw new IllegalArgumentException("Parameters trustedUserId, buildId, and stageOrder must not be null");
        }
        return buildStageRepository.findByBuildIdAndBuildUserIdAndStageOrder(buildId, trustedUserId, stageOrder)
                .orElseThrow(() -> new ResourceNotFoundException("Stage order " + stageOrder +
                        " not found or tenant access denied for build ID: " + buildId));
    }

    private String sanitizeDiagnostics(String error) {
        return com.platform.cicd.common.SecureLogSanitizer.sanitize(error);
    }

    private void publishStageEventSafely(Long trustedUserId, Long buildId, BuildStage stage, BuildEventType eventType) {
        if (eventPublisher == null || stage == null) return;
        try {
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
                data.put("errorMessage", stage.getErrorMessage());
            }

            eventPublisher.publishEvent(new InternalBuildDomainEvent(trustedUserId, buildId, eventType, data));
        } catch (Exception e) {
            log.debug("Non-blocking failure to publish internal stage event for build ID {}: {}", buildId, e.getMessage());
        }
    }
}

