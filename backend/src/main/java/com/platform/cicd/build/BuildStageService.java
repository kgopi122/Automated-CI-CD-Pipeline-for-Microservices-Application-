package com.platform.cicd.build;

import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

@Service
@RequiredArgsConstructor
public class BuildStageService {

    private final BuildStageRepository buildStageRepository;
    private final BuildRepository buildRepository;

    @Transactional
    public BuildStage createStage(Long trustedUserId, Long buildId, String stageName, Integer stageOrder) {
        if (stageName == null || stageName.isBlank()) {
            throw new IllegalArgumentException("Stage name cannot be empty");
        }
        if (stageOrder == null || stageOrder < 1) {
            throw new IllegalArgumentException("Stage order must be a positive integer");
        }

        Build build = buildRepository.findByIdAndUserId(buildId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Build not found with id: " + buildId));

        if (buildStageRepository.findByBuildIdAndStageOrder(buildId, stageOrder).isPresent()) {
            throw new ResourceConflictException("Stage order " + stageOrder + " already exists for build id: " + buildId);
        }

        BuildStage stage = BuildStage.builder()
                .build(build)
                .stageName(stageName.trim())
                .stageOrder(stageOrder)
                .status(BuildStageStatus.PENDING)
                .build();

        return buildStageRepository.save(stage);
    }

    @Transactional(readOnly = true)
    public List<BuildStage> getStagesByBuild(Long trustedUserId, Long buildId) {
        if (!buildRepository.findByIdAndUserId(buildId, trustedUserId).isPresent()) {
            throw new ResourceNotFoundException("Build not found with id: " + buildId);
        }
        return buildStageRepository.findByBuildIdAndBuildUserIdOrderByStageOrderAsc(buildId, trustedUserId);
    }

    @Transactional
    public BuildStage transitionStageStatus(Long trustedUserId, Long stageId, BuildStageStatus newStatus, String errorMessage) {
        BuildStage stage = buildStageRepository.findById(stageId)
                .orElseThrow(() -> new ResourceNotFoundException("Build stage not found with id: " + stageId));

        // Enforce build ownership
        if (!stage.getBuild().getUser().getId().equals(trustedUserId)) {
            throw new ResourceNotFoundException("Build stage not found with id: " + stageId);
        }

        BuildStageStatus currentStatus = stage.getStatus();
        if (!isValidStageTransition(currentStatus, newStatus)) {
            throw new IllegalStateException("Invalid stage status transition from " + currentStatus + " to " + newStatus);
        }

        stage.setStatus(newStatus);
        Instant now = Instant.now();

        if (newStatus == BuildStageStatus.RUNNING && stage.getStartedAt() == null) {
            stage.setStartedAt(now);
        } else if (isTerminalStage(newStatus)) {
            if (stage.getStartedAt() == null) {
                stage.setStartedAt(now);
            }
            stage.setCompletedAt(now);
            long seconds = Duration.between(stage.getStartedAt(), now).toSeconds();
            stage.setDurationSeconds((int) Math.max(0, seconds));
            if (errorMessage != null && !errorMessage.isBlank()) {
                stage.setErrorMessage(errorMessage.trim());
            }
        }

        return buildStageRepository.save(stage);
    }

    private boolean isValidStageTransition(BuildStageStatus current, BuildStageStatus target) {
        if (current == target) {
            return true;
        }
        return switch (current) {
            case PENDING -> target == BuildStageStatus.RUNNING || target == BuildStageStatus.SKIPPED;
            case RUNNING -> target == BuildStageStatus.SUCCESS || target == BuildStageStatus.FAILED;
            case SUCCESS, FAILED, SKIPPED -> false;
        };
    }

    private boolean isTerminalStage(BuildStageStatus status) {
        return status == BuildStageStatus.SUCCESS || status == BuildStageStatus.FAILED || status == BuildStageStatus.SKIPPED;
    }
}

