package com.platform.cicd.build.orchestration;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStage;
import com.platform.cicd.build.BuildStageRepository;
import com.platform.cicd.build.BuildStageStatus;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class BuildStageExecutionCoordinatorTest {

    private BuildStageRepository stageRepo;
    private BuildRepository buildRepo;
    private BuildStageExecutionCoordinator coordinator;

    private User testUser;
    private Repository testRepo;
    private Pipeline testPipeline;
    private Build testBuild;

    @BeforeEach
    void setUp() {
        stageRepo = mock(BuildStageRepository.class);
        buildRepo = mock(BuildRepository.class);
        coordinator = new BuildStageExecutionCoordinator(stageRepo, buildRepo);

        testUser = User.builder().id(1L).email("user@example.com").build();
        testRepo = Repository.builder().id(10L).user(testUser).ownerName("org").repoName("repo").build();
        testPipeline = Pipeline.builder().id(20L).user(testUser).repository(testRepo).name("ci").build();
        testBuild = Build.builder().id(100L).user(testUser).repository(testRepo).pipeline(testPipeline).build();
    }

    @Test
    @DisplayName("1. Initialize standard stages when none exist")
    void shouldInitializeStandardStages() {
        when(buildRepo.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(testBuild));
        when(stageRepo.findByBuildIdAndBuildUserIdOrderByStageOrderAsc(100L, 1L)).thenReturn(Collections.emptyList());
        when(stageRepo.save(any(BuildStage.class))).thenAnswer(invocation -> invocation.getArgument(0));

        List<BuildStage> stages = coordinator.initializeStages(1L, 100L, null);

        assertThat(stages).hasSize(4);
        assertThat(stages.get(0).getStageName()).isEqualTo("VALIDATION");
        assertThat(stages.get(0).getStageOrder()).isEqualTo(1);
        assertThat(stages.get(0).getStatus()).isEqualTo(BuildStageStatus.PENDING);

        assertThat(stages.get(1).getStageName()).isEqualTo("WORKSPACE_PREPARATION");
        assertThat(stages.get(1).getStageOrder()).isEqualTo(2);

        assertThat(stages.get(2).getStageName()).isEqualTo("BUILD");
        assertThat(stages.get(2).getStageOrder()).isEqualTo(3);

        assertThat(stages.get(3).getStageName()).isEqualTo("FINALIZATION");
        assertThat(stages.get(3).getStageOrder()).isEqualTo(4);

        verify(stageRepo, times(4)).save(any(BuildStage.class));
    }

    @Test
    @DisplayName("2. Idempotent initialization: returns existing stages if already present")
    void shouldReturnExistingStagesOnDuplicateInitialization() {
        BuildStage existingStage = BuildStage.builder()
                .id(501L)
                .build(testBuild)
                .stageName("CUSTOM")
                .stageOrder(1)
                .status(BuildStageStatus.PENDING)
                .build();

        when(buildRepo.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(testBuild));
        when(stageRepo.findByBuildIdAndBuildUserIdOrderByStageOrderAsc(100L, 1L)).thenReturn(List.of(existingStage));

        List<BuildStage> stages = coordinator.initializeStages(1L, 100L, null);

        assertThat(stages).hasSize(1);
        assertThat(stages.get(0).getId()).isEqualTo(501L);
        verify(stageRepo, never()).save(any());
    }

    @Test
    @DisplayName("3. Reject cross-tenant or nonexistent build during stage initialization")
    void shouldRejectCrossTenantBuild() {
        when(buildRepo.findByIdAndUserId(100L, 2L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> coordinator.initializeStages(2L, 100L, null))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessageContaining("Build not found or tenant access denied");
    }

    @Test
    @DisplayName("4. Stage lifecycle progression: PENDING -> RUNNING -> SUCCESS with duration")
    void shouldProgressStageToSuccess() {
        BuildStage stage = BuildStage.builder()
                .id(10L)
                .build(testBuild)
                .stageName("BUILD")
                .stageOrder(1)
                .status(BuildStageStatus.PENDING)
                .build();

        when(stageRepo.findByBuildIdAndBuildUserIdAndStageOrder(100L, 1L, 1)).thenReturn(Optional.of(stage));
        when(stageRepo.save(any(BuildStage.class))).thenAnswer(invocation -> invocation.getArgument(0));

        // 1. Start stage
        BuildStage runningStage = coordinator.startStage(1L, 100L, 1);
        assertThat(runningStage.getStatus()).isEqualTo(BuildStageStatus.RUNNING);
        assertThat(runningStage.getStartedAt()).isNotNull();

        // 2. Complete stage success
        BuildStage completedStage = coordinator.completeStageSuccess(1L, 100L, 1);
        assertThat(completedStage.getStatus()).isEqualTo(BuildStageStatus.SUCCESS);
        assertThat(completedStage.getCompletedAt()).isNotNull();
        assertThat(completedStage.getDurationSeconds()).isGreaterThanOrEqualTo(0);
    }

    @Test
    @DisplayName("5. Stage failure records error message and sanitized diagnostics")
    void shouldRecordStageFailureWithDiagnostics() {
        BuildStage stage = BuildStage.builder()
                .id(10L)
                .build(testBuild)
                .stageName("BUILD")
                .stageOrder(1)
                .status(BuildStageStatus.RUNNING)
                .startedAt(Instant.now().minusSeconds(5))
                .build();

        when(stageRepo.findByBuildIdAndBuildUserIdAndStageOrder(100L, 1L, 1)).thenReturn(Optional.of(stage));
        when(stageRepo.save(any(BuildStage.class))).thenAnswer(invocation -> invocation.getArgument(0));

        BuildStage failed = coordinator.completeStageFailure(1L, 100L, 1, "Failed with token=secret123 and code 1");

        assertThat(failed.getStatus()).isEqualTo(BuildStageStatus.FAILED);
        assertThat(failed.getCompletedAt()).isNotNull();
        assertThat(failed.getDurationSeconds()).isGreaterThanOrEqualTo(5);
        assertThat(failed.getErrorMessage()).doesNotContain("secret123");
        assertThat(failed.getErrorMessage()).contains("token=***");
    }

    @Test
    @DisplayName("6. Invalid stage transitions are rejected")
    void shouldRejectInvalidStageTransitions() {
        BuildStage completed = BuildStage.builder()
                .id(10L)
                .build(testBuild)
                .stageName("BUILD")
                .stageOrder(1)
                .status(BuildStageStatus.SUCCESS)
                .build();

        when(stageRepo.findByBuildIdAndBuildUserIdAndStageOrder(100L, 1L, 1)).thenReturn(Optional.of(completed));

        assertThatThrownBy(() -> coordinator.startStage(1L, 100L, 1))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Cannot start stage BUILD (order 1) in status SUCCESS");
    }

    @Test
    @DisplayName("7. Skip stage transitions PENDING stages to SKIPPED")
    void shouldSkipStageSuccessfully() {
        BuildStage pending = BuildStage.builder()
                .id(10L)
                .build(testBuild)
                .stageName("FINALIZATION")
                .stageOrder(4)
                .status(BuildStageStatus.PENDING)
                .build();

        when(stageRepo.findByBuildIdAndBuildUserIdAndStageOrder(100L, 1L, 4)).thenReturn(Optional.of(pending));
        when(stageRepo.save(any(BuildStage.class))).thenAnswer(invocation -> invocation.getArgument(0));

        BuildStage skipped = coordinator.skipStage(1L, 100L, 4);

        assertThat(skipped.getStatus()).isEqualTo(BuildStageStatus.SKIPPED);
        assertThat(skipped.getDurationSeconds()).isEqualTo(0);
    }
}

