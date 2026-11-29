package com.platform.cicd.build.orchestration;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildService;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.build.log.BuildLogCollector;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BuildFinalizationRegressionTest {

    @Mock
    private BuildRepository buildRepository;
    @Mock
    private BuildService buildService;
    @Mock
    private BuildExecutionAdapterRegistry adapterRegistry;
    @Mock
    private BuildStageExecutionCoordinator stageCoordinator;
    @Mock
    private BuildLogCollector logCollector;
    @Mock
    private BuildExecutionAdapter jenkinsAdapter;

    private DefaultBuildOrchestrationEngine engine;
    private User user;
    private Repository repository;
    private Pipeline pipeline;

    @BeforeEach
    void setUp() {
        engine = new DefaultBuildOrchestrationEngine(
                buildRepository,
                buildService,
                null,
                adapterRegistry,
                stageCoordinator,
                logCollector,
                "JENKINS"
        );

        user = User.builder().id(70L).username("gsai").build();
        repository = Repository.builder().id(113L).user(user).ownerName("kgopi122").repoName("app").build();
        pipeline = Pipeline.builder().id(97L).user(user).repository(repository).name("app-ci").build();
    }

    @Test
    @DisplayName("Failed build finalization must persist FAILED status without stale PENDING overwrite")
    void testFailedBuildFinalizationDoesNotOverwriteWithStalePending() {
        Build stalePendingBuild = Build.builder()
                .id(330L)
                .buildNumber(1)
                .user(user)
                .repository(repository)
                .pipeline(pipeline)
                .branch("main")
                .commitHash("0123456789abcdef0123456789abcdef01234567")
                .status(BuildStatus.PENDING)
                .build();

        Build transitionedFailedBuild = Build.builder()
                .id(330L)
                .buildNumber(1)
                .user(user)
                .repository(repository)
                .pipeline(pipeline)
                .branch("main")
                .commitHash("0123456789abcdef0123456789abcdef01234567")
                .status(BuildStatus.FAILED)
                .startedAt(Instant.now())
                .completedAt(Instant.now())
                .build();

        when(buildRepository.findByIdAndUserId(330L, 70L))
                .thenReturn(Optional.of(stalePendingBuild))
                .thenReturn(Optional.of(stalePendingBuild))
                .thenReturn(Optional.of(transitionedFailedBuild));
        when(stageCoordinator.isStageCompleted(70L, 330L, 4)).thenReturn(false);
        when(stageCoordinator.isStageCompleted(70L, 330L, 1)).thenReturn(false);
        when(adapterRegistry.getAdapter(BuildEngineType.JENKINS)).thenReturn(Optional.of(jenkinsAdapter));
        when(jenkinsAdapter.isAvailable()).thenReturn(false);
        when(buildService.transitionStatus(70L, 330L, BuildStatus.FAILED)).thenReturn(transitionedFailedBuild);
        when(buildRepository.save(any(Build.class))).thenAnswer(inv -> inv.getArgument(0));

        BuildExecutionResult result = engine.orchestrateBuild(70L, 330L);

        assertEquals(BuildStatus.FAILED, result.getFinalStatus());
        ArgumentCaptor<Build> savedCaptor = ArgumentCaptor.forClass(Build.class);
        verify(buildRepository).save(savedCaptor.capture());
        assertEquals(BuildStatus.FAILED, savedCaptor.getValue().getStatus());
        assertTrue(savedCaptor.getValue().getErrorMessage().contains("JENKINS is unavailable or unverified"));
        verify(stageCoordinator).completeStageSuccess(70L, 330L, 4);
    }

    @Test
    @DisplayName("Successful build finalization must persist SUCCESS status and image tag")
    void testSuccessfulBuildFinalizationPersistsSuccess() {
        Build building = Build.builder()
                .id(331L)
                .buildNumber(2)
                .user(user)
                .repository(repository)
                .pipeline(pipeline)
                .branch("main")
                .commitHash("def456")
                .status(BuildStatus.BUILDING)
                .startedAt(Instant.now())
                .build();

        Build succeeded = Build.builder()
                .id(331L)
                .buildNumber(2)
                .user(user)
                .repository(repository)
                .pipeline(pipeline)
                .branch("main")
                .commitHash("def456")
                .status(BuildStatus.SUCCESS)
                .imageTag("kgopi122/app:v1")
                .completedAt(Instant.now())
                .build();

        when(buildRepository.findByIdAndUserId(331L, 70L)).thenReturn(Optional.of(building));
        when(buildService.transitionStatus(70L, 331L, BuildStatus.SUCCESS)).thenReturn(succeeded);
        when(buildService.updateImageTag(70L, 331L, "kgopi122/app:v1")).thenReturn(succeeded);

        BuildExecutionResult terminal = BuildExecutionResult.builder()
                .buildId(331L)
                .finalStatus(BuildStatus.SUCCESS)
                .engineType(BuildEngineType.JENKINS)
                .imageTag("kgopi122/app:v1")
                .startedAt(Instant.now())
                .completedAt(Instant.now())
                .build();

        BuildExecutionResult result = engine.completeBuildExecution(70L, 331L, terminal);

        assertEquals(BuildStatus.SUCCESS, result.getFinalStatus());
        assertEquals("kgopi122/app:v1", result.getImageTag());
        verify(buildService).transitionStatus(70L, 331L, BuildStatus.SUCCESS);
        verify(stageCoordinator).completeStageSuccess(70L, 331L, 4);
    }

    @Test
    @DisplayName("Cancelled/Aborted build finalization must preserve ABORTED status when saving error message")
    void testAbortedBuildFinalizationPreservesStatus() {
        Build pending = Build.builder()
                .id(332L)
                .user(user)
                .repository(repository)
                .pipeline(pipeline)
                .status(BuildStatus.PENDING)
                .build();

        Build aborted = Build.builder()
                .id(332L)
                .user(user)
                .repository(repository)
                .pipeline(pipeline)
                .status(BuildStatus.ABORTED)
                .build();

        when(buildRepository.findByIdAndUserId(332L, 70L))
                .thenReturn(Optional.of(pending))
                .thenReturn(Optional.of(pending))
                .thenReturn(Optional.of(aborted));
        when(buildService.transitionStatus(70L, 332L, BuildStatus.ABORTED)).thenReturn(aborted);
        when(buildRepository.save(any(Build.class))).thenAnswer(inv -> inv.getArgument(0));

        BuildExecutionResult terminal = BuildExecutionResult.aborted(332L, BuildEngineType.JENKINS, Instant.now(), "Cancelled by user");
        BuildExecutionResult result = engine.completeBuildExecution(70L, 332L, terminal);

        assertEquals(BuildStatus.ABORTED, result.getFinalStatus());
        ArgumentCaptor<Build> savedCaptor = ArgumentCaptor.forClass(Build.class);
        verify(buildRepository).save(savedCaptor.capture());
        assertEquals(BuildStatus.ABORTED, savedCaptor.getValue().getStatus());
    }

    @Test
    @DisplayName("Already-finalized build must be reconciled without repeating stages or invoking adapter")
    void testAlreadyFinalizedBuildIsNotReExecuted() {
        Build stuckPending = Build.builder()
                .id(330L)
                .buildNumber(1)
                .user(user)
                .repository(repository)
                .pipeline(pipeline)
                .status(BuildStatus.PENDING)
                .errorMessage("Build execution engine JENKINS is unavailable or unverified")
                .build();

        Build reconciledFailed = Build.builder()
                .id(330L)
                .buildNumber(1)
                .user(user)
                .repository(repository)
                .pipeline(pipeline)
                .status(BuildStatus.FAILED)
                .errorMessage("Build execution engine JENKINS is unavailable or unverified")
                .build();

        when(buildRepository.findByIdAndUserId(330L, 70L)).thenReturn(Optional.of(stuckPending));
        when(stageCoordinator.isStageCompleted(70L, 330L, 4)).thenReturn(true);
        when(buildService.transitionStatus(70L, 330L, BuildStatus.FAILED)).thenReturn(reconciledFailed);

        BuildExecutionResult result = engine.orchestrateBuild(70L, 330L);

        assertEquals(BuildStatus.FAILED, result.getFinalStatus());
        verify(stageCoordinator, never()).startStage(any(), any(), eq(1));
        verify(adapterRegistry, never()).getAdapter(any());
    }
}
