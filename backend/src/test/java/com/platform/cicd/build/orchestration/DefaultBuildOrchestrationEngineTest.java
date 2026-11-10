package com.platform.cicd.build.orchestration;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildService;
import com.platform.cicd.build.BuildStageStatus;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.build.log.BuildLogCollector;
import com.platform.cicd.build.log.BuildLogStreamType;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.docker.resource.BuildAdmissionGate;
import com.platform.cicd.docker.resource.BuildConcurrencyLimiter;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class DefaultBuildOrchestrationEngineTest {

    private static final String VALID_SHA = "a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6e7f8a9b0";

    private BuildRepository buildRepository;
    private BuildService buildService;
    private BuildAdmissionGate admissionGate;
    private BuildConcurrencyLimiter concurrencyLimiter;
    private BuildExecutionAdapter mockAdapter;
    private BuildExecutionAdapterRegistry adapterRegistry;
    private BuildStageExecutionCoordinator stageCoordinator;
    private BuildLogCollector logCollector;
    private DefaultBuildOrchestrationEngine engine;

    private User testUser;
    private Repository testRepo;
    private Pipeline testPipeline;
    private Build testBuild;

    @BeforeEach
    void setUp() {
        buildRepository = mock(BuildRepository.class);
        buildService = mock(BuildService.class);
        admissionGate = new BuildAdmissionGate();
        admissionGate.lock("Security baseline locked");
        concurrencyLimiter = new BuildConcurrencyLimiter(3);

        mockAdapter = mock(BuildExecutionAdapter.class);
        when(mockAdapter.getEngineType()).thenReturn(BuildEngineType.DRY_RUN);
        when(mockAdapter.isAvailable()).thenReturn(true);

        adapterRegistry = new BuildExecutionAdapterRegistry(List.of(mockAdapter));
        stageCoordinator = mock(BuildStageExecutionCoordinator.class);
        logCollector = mock(BuildLogCollector.class);

        engine = new DefaultBuildOrchestrationEngine(
                buildRepository,
                buildService,
                admissionGate,
                concurrencyLimiter,
                adapterRegistry,
                stageCoordinator,
                logCollector,
                "DRY_RUN"
        );

        testUser = User.builder().id(10L).email("dev@example.com").build();
        testRepo = Repository.builder()
                .id(20L)
                .user(testUser)
                .ownerName("platform-org")
                .repoName("my-service")
                .githubRepoId(12345L)
                .build();
        testPipeline = Pipeline.builder()
                .id(30L)
                .user(testUser)
                .repository(testRepo)
                .name("main-ci")
                .build();
        testBuild = Build.builder()
                .id(100L)
                .buildNumber(1)
                .user(testUser)
                .repository(testRepo)
                .pipeline(testPipeline)
                .commitHash(VALID_SHA)
                .branch("main")
                .status(BuildStatus.PENDING)
                .build();
    }

    @Test
    @DisplayName("1. Cross-tenant or nonexistent build lookup must fail before admission evaluation")
    void shouldRejectCrossTenantOrNonexistentBuild() {
        when(buildRepository.findByIdAndUserId(999L, 10L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> engine.orchestrateBuild(10L, 999L))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessageContaining("Build not found or tenant access denied");

        verifyNoInteractions(buildService);
        verify(mockAdapter, never()).execute(any());
        verify(stageCoordinator, never()).initializeStages(anyLong(), anyLong(), any());
    }

    @Test
    @DisplayName("2. Cross-tenant repository or pipeline mismatch must be rejected")
    void shouldRejectCrossTenantPipelineOrRepoMismatch() {
        User otherUser = User.builder().id(999L).build();
        Pipeline crossTenantPipeline = Pipeline.builder()
                .id(30L)
                .user(otherUser)
                .repository(testRepo)
                .name("cross-pipe")
                .build();

        Build badBuild = Build.builder()
                .id(100L)
                .buildNumber(1)
                .user(testUser)
                .repository(testRepo)
                .pipeline(crossTenantPipeline)
                .commitHash(VALID_SHA)
                .branch("main")
                .status(BuildStatus.PENDING)
                .build();

        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(badBuild));

        assertThatThrownBy(() -> engine.orchestrateBuild(10L, 100L))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessageContaining("Pipeline not found or tenant access denied");

        verify(mockAdapter, never()).execute(any());
        verify(stageCoordinator, never()).initializeStages(anyLong(), anyLong(), any());
    }

    @Test
    @DisplayName("3. Invalid current build status must reject orchestration")
    void shouldRejectInvalidBuildStatus() {
        testBuild.setStatus(BuildStatus.SUCCESS);
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));

        assertThatThrownBy(() -> engine.orchestrateBuild(10L, 100L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cannot be orchestrated from status SUCCESS");

        verify(mockAdapter, never()).execute(any());
    }

    @Test
    @DisplayName("4. Locked admission gate blocks execution, fails stage 1, skips stages 2 and 3, but performs mandatory Stage 4 finalization")
    void shouldBlockOrchestrationWhenAdmissionGateIsLockedAndPerformFinalization() throws IOException {
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));
        assertThat(admissionGate.isAdmittingBuilds()).isFalse();

        BuildExecutionResult result = engine.orchestrateBuild(10L, 100L);

        assertThat(result.getBuildId()).isEqualTo(100L);
        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.FAILED);
        assertThat(result.isAdmissionBlocked()).isTrue();
        assertThat(result.getErrorMessage()).contains("Gate is in state LOCKED");

        // Verify stage lifecycle: stage 1 failed, stages 2 and 3 skipped, stage 4 executed
        verify(stageCoordinator).initializeStages(10L, 100L, null);
        verify(stageCoordinator).startStage(10L, 100L, 1);
        verify(stageCoordinator).completeStageFailure(eq(10L), eq(100L), eq(1), argThat(msg -> msg.contains("LOCKED")));
        verify(stageCoordinator).skipStage(10L, 100L, 2);
        verify(stageCoordinator).skipStage(10L, 100L, 3);

        // Stage 4 MUST NOT be skipped
        verify(stageCoordinator, never()).skipStage(eq(10L), eq(100L), eq(4));
        verify(stageCoordinator).startStage(10L, 100L, 4);
        verify(stageCoordinator).completeStageSuccess(10L, 100L, 4);

        // Verify log events and finalization
        verify(logCollector, atLeastOnce()).appendLog(eq(10L), eq(100L), any(), anyString(), anyString());
        verify(logCollector).finalizeLog(10L, 100L);

        // Verify status transition
        verify(buildService).transitionStatus(10L, 100L, BuildStatus.FAILED);
        verify(mockAdapter, never()).execute(any());
        verify(mockAdapter, never()).cancel(any());
    }

    @Test
    @DisplayName("5. When admission gate is READY, coordinates all 4 stages and logs successfully")
    void shouldCoordinateAllStagesWhenGateIsReady() throws IOException {
        admissionGate.transitionToReady("All security controls verified");
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));

        Instant t0 = Instant.now();
        Instant t1 = t0.plus(Duration.ofSeconds(10));
        BuildExecutionResult mockResult = BuildExecutionResult.success(
                100L,
                BuildEngineType.DRY_RUN,
                t0,
                t1,
                "ghcr.io/org/repo:1",
                "log://tenants/10/builds/100",
                Collections.emptyMap()
        );
        when(mockAdapter.execute(any(BuildExecutionContext.class))).thenReturn(mockResult);
        when(logCollector.finalizeLog(10L, 100L)).thenReturn("log://tenants/10/builds/100");

        BuildExecutionResult result = engine.orchestrateBuild(10L, 100L);

        assertThat(result.getBuildId()).isEqualTo(100L);
        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.SUCCESS);
        assertThat(result.getImageTag()).isEqualTo("ghcr.io/org/repo:1");
        assertThat(result.getLogStorageUri()).isEqualTo("log://tenants/10/builds/100");
        assertThat(result.getExecutionMetadata().get("logPersistenceStatus")).isEqualTo("COMPLETE");

        // Verify stages progression: 1, 2, 3, 4 completed success
        verify(stageCoordinator).initializeStages(10L, 100L, null);
        verify(stageCoordinator).startStage(10L, 100L, 1);
        verify(stageCoordinator).completeStageSuccess(10L, 100L, 1);
        verify(stageCoordinator).startStage(10L, 100L, 2);
        verify(stageCoordinator).completeStageSuccess(10L, 100L, 2);
        verify(stageCoordinator).startStage(10L, 100L, 3);
        verify(stageCoordinator).completeStageSuccess(10L, 100L, 3);
        verify(stageCoordinator).startStage(10L, 100L, 4);
        verify(stageCoordinator).completeStageSuccess(10L, 100L, 4);

        verify(mockAdapter).execute(argThat(ctx ->
                ctx.getBuildId().equals(100L) &&
                ctx.getTenantUserId().equals(10L) &&
                ctx.getRepositoryName().equals("platform-org/my-service") &&
                ctx.getCommitHash().equals(VALID_SHA)
        ));
        verify(buildService).transitionStatus(10L, 100L, BuildStatus.SUCCESS);
        verify(buildService).updateImageTag(10L, 100L, "ghcr.io/org/repo:1");
        verify(buildService).updateLogStorageUri(10L, 100L, "log://tenants/10/builds/100");
        verify(logCollector).finalizeLog(10L, 100L);
    }

    @Test
    @DisplayName("6. Unavailable adapter fails Stage 3, executes mandatory Stage 4 finalization, and logs error")
    void shouldFailStage3WhenAdapterIsUnavailableAndPerformFinalization() throws IOException {
        admissionGate.transitionToReady("Ready");
        when(mockAdapter.isAvailable()).thenReturn(false);
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));

        BuildExecutionResult result = engine.orchestrateBuild(10L, 100L);

        assertThat(result.getBuildId()).isEqualTo(100L);
        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.FAILED);
        assertThat(result.getErrorMessage()).contains("unavailable or unverified");

        verify(stageCoordinator).completeStageSuccess(10L, 100L, 1);
        verify(stageCoordinator).completeStageSuccess(10L, 100L, 2);
        verify(stageCoordinator).startStage(10L, 100L, 3);
        verify(stageCoordinator).completeStageFailure(eq(10L), eq(100L), eq(3), argThat(msg -> msg.contains("unavailable")));

        // Stage 4 MUST NOT be skipped
        verify(stageCoordinator, never()).skipStage(eq(10L), eq(100L), eq(4));
        verify(stageCoordinator).startStage(10L, 100L, 4);
        verify(stageCoordinator).completeStageSuccess(10L, 100L, 4);

        verify(mockAdapter, never()).execute(any());
        verify(buildService).transitionStatus(10L, 100L, BuildStatus.FAILED);
        verify(logCollector).finalizeLog(10L, 100L);
    }

    @Test
    @DisplayName("7. Unexpected adapter exception marks Stage 3 FAILED, executes mandatory Stage 4 finalization, and records diagnostics")
    void shouldHandleUnexpectedAdapterExceptionAndPerformFinalization() throws IOException {
        admissionGate.transitionToReady("Ready");
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));
        when(mockAdapter.execute(any())).thenThrow(new RuntimeException("Simulated worker error"));

        BuildExecutionResult result = engine.orchestrateBuild(10L, 100L);

        assertThat(result.getBuildId()).isEqualTo(100L);
        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.FAILED);
        assertThat(result.getErrorMessage()).contains("Simulated worker error");

        verify(stageCoordinator).completeStageFailure(eq(10L), eq(100L), eq(3), argThat(msg -> msg.contains("Simulated worker error")));

        // Stage 4 MUST NOT be skipped
        verify(stageCoordinator, never()).skipStage(eq(10L), eq(100L), eq(4));
        verify(stageCoordinator).startStage(10L, 100L, 4);
        verify(stageCoordinator).completeStageSuccess(10L, 100L, 4);

        verify(buildService).transitionStatus(10L, 100L, BuildStatus.FAILED);
        verify(logCollector).finalizeLog(10L, 100L);
    }

    @Test
    @DisplayName("8. Log append failure during an otherwise successful build preserves build SUCCESS and records diagnostic")
    void shouldPreserveBuildSuccessWithExplicitlyRecordedLogAppendFailure() throws IOException {
        admissionGate.transitionToReady("Ready");
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));

        doThrow(new IOException("Disk quota exceeded")).when(logCollector)
                .appendLog(anyLong(), anyLong(), any(), anyString(), anyString());

        BuildExecutionResult mockResult = BuildExecutionResult.success(
                100L,
                BuildEngineType.DRY_RUN,
                Instant.now(),
                Instant.now(),
                "app:v1",
                null,
                Collections.emptyMap()
        );
        when(mockAdapter.execute(any())).thenReturn(mockResult);
        when(logCollector.finalizeLog(10L, 100L)).thenReturn("log://tenants/10/builds/100");

        BuildExecutionResult result = engine.orchestrateBuild(10L, 100L);

        // Build status remains SUCCESS
        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.SUCCESS);
        assertThat(result.getLogStorageUri()).isEqualTo("log://tenants/10/builds/100");

        // Metadata explicitly tracks incomplete log persistence and sanitized diagnostic
        assertThat(result.getExecutionMetadata().get("logPersistenceStatus")).isEqualTo("INCOMPLETE");
        assertThat(result.getExecutionMetadata().get("logFailureDiagnostic")).contains("Log append incomplete: Disk quota exceeded");

        verify(stageCoordinator).completeStageSuccess(10L, 100L, 4);
        verify(buildService).transitionStatus(10L, 100L, BuildStatus.SUCCESS);
    }

    @Test
    @DisplayName("9. Log finalization failure preserves build SUCCESS, does not claim log URI, and records diagnostic")
    void shouldPreserveBuildSuccessWhenLogFinalizationFails() throws IOException {
        admissionGate.transitionToReady("Ready");
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));

        BuildExecutionResult mockResult = BuildExecutionResult.success(
                100L,
                BuildEngineType.DRY_RUN,
                Instant.now(),
                Instant.now(),
                "app:v1",
                null,
                Collections.emptyMap()
        );
        when(mockAdapter.execute(any())).thenReturn(mockResult);

        // Finalize log throws I/O error
        doThrow(new IOException("Storage service connection reset")).when(logCollector).finalizeLog(10L, 100L);

        BuildExecutionResult result = engine.orchestrateBuild(10L, 100L);

        // Original build outcome is preserved as SUCCESS
        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.SUCCESS);
        // Log storage URI is NOT claimed or set
        assertThat(result.getLogStorageUri()).isNull();
        verify(buildService, never()).updateLogStorageUri(anyLong(), anyLong(), anyString());

        // Metadata explicitly records incomplete log persistence and diagnostic
        assertThat(result.getExecutionMetadata().get("logPersistenceStatus")).isEqualTo("INCOMPLETE");
        assertThat(result.getExecutionMetadata().get("logFailureDiagnostic")).contains("Log finalization failed: Storage service connection reset");

        // Mandatory Stage 4 completes SUCCESS because required persistence succeeded
        verify(stageCoordinator).completeStageSuccess(10L, 100L, 4);
    }

    @Test
    @DisplayName("10. Mandatory finalization persistence failure marks Stage 4 FAILED and does not report build SUCCESS")
    void shouldFailBuildWhenMandatoryFinalizationPersistenceFails() {
        admissionGate.transitionToReady("Ready");
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));

        BuildExecutionResult mockResult = BuildExecutionResult.success(
                100L,
                BuildEngineType.DRY_RUN,
                Instant.now(),
                Instant.now(),
                "app:v1",
                null,
                Collections.emptyMap()
        );
        when(mockAdapter.execute(any())).thenReturn(mockResult);

        // Simulate database failure during transitionStatus in Stage 4
        doThrow(new RuntimeException("Database connection terminated during commit"))
                .when(buildService).transitionStatus(10L, 100L, BuildStatus.SUCCESS);

        BuildExecutionResult result = engine.orchestrateBuild(10L, 100L);

        // Must NOT report SUCCESS
        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.FAILED);
        assertThat(result.getErrorMessage()).contains("Mandatory persistence failed during finalization");
        assertThat(result.getExecutionMetadata().get("finalizationFailure")).contains("Database connection terminated");

        // Stage 4 is marked FAILED
        verify(stageCoordinator).completeStageFailure(eq(10L), eq(100L), eq(4),
                argThat(msg -> msg.contains("Mandatory persistence failed")));
        verify(stageCoordinator, never()).completeStageSuccess(10L, 100L, 4);
    }

    @ParameterizedTest
    @EnumSource(value = BuildStatus.class, names = {"SUCCESS", "FAILED", "ABORTED", "UNCERTAIN"})
    @DisplayName("11. Correct stage states and persisted build outcome across all terminal statuses")
    void shouldPersistCorrectBuildOutcomesAcrossTerminalStatuses(BuildStatus targetStatus) throws IOException {
        admissionGate.transitionToReady("Ready");
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));

        BuildExecutionResult mockResult = BuildExecutionResult.builder()
                .buildId(100L)
                .engineType(BuildEngineType.DRY_RUN)
                .finalStatus(targetStatus)
                .startedAt(Instant.now())
                .completedAt(Instant.now())
                .duration(Duration.ofSeconds(5))
                .errorMessage(targetStatus != BuildStatus.SUCCESS ? "Sample " + targetStatus : null)
                .build();
        when(mockAdapter.execute(any())).thenReturn(mockResult);
        when(logCollector.finalizeLog(10L, 100L)).thenReturn("log://tenants/10/builds/100");

        BuildExecutionResult result = engine.orchestrateBuild(10L, 100L);

        assertThat(result.getFinalStatus()).isEqualTo(targetStatus);

        // Stages 1 and 2 always complete
        verify(stageCoordinator).completeStageSuccess(10L, 100L, 1);
        verify(stageCoordinator).completeStageSuccess(10L, 100L, 2);

        // Stage 3 reflects execution result
        if (targetStatus == BuildStatus.SUCCESS) {
            verify(stageCoordinator).completeStageSuccess(10L, 100L, 3);
        } else {
            verify(stageCoordinator).completeStageFailure(eq(10L), eq(100L), eq(3), any());
        }

        // Stage 4 always executes and completes
        verify(stageCoordinator).startStage(10L, 100L, 4);
        verify(stageCoordinator).completeStageSuccess(10L, 100L, 4);
        verify(buildService).transitionStatus(10L, 100L, targetStatus);
    }

    @Test
    @DisplayName("12. Idempotent finalization during retries executes safely without state exceptions")
    void shouldExecuteFinalizationIdempotentlyDuringRetries() throws IOException {
        admissionGate.transitionToReady("Ready");
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));

        BuildExecutionResult mockResult = BuildExecutionResult.success(
                100L,
                BuildEngineType.DRY_RUN,
                Instant.now(),
                Instant.now(),
                "app:v1",
                null,
                Collections.emptyMap()
        );
        when(mockAdapter.execute(any())).thenReturn(mockResult);

        // Simulate Stage 4 already having been started or completed
        doThrow(new IllegalStateException("Cannot start stage FINALIZATION (order 4) in status RUNNING"))
                .when(stageCoordinator).startStage(10L, 100L, 4);

        BuildExecutionResult result = engine.orchestrateBuild(10L, 100L);

        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.SUCCESS);
        verify(buildService).transitionStatus(10L, 100L, BuildStatus.SUCCESS);
    }

    @Test
    @DisplayName("13. Production BuildAdmissionGate default instance is strictly locked")
    void productionGateShouldRemainLockedByDefault() {
        BuildAdmissionGate freshGate = new BuildAdmissionGate();
        assertThat(freshGate.isAdmittingBuilds()).isFalse();
        assertThat(freshGate.getState()).isNotEqualTo(com.platform.cicd.docker.resource.BuildAdmissionState.READY);
    }

    @Test
    @DisplayName("14. Sensitive exception details (passwords, tokens, paths, endpoints) are sanitized in logs and diagnostics")
    void shouldSanitizeSensitiveExceptionDiagnostics() {
        admissionGate.transitionToReady("Ready");
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));

        // Simulate adapter throwing sensitive error with passwords, tokens, paths, and docker endpoint
        when(mockAdapter.execute(any())).thenThrow(new RuntimeException(
                "Execution error on unix:///var/run/docker.sock: password=topSecretPass token: ghp_112233445566778899001122334455667788 at C:\\AppData\\secret.key"));

        BuildExecutionResult result = engine.orchestrateBuild(10L, 100L);

        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.FAILED);
        assertThat(result.getErrorMessage()).doesNotContain("topSecretPass");
        assertThat(result.getErrorMessage()).doesNotContain("ghp_112233445566778899001122334455667788");
        assertThat(result.getErrorMessage()).doesNotContain("C:\\AppData");
        assertThat(result.getErrorMessage()).doesNotContain("/var/run/docker.sock");
        assertThat(result.getErrorMessage()).contains("[REDACTED_DOCKER_ENDPOINT]");
        assertThat(result.getErrorMessage()).contains("[REDACTED_PATH]");

        // Stage 3 error message must also be sanitized
        verify(stageCoordinator).completeStageFailure(eq(10L), eq(100L), eq(3), argThat(msg ->
                !msg.contains("topSecretPass") &&
                !msg.contains("ghp_112233445566778899001122334455667788") &&
                !msg.contains("C:\\AppData") &&
                !msg.contains("/var/run/docker.sock")
        ));
    }

    @Test
    @DisplayName("15. Asynchronous adapter returning QUEUED hands off without premature Stage 4 finalization")
    void shouldHandOffAsynchronouslyWhenAdapterReturnsQueued() {
        admissionGate.transitionToReady("Ready");
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));

        BuildExecutionResult queuedResult = BuildExecutionResult.queued(
                100L,
                BuildEngineType.DRY_RUN,
                java.time.Instant.now(),
                42L,
                "http://jenkins:8080/queue/item/42/",
                Map.of("executionToken", "token-test")
        );
        when(mockAdapter.execute(any())).thenReturn(queuedResult);

        BuildExecutionResult result = engine.orchestrateBuild(10L, 100L);

        assertThat(result).isNotNull();
        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.QUEUED);
        assertThat(result.isTerminal()).isFalse();
        assertThat(result.isQueued()).isTrue();

        // Stages 1 and 2 completed successfully
        verify(stageCoordinator).completeStageSuccess(10L, 100L, 1);
        verify(stageCoordinator).completeStageSuccess(10L, 100L, 2);

        // Stage 3 started (RUNNING)
        verify(stageCoordinator).startStage(10L, 100L, 3);
        // Stage 3 must NOT be prematurely marked SUCCESS or FAILED
        verify(stageCoordinator, never()).completeStageSuccess(10L, 100L, 3);
        verify(stageCoordinator, never()).completeStageFailure(eq(10L), eq(100L), eq(3), anyString());

        // Stage 4 finalization must NOT run yet for asynchronous handoff
        verify(stageCoordinator, never()).startStage(10L, 100L, 4);
        verify(stageCoordinator, never()).completeStageSuccess(10L, 100L, 4);
        verify(buildService, never()).transitionStatus(anyLong(), anyLong(), any());
    }

    @Test
    @DisplayName("16. completeBuildExecution validates non-null and positive IDs and terminal result status")
    void completeBuildExecutionShouldValidateArguments() {
        BuildExecutionResult terminalSuccess = BuildExecutionResult.success(
                100L, BuildEngineType.JENKINS, Instant.now(), Instant.now(), "img:1", null, Collections.emptyMap());

        assertThatThrownBy(() -> engine.completeBuildExecution(null, 100L, terminalSuccess))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid trustedUserId");

        assertThatThrownBy(() -> engine.completeBuildExecution(0L, 100L, terminalSuccess))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid trustedUserId");

        assertThatThrownBy(() -> engine.completeBuildExecution(10L, null, terminalSuccess))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid buildId");

        assertThatThrownBy(() -> engine.completeBuildExecution(10L, -1L, terminalSuccess))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid buildId");

        assertThatThrownBy(() -> engine.completeBuildExecution(10L, 100L, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Terminal result must not be null");

        BuildExecutionResult nonTerminalQueued = BuildExecutionResult.queued(
                100L, BuildEngineType.JENKINS, Instant.now(), 55L, "http://jenkins/queue/55", Collections.emptyMap());
        assertThatThrownBy(() -> engine.completeBuildExecution(10L, 100L, nonTerminalQueued))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cannot complete build execution with non-terminal status");
    }

    @Test
    @DisplayName("17. completeBuildExecution enforces strict tenant scoping across build, pipeline, and repository")
    void completeBuildExecutionShouldEnforceTenantScoping() {
        BuildExecutionResult terminalSuccess = BuildExecutionResult.success(
                100L, BuildEngineType.JENKINS, Instant.now(), Instant.now(), "img:1", null, Collections.emptyMap());

        // Build not found or not owned by user
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.empty());
        assertThatThrownBy(() -> engine.completeBuildExecution(10L, 100L, terminalSuccess))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessageContaining("Build not found or tenant access denied");

        // Pipeline belongs to different user
        User otherUser = User.builder().id(999L).email("other@platform.com").build();
        Pipeline otherPipeline = Pipeline.builder().id(30L).user(otherUser).name("other-pipe").build();
        Build buildWithOtherPipe = Build.builder().id(100L).user(testUser).pipeline(otherPipeline).repository(testRepo).build();
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(buildWithOtherPipe));

        assertThatThrownBy(() -> engine.completeBuildExecution(10L, 100L, terminalSuccess))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessageContaining("Pipeline not found or tenant access denied");

        // Repository belongs to different user
        Repository otherRepo = Repository.builder().id(20L).user(otherUser).build();
        Build buildWithOtherRepo = Build.builder().id(100L).user(testUser).pipeline(testPipeline).repository(otherRepo).build();
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(buildWithOtherRepo));

        assertThatThrownBy(() -> engine.completeBuildExecution(10L, 100L, terminalSuccess))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessageContaining("Repository not found or tenant access denied");
    }

    @Test
    @DisplayName("18. completeBuildExecution completes Stage 3, Stage 4, transitions to SUCCESS, and releases permit")
    void completeBuildExecutionShouldCompleteSuccessAndReleasePermit() {
        testBuild.setStatus(BuildStatus.QUEUED);
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));

        // Slot is held by the in-flight build
        concurrencyLimiter.acquireSlot(100L, Duration.ofSeconds(1));
        assertThat(concurrencyLimiter.isBuildActive(100L)).isTrue();
        assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(2);

        BuildExecutionResult terminalSuccess = BuildExecutionResult.success(
                100L, BuildEngineType.JENKINS, Instant.now().minusSeconds(10), Instant.now(), "app:v2", "s3://logs/100", Map.of("jenkinsBuildNumber", "12")
        );

        BuildExecutionResult result = engine.completeBuildExecution(10L, 100L, terminalSuccess);

        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.SUCCESS);
        assertThat(result.getImageTag()).isEqualTo("app:v2");

        // Stage 3 completed success
        verify(stageCoordinator).completeStageSuccess(10L, 100L, 3);
        // Intermediate transition from QUEUED to BUILDING, then to SUCCESS
        verify(buildService).transitionStatus(10L, 100L, BuildStatus.BUILDING);
        verify(buildService).transitionStatus(10L, 100L, BuildStatus.SUCCESS);
        verify(buildService).updateImageTag(10L, 100L, "app:v2");

        // Stage 4 completed success
        verify(stageCoordinator).startStage(10L, 100L, 4);
        verify(stageCoordinator).completeStageSuccess(10L, 100L, 4);

        // Concurrency permit released
        assertThat(concurrencyLimiter.isBuildTracked(100L)).isFalse();
        assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(3);
    }

    @Test
    @DisplayName("19. completeBuildExecution fails Stage 3, executes Stage 4, transitions to FAILED, and releases permit")
    void completeBuildExecutionShouldCompleteFailureAndReleasePermit() {
        testBuild.setStatus(BuildStatus.BUILDING);
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));

        concurrencyLimiter.acquireSlot(100L, Duration.ofSeconds(1));
        assertThat(concurrencyLimiter.isBuildActive(100L)).isTrue();

        BuildExecutionResult terminalFailure = BuildExecutionResult.failure(
                100L, BuildEngineType.JENKINS, Instant.now().minusSeconds(5), Instant.now(), "Compilation failed: javac error", null, Collections.emptyMap()
        );

        BuildExecutionResult result = engine.completeBuildExecution(10L, 100L, terminalFailure);

        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.FAILED);
        assertThat(result.getErrorMessage()).contains("Compilation failed");

        // Stage 3 completed failure
        verify(stageCoordinator).completeStageFailure(eq(10L), eq(100L), eq(3), contains("Compilation failed"));
        // Status transitioned to FAILED
        verify(buildService).transitionStatus(10L, 100L, BuildStatus.FAILED);

        // Stage 4 completed success
        verify(stageCoordinator).startStage(10L, 100L, 4);
        verify(stageCoordinator).completeStageSuccess(10L, 100L, 4);

        // Concurrency permit released
        assertThat(concurrencyLimiter.isBuildTracked(100L)).isFalse();
        assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(3);
    }

    @Test
    @DisplayName("20. completeBuildExecution marks Stage 3 failed, transitions to ABORTED, and releases permit")
    void completeBuildExecutionShouldCompleteAbortedAndReleasePermit() {
        testBuild.setStatus(BuildStatus.BUILDING);
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));

        concurrencyLimiter.acquireSlot(100L, Duration.ofSeconds(1));
        assertThat(concurrencyLimiter.isBuildActive(100L)).isTrue();

        BuildExecutionResult terminalAborted = BuildExecutionResult.aborted(
                100L, BuildEngineType.JENKINS, Instant.now().minusSeconds(8), "Cancelled by user"
        );

        BuildExecutionResult result = engine.completeBuildExecution(10L, 100L, terminalAborted);

        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.ABORTED);
        verify(stageCoordinator).completeStageFailure(eq(10L), eq(100L), eq(3), contains("Cancelled by user"));
        verify(buildService).transitionStatus(10L, 100L, BuildStatus.ABORTED);

        // Stage 4 completed
        verify(stageCoordinator).startStage(10L, 100L, 4);
        verify(stageCoordinator).completeStageSuccess(10L, 100L, 4);

        // Concurrency permit released
        assertThat(concurrencyLimiter.isBuildTracked(100L)).isFalse();
        assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(3);
    }

    @Test
    @DisplayName("21. completeBuildExecution on UNCERTAIN retains permit indefinitely in limiter")
    void completeBuildExecutionShouldRetainPermitOnUncertain() {
        testBuild.setStatus(BuildStatus.BUILDING);
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));

        concurrencyLimiter.acquireSlot(100L, Duration.ofSeconds(1));
        assertThat(concurrencyLimiter.isBuildActive(100L)).isTrue();

        BuildExecutionResult terminalUncertain = BuildExecutionResult.uncertain(
                100L, BuildEngineType.JENKINS, Instant.now().minusSeconds(15), "Jenkins controller connection dropped"
        );

        BuildExecutionResult result = engine.completeBuildExecution(10L, 100L, terminalUncertain);

        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.UNCERTAIN);
        verify(buildService).transitionStatus(10L, 100L, BuildStatus.UNCERTAIN);

        // Concurrency permit is RETAINED unconfirmed, not released!
        assertThat(concurrencyLimiter.isBuildActive(100L)).isFalse();
        assertThat(concurrencyLimiter.getUnconfirmedCount()).isEqualTo(1);
        assertThat(concurrencyLimiter.isBuildTracked(100L)).isTrue();
        assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(2); // Still held!
    }

    @Test
    @DisplayName("22. completeBuildExecution on already terminal build executes idempotently without duplicate transitions")
    void completeBuildExecutionShouldBeIdempotentOnTerminalBuild() {
        testBuild.setStatus(BuildStatus.SUCCESS);
        testBuild.setImageTag("app:v1");
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));

        BuildExecutionResult terminalSuccess = BuildExecutionResult.success(
                100L, BuildEngineType.JENKINS, Instant.now(), Instant.now(), "app:v1", null, Collections.emptyMap()
        );

        BuildExecutionResult result = engine.completeBuildExecution(10L, 100L, terminalSuccess);

        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.SUCCESS);
        assertThat(result.getImageTag()).isEqualTo("app:v1");

        // No stage transitions or build status transitions invoked
        verify(stageCoordinator, never()).completeStageSuccess(anyLong(), anyLong(), anyInt());
        verify(stageCoordinator, never()).startStage(anyLong(), anyLong(), anyInt());
        verify(buildService, never()).transitionStatus(anyLong(), anyLong(), any());
    }

    @Test
    @DisplayName("23. orchestrateBuild acquires concurrency slot during Stage 1 and releases on synchronous terminal outcome")
    void orchestrateBuildShouldAcquireAndReleaseSlotSynchronously() {
        admissionGate.transitionToReady("Ready");
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));

        BuildExecutionResult mockResult = BuildExecutionResult.success(
                100L, BuildEngineType.DRY_RUN, Instant.now(), Instant.now(), "dry:tag", null, Collections.emptyMap());
        when(mockAdapter.execute(any())).thenReturn(mockResult);

        assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(3);
        assertThat(concurrencyLimiter.getActiveCount()).isEqualTo(0);

        BuildExecutionResult result = engine.orchestrateBuild(10L, 100L);

        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.SUCCESS);
        // Slot was acquired during Stage 1 and released during Stage 4
        assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(3);
        assertThat(concurrencyLimiter.isBuildTracked(100L)).isFalse();
    }

    @Test
    @DisplayName("24. orchestrateBuild retains concurrency slot active when adapter returns QUEUED")
    void orchestrateBuildShouldRetainActiveSlotWhenQueued() {
        admissionGate.transitionToReady("Ready");
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));

        BuildExecutionResult queuedResult = BuildExecutionResult.queued(
                100L, BuildEngineType.JENKINS, Instant.now(), 42L, "http://jenkins/queue/42", Collections.emptyMap());
        when(mockAdapter.execute(any())).thenReturn(queuedResult);

        BuildExecutionResult result = engine.orchestrateBuild(10L, 100L);

        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.QUEUED);
        // Slot is retained in activeBuilds because execution is asynchronous and in-flight!
        assertThat(concurrencyLimiter.isBuildActive(100L)).isTrue();
        assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(2);
    }

    @Test
    @DisplayName("25. orchestrateBuild fails Stage 1, skips 2 & 3, and finalizes FAILED when concurrency quota is exhausted")
    void orchestrateBuildShouldRejectWhenConcurrencyQuotaExhausted() {
        admissionGate.transitionToReady("Ready");
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));

        // Exhaust all 3 permits with other active builds
        concurrencyLimiter.acquireSlot(901L, Duration.ZERO);
        concurrencyLimiter.acquireSlot(902L, Duration.ZERO);
        concurrencyLimiter.acquireSlot(903L, Duration.ZERO);
        assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(0);

        BuildExecutionResult result = engine.orchestrateBuild(10L, 100L);

        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.FAILED);
        assertThat(result.getErrorMessage()).contains("concurrency quota exhausted");

        // Stage 1 failed
        verify(stageCoordinator).completeStageFailure(eq(10L), eq(100L), eq(1), contains("concurrency quota exhausted"));
        // Stages 2 and 3 skipped
        verify(stageCoordinator).skipStage(10L, 100L, 2);
        verify(stageCoordinator).skipStage(10L, 100L, 3);
        // Stage 4 finalized
        verify(stageCoordinator).startStage(10L, 100L, 4);
        verify(stageCoordinator).completeStageSuccess(10L, 100L, 4);
        verify(buildService).transitionStatus(10L, 100L, BuildStatus.FAILED);
    }

    @Test
    @DisplayName("26. Stage 4 database persistence failure while remote execution is active or uncertain retains permit unconfirmed")
    void completeBuildExecution_Stage4PersistenceFailureWhileActiveOrUncertain_RetainsPermit() {
        testBuild.setStatus(BuildStatus.BUILDING);
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));

        concurrencyLimiter.acquireSlot(100L, Duration.ofSeconds(1));
        assertThat(concurrencyLimiter.isBuildActive(100L)).isTrue();

        // Simulate database persistence failure during Stage 4
        doThrow(new RuntimeException("Database connection terminated during commit"))
                .when(buildService).transitionStatus(10L, 100L, BuildStatus.UNCERTAIN);

        BuildExecutionResult terminalUncertain = BuildExecutionResult.uncertain(
                100L, BuildEngineType.JENKINS, Instant.now().minusSeconds(10), "Remote connection timed out"
        );

        BuildExecutionResult result = engine.completeBuildExecution(10L, 100L, terminalUncertain);

        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.UNCERTAIN);
        // Stage 4 marked FAILED due to database failure
        verify(stageCoordinator).completeStageFailure(eq(10L), eq(100L), eq(4), contains("Mandatory persistence failed"));

        // Permit must NOT be released! It must be RETAINED unconfirmed
        assertThat(concurrencyLimiter.isBuildActive(100L)).isFalse();
        assertThat(concurrencyLimiter.getUnconfirmedCount()).isEqualTo(1);
        assertThat(concurrencyLimiter.isBuildTracked(100L)).isTrue();
        assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(2); // Still held!
    }

    @Test
    @DisplayName("27. Stage 4 database persistence failure after confirmed remote termination releases permit based on remote termination")
    void completeBuildExecution_Stage4PersistenceFailureAfterConfirmedRemoteTermination_ReleasesPermit() {
        testBuild.setStatus(BuildStatus.BUILDING);
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));

        concurrencyLimiter.acquireSlot(100L, Duration.ofSeconds(1));
        assertThat(concurrencyLimiter.isBuildActive(100L)).isTrue();

        // Simulate database persistence failure during Stage 4
        doThrow(new RuntimeException("Database disk quota exceeded"))
                .when(buildService).transitionStatus(10L, 100L, BuildStatus.SUCCESS);

        BuildExecutionResult terminalSuccess = BuildExecutionResult.success(
                100L, BuildEngineType.JENKINS, Instant.now().minusSeconds(10), Instant.now(), "app:v2", null, Collections.emptyMap()
        );

        BuildExecutionResult result = engine.completeBuildExecution(10L, 100L, terminalSuccess);

        // Required persistence failed, so result cannot report SUCCESS
        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.FAILED);
        verify(stageCoordinator).completeStageFailure(eq(10L), eq(100L), eq(4), contains("Mandatory persistence failed"));

        // Permit is released because remote execution positively terminated
        assertThat(concurrencyLimiter.isBuildTracked(100L)).isFalse();
        assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(3);
    }

    @Test
    @DisplayName("28. Default configuration resolves to JENKINS when null or blank or default is used")
    void defaultConfiguration_ResolvesToJenkins() {
        DefaultBuildOrchestrationEngine defaultEngine = new DefaultBuildOrchestrationEngine(
                buildRepository,
                buildService,
                admissionGate,
                concurrencyLimiter,
                adapterRegistry,
                stageCoordinator,
                logCollector,
                null
        );
        assertThat(defaultEngine.getConfiguredEngineType()).isEqualTo(BuildEngineType.JENKINS);

        DefaultBuildOrchestrationEngine blankEngine = new DefaultBuildOrchestrationEngine(
                buildRepository,
                buildService,
                admissionGate,
                concurrencyLimiter,
                adapterRegistry,
                stageCoordinator,
                logCollector,
                "   "
        );
        assertThat(blankEngine.getConfiguredEngineType()).isEqualTo(BuildEngineType.JENKINS);

        DefaultBuildOrchestrationEngine convenienceEngine = new DefaultBuildOrchestrationEngine(
                buildRepository,
                buildService,
                admissionGate,
                adapterRegistry,
                stageCoordinator,
                logCollector
        );
        assertThat(convenienceEngine.getConfiguredEngineType()).isEqualTo(BuildEngineType.JENKINS);
    }

    @Test
    @DisplayName("29. Explicit supported engine overrides work properly")
    void explicitSupportedEngineOverrides_WorkProperly() {
        DefaultBuildOrchestrationEngine jenkinsEngine = new DefaultBuildOrchestrationEngine(
                buildRepository,
                buildService,
                admissionGate,
                concurrencyLimiter,
                adapterRegistry,
                stageCoordinator,
                logCollector,
                "JENKINS"
        );
        assertThat(jenkinsEngine.getConfiguredEngineType()).isEqualTo(BuildEngineType.JENKINS);

        DefaultBuildOrchestrationEngine dryRunEngine = new DefaultBuildOrchestrationEngine(
                buildRepository,
                buildService,
                admissionGate,
                concurrencyLimiter,
                adapterRegistry,
                stageCoordinator,
                logCollector,
                "DRY_RUN"
        );
        assertThat(dryRunEngine.getConfiguredEngineType()).isEqualTo(BuildEngineType.DRY_RUN);

        DefaultBuildOrchestrationEngine buildkitEngine = new DefaultBuildOrchestrationEngine(
                buildRepository,
                buildService,
                admissionGate,
                concurrencyLimiter,
                adapterRegistry,
                stageCoordinator,
                logCollector,
                "BUILDKIT"
        );
        assertThat(buildkitEngine.getConfiguredEngineType()).isEqualTo(BuildEngineType.BUILDKIT);
    }

    @Test
    @DisplayName("30. Invalid engine configuration fails clearly with IllegalArgumentException")
    void invalidEngineConfiguration_ThrowsIllegalArgumentException() {
        assertThatThrownBy(() -> new DefaultBuildOrchestrationEngine(
                buildRepository,
                buildService,
                admissionGate,
                concurrencyLimiter,
                adapterRegistry,
                stageCoordinator,
                logCollector,
                "INVALID_ENGINE_NAME"
        )).isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("Unsupported or invalid build engine type: INVALID_ENGINE_NAME");
    }

    @Test
    @DisplayName("31. Startup validation fails if configured engine is unregistered in adapter registry")
    void startupValidation_FailsIfConfiguredEngineUnregistered() {
        // adapterRegistry only has DRY_RUN registered (from setUp)
        DefaultBuildOrchestrationEngine jenkinsEngine = new DefaultBuildOrchestrationEngine(
                buildRepository,
                buildService,
                admissionGate,
                concurrencyLimiter,
                adapterRegistry,
                stageCoordinator,
                logCollector,
                "JENKINS"
        );

        assertThatThrownBy(jenkinsEngine::validateEngineRegistration)
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Configured build engine 'JENKINS' is not registered in the BuildExecutionAdapterRegistry");

        // When registered, validateEngineRegistration succeeds
        BuildExecutionAdapter mockJenkinsAdapter = mock(BuildExecutionAdapter.class);
        when(mockJenkinsAdapter.getEngineType()).thenReturn(BuildEngineType.JENKINS);
        BuildExecutionAdapterRegistry registryWithJenkins = new BuildExecutionAdapterRegistry(List.of(mockJenkinsAdapter));

        DefaultBuildOrchestrationEngine validEngine = new DefaultBuildOrchestrationEngine(
                buildRepository,
                buildService,
                admissionGate,
                concurrencyLimiter,
                registryWithJenkins,
                stageCoordinator,
                logCollector,
                "JENKINS"
        );
        validEngine.validateEngineRegistration();
    }

    @Test
    @DisplayName("32. Confirm JenkinsBuildExecutionAdapter is registered for JENKINS in registry")
    void jenkinsBuildExecutionAdapter_RegisteredForJenkins() {
        com.platform.cicd.jenkins.JenkinsBuildExecutionAdapter jenkinsAdapter =
                new com.platform.cicd.jenkins.JenkinsBuildExecutionAdapter(mock(com.platform.cicd.jenkins.JenkinsService.class), buildRepository, admissionGate);
        assertThat(jenkinsAdapter.getEngineType()).isEqualTo(BuildEngineType.JENKINS);

        BuildExecutionAdapterRegistry registry = new BuildExecutionAdapterRegistry(List.of(jenkinsAdapter));
        assertThat(registry.getAdapter(BuildEngineType.JENKINS)).isPresent();
        assertThat(registry.getAdapter(BuildEngineType.JENKINS).get()).isSameAs(jenkinsAdapter);
    }
}
