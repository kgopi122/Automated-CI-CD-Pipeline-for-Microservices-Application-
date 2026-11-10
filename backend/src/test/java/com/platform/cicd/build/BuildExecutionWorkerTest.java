package com.platform.cicd.build;

import com.platform.cicd.build.orchestration.BuildEngineType;
import com.platform.cicd.build.orchestration.BuildExecutionResult;
import com.platform.cicd.build.orchestration.BuildOrchestrationEngine;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.docker.resource.BuildConcurrencyLimiter;
import com.platform.cicd.jenkins.JenkinsApiClient;
import com.platform.cicd.jenkins.JenkinsBuildDetails;
import com.platform.cicd.jenkins.JenkinsRecoveryService;
import com.platform.cicd.jenkins.JenkinsService;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.user.User;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.domain.Pageable;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BuildExecutionWorkerTest {

    @Mock
    private BuildRepository buildRepository;

    @Mock
    private BuildService buildService;

    @Mock
    private JenkinsService jenkinsService;

    @Mock
    private JenkinsRecoveryService recoveryService;

    @Mock
    private JenkinsApiClient jenkinsApiClient;

    @Mock
    private BuildOrchestrationEngine orchestrationEngine;

    @Mock
    private BuildConcurrencyLimiter concurrencyLimiter;

    private BuildWorkerProperties properties;
    private BuildExecutionWorker worker;

    private User testUser;
    private Repository testRepo;
    private Pipeline testPipeline;
    private Build pendingBuild1;
    private Build pendingBuild2;

    @BeforeEach
    void setUp() {
        properties = new BuildWorkerProperties();
        properties.setEnabled(true);
        properties.setMaxBuildsPerPoll(10);
        properties.setMaxConcurrentTriggers(2);
        properties.setShutdownTimeoutMs(2000);

        testUser = User.builder().id(1L).email("user@example.com").build();
        testRepo = Repository.builder().id(2L).user(testUser).repoName("repo").ownerName("owner").build();
        testPipeline = Pipeline.builder().id(3L).user(testUser).repository(testRepo).build();

        pendingBuild1 = Build.builder().id(101L).user(testUser).repository(testRepo).pipeline(testPipeline).status(BuildStatus.PENDING).build();
        pendingBuild2 = Build.builder().id(102L).user(testUser).repository(testRepo).pipeline(testPipeline).status(BuildStatus.PENDING).build();

        worker = new BuildExecutionWorker(
                properties,
                buildRepository,
                buildService,
                jenkinsService,
                recoveryService,
                jenkinsApiClient,
                orchestrationEngine,
                concurrencyLimiter
        );
        worker.init();
    }

    @AfterEach
    void tearDown() {
        worker.shutdown();
    }

    @Test
    @DisplayName("Should discover PENDING builds and dispatch them to the orchestration engine (no direct Jenkins trigger)")
    void runExecutionCycle_DiscoversPendingBuildsAndOrchestrates() throws Exception {
        when(concurrencyLimiter.isSlotAvailable()).thenReturn(true);
        when(buildRepository.findPendingBuildsForExecution(eq(BuildStatus.PENDING), any(Pageable.class)))
                .thenReturn(List.of(pendingBuild1, pendingBuild2));
        when(buildRepository.findBuildsByStatus(any(), any(Pageable.class))).thenReturn(Collections.emptyList());

        BuildExecutionResult queuedResult = BuildExecutionResult.queued(
                101L, BuildEngineType.JENKINS, Instant.now(), 55L, "http://localhost/queue/55", Collections.emptyMap());
        when(orchestrationEngine.orchestrateBuild(anyLong(), anyLong())).thenReturn(queuedResult);

        worker.runExecutionCycle();

        // Allow async executor thread pool tasks to complete
        worker.getExecutor().shutdown();
        assertTrue(worker.getExecutor().awaitTermination(3, TimeUnit.SECONDS));

        // Worker MUST delegate to orchestration engine
        verify(orchestrationEngine).orchestrateBuild(1L, 101L);
        verify(orchestrationEngine).orchestrateBuild(1L, 102L);

        // Strict Invariant: Worker must NEVER trigger Jenkins directly
        verify(jenkinsService, never()).triggerPlatformBuild(anyLong(), anyLong());
        verify(jenkinsService, never()).triggerPlatformBuild(anyLong(), anyLong(), any());
        verify(jenkinsService, never()).triggerJob(anyString());
        verify(jenkinsService, never()).triggerJobWithParameters(anyString(), anyMap());

        verify(recoveryService).recoverStaleTriggerAttempts();
    }

    @Test
    @DisplayName("processPendingBuild should delegate build execution directly to orchestration engine")
    void processPendingBuild_DelegatesToOrchestrationEngine() {
        BuildExecutionResult queuedResult = BuildExecutionResult.queued(
                101L, BuildEngineType.JENKINS, Instant.now(), 55L, "http://localhost/queue/55", Collections.emptyMap());
        when(orchestrationEngine.orchestrateBuild(1L, 101L)).thenReturn(queuedResult);

        worker.processPendingBuild(1L, 101L);

        verify(orchestrationEngine).orchestrateBuild(1L, 101L);
        verify(jenkinsService, never()).triggerPlatformBuild(anyLong(), anyLong());
    }

    @Test
    @DisplayName("Should handle competing workers claiming the same build without crashing or marking FAILED")
    void processPendingBuild_CompetingWorkers_HandledSafely() {
        when(orchestrationEngine.orchestrateBuild(1L, 101L))
                .thenThrow(new ResourceConflictException("Cannot trigger build with status TRIGGERING. Already claimed."));

        assertDoesNotThrow(() -> worker.processPendingBuild(1L, 101L));

        verify(orchestrationEngine, times(1)).orchestrateBuild(1L, 101L);
        verify(jenkinsService, never()).triggerPlatformBuild(anyLong(), anyLong());
    }

    @Test
    @DisplayName("Should handle cancellation racing with dispatch without throwing or crashing worker")
    void processPendingBuild_CancellationRacingWithDispatch_HandledSafely() {
        when(orchestrationEngine.orchestrateBuild(1L, 101L))
                .thenThrow(new ResourceConflictException("Build #1 was cancelled before trigger was submitted to Jenkins"));

        assertDoesNotThrow(() -> worker.processPendingBuild(1L, 101L));

        verify(orchestrationEngine, times(1)).orchestrateBuild(1L, 101L);
        verify(jenkinsService, never()).triggerPlatformBuild(anyLong(), anyLong());
    }

    @Test
    @DisplayName("Should handle adapter exceptions without crashing worker or marking remotely dispatched build as FAILED")
    void processPendingBuild_AdapterException_HandledSafely() {
        when(orchestrationEngine.orchestrateBuild(1L, 101L))
                .thenThrow(new RuntimeException("Transient connection error during adapter handoff"));

        assertDoesNotThrow(() -> worker.processPendingBuild(1L, 101L));

        verify(orchestrationEngine, times(1)).orchestrateBuild(1L, 101L);
        verify(jenkinsService, never()).triggerPlatformBuild(anyLong(), anyLong());
    }

    @Test
    @DisplayName("Should defer pending build discovery when concurrency limiter has no available slots")
    void processPendingBuilds_ConcurrencyQuotaExhausted_DefersDiscovery() {
        when(concurrencyLimiter.isSlotAvailable()).thenReturn(false);

        worker.processPendingBuilds();

        // Database must not even be queried for pending builds; builds remain safely in PENDING queue
        verify(buildRepository, never()).findPendingBuildsForExecution(any(), any());
    }

    @Test
    @DisplayName("Should halt dispatch loop mid-batch if concurrency slots become exhausted")
    void processPendingBuilds_SlotsExhaustedDuringBatch_HaltsDispatch() throws Exception {
        // First check in processPendingBuilds returns true, then during iteration returns true then false
        when(concurrencyLimiter.isSlotAvailable()).thenReturn(true, true, false);
        when(buildRepository.findPendingBuildsForExecution(eq(BuildStatus.PENDING), any(Pageable.class)))
                .thenReturn(List.of(pendingBuild1, pendingBuild2));

        worker.processPendingBuilds();

        worker.getExecutor().shutdown();
        assertTrue(worker.getExecutor().awaitTermination(3, TimeUnit.SECONDS));

        // Build 1 was dispatched before slots became exhausted
        verify(orchestrationEngine).orchestrateBuild(1L, 101L);
        // Build 2 was halted because slots were exhausted
        verify(orchestrationEngine, never()).orchestrateBuild(1L, 102L);
    }

    @Test
    @DisplayName("Should enforce bounded concurrency using thread pool limits")
    void boundedConcurrency_EnforcesLimits() {
        assertNotNull(worker.getExecutor());
        assertEquals(2, worker.getExecutor().getCorePoolSize());
        assertEquals(2, worker.getExecutor().getMaximumPoolSize());
    }

    @Test
    @DisplayName("Should completely skip execution cycle when worker is disabled")
    void runExecutionCycle_WhenDisabled_NoOps() {
        properties.setEnabled(false);

        worker.runExecutionCycle();

        verifyNoInteractions(buildRepository);
        verifyNoInteractions(jenkinsService);
        verifyNoInteractions(recoveryService);
        verifyNoInteractions(orchestrationEngine);
    }

    @Test
    @DisplayName("Should execute graceful shutdown and preserve in-flight TRIGGERING builds")
    void shutdown_GracefulShutdownPreservesInFlightBuilds() {
        worker.shutdown();

        assertTrue(worker.isShuttingDown());
        assertTrue(worker.getExecutor().isShutdown());

        // Attempting to process during shutdown should be rejected safely
        worker.processPendingBuild(1L, 101L);
        verify(orchestrationEngine, never()).orchestrateBuild(anyLong(), anyLong());
        verify(jenkinsService, never()).triggerPlatformBuild(anyLong(), anyLong());

        // In-flight builds are NEVER reset to PENDING or FAILED
        verifyNoInteractions(buildRepository);
    }

    @Test
    @DisplayName("Should integrate stale recovery into cycle without re-triggering")
    void runExecutionCycle_IntegratesRecoveryWithoutRetriggering() {
        when(concurrencyLimiter.isSlotAvailable()).thenReturn(true);
        when(buildRepository.findPendingBuildsForExecution(any(), any())).thenReturn(Collections.emptyList());
        when(buildRepository.findBuildsByStatus(any(), any())).thenReturn(Collections.emptyList());

        worker.runExecutionCycle();

        verify(recoveryService).recoverStaleTriggerAttempts();
        verify(jenkinsService, never()).triggerJob(anyString());
        verify(jenkinsService, never()).triggerJobWithParameters(anyString(), anyMap());
        verify(jenkinsService, never()).triggerPlatformBuild(anyLong(), anyLong());
    }

    @Test
    @DisplayName("Should track progress of active QUEUED and BUILDING builds and route completion through orchestration engine")
    void trackActiveBuilds_TracksQueuedAndBuilding_InvokesOrchestrationCompletion() {
        Build queuedBuild = Build.builder().id(201L).user(testUser).repository(testRepo).pipeline(testPipeline).status(BuildStatus.QUEUED).build();
        Build runningBuild = Build.builder().id(202L).user(testUser).repository(testRepo).pipeline(testPipeline).status(BuildStatus.BUILDING).jenkinsBuildNumber(7).build();

        when(buildRepository.findBuildsByStatus(eq(BuildStatus.QUEUED), any(Pageable.class)))
                .thenReturn(List.of(queuedBuild));
        when(buildRepository.findBuildsByStatus(eq(BuildStatus.BUILDING), any(Pageable.class)))
                .thenReturn(List.of(runningBuild));

        when(recoveryService.resolveJobNameForRepository(1L, 2L)).thenReturn("cicd_u1_r2_pipeline");
        JenkinsBuildDetails completedDetails = JenkinsBuildDetails.builder()
                .number(7)
                .building(false)
                .result("SUCCESS")
                .build();
        when(jenkinsApiClient.getBuildDetails("cicd_u1_r2_pipeline", 7)).thenReturn(completedDetails);

        worker.trackActiveBuilds();

        verify(jenkinsService).updateBuildFromQueue(1L, 201L);
        // Stage 4 finalization and lifecycle completion must go through completeBuildExecution!
        verify(orchestrationEngine).completeBuildExecution(eq(1L), eq(202L), argThat(r ->
                r.getFinalStatus() == BuildStatus.SUCCESS && r.getEngineType() == BuildEngineType.JENKINS));
        // Direct transitionStatus must NOT be called by worker when orchestration engine is present
        verify(buildService, never()).transitionStatus(anyLong(), anyLong(), any());
    }

    @Test
    @DisplayName("Should route confirmed Jenkins queue cancellation through completeBuildExecution as ABORTED")
    void trackActiveBuilds_QueuedItemCancelled_RoutesAbortedToOrchestrationEngine() {
        Build queuedBuild = Build.builder().id(201L).user(testUser).repository(testRepo).pipeline(testPipeline).status(BuildStatus.QUEUED).build();
        Build abortedBuild = Build.builder().id(201L).user(testUser).repository(testRepo).pipeline(testPipeline).status(BuildStatus.ABORTED).build();

        when(buildRepository.findBuildsByStatus(eq(BuildStatus.QUEUED), any(Pageable.class)))
                .thenReturn(List.of(queuedBuild));
        when(buildRepository.findBuildsByStatus(eq(BuildStatus.BUILDING), any(Pageable.class)))
                .thenReturn(Collections.emptyList());

        when(jenkinsService.updateBuildFromQueue(1L, 201L)).thenReturn(abortedBuild);

        worker.trackActiveBuilds();

        verify(orchestrationEngine).completeBuildExecution(eq(1L), eq(201L), argThat(r ->
                r.getFinalStatus() == BuildStatus.ABORTED && r.getEngineType() == BuildEngineType.JENKINS));
    }

    @Test
    @DisplayName("Should invoke orchestration engine completion exactly once for confirmed FAILURE outcome")
    void trackActiveBuilds_ConfirmedFailure_InvokesCompletionExactlyOnce() {
        Build runningBuild = Build.builder().id(202L).user(testUser).repository(testRepo).pipeline(testPipeline).status(BuildStatus.BUILDING).jenkinsBuildNumber(8).build();

        when(buildRepository.findBuildsByStatus(eq(BuildStatus.QUEUED), any(Pageable.class)))
                .thenReturn(Collections.emptyList());
        when(buildRepository.findBuildsByStatus(eq(BuildStatus.BUILDING), any(Pageable.class)))
                .thenReturn(List.of(runningBuild));

        when(recoveryService.resolveJobNameForRepository(1L, 2L)).thenReturn("cicd_u1_r2_pipeline");
        JenkinsBuildDetails failedDetails = JenkinsBuildDetails.builder()
                .number(8)
                .building(false)
                .result("FAILURE")
                .build();
        when(jenkinsApiClient.getBuildDetails("cicd_u1_r2_pipeline", 8)).thenReturn(failedDetails);

        worker.trackActiveBuilds();

        verify(orchestrationEngine, times(1)).completeBuildExecution(eq(1L), eq(202L), argThat(r ->
                r.getFinalStatus() == BuildStatus.FAILED && r.getEngineType() == BuildEngineType.JENKINS));
    }

    @Test
    @DisplayName("Tracking cycle must NOT poll or automatically resolve UNCERTAIN builds")
    void trackActiveBuilds_NeverPollsOrResolvesUncertainBuilds() {
        when(buildRepository.findBuildsByStatus(any(), any(Pageable.class))).thenReturn(Collections.emptyList());

        worker.trackActiveBuilds();

        // Worker tracking ONLY polls QUEUED and BUILDING statuses
        verify(buildRepository, never()).findBuildsByStatus(eq(BuildStatus.UNCERTAIN), any(Pageable.class));
        verify(jenkinsApiClient, never()).getBuildDetails(anyString(), anyInt());
    }

    @Test
    @DisplayName("Should execute independent tracking cycle without triggering dispatch or recovery")
    void runTrackingCycle_RunsIndependentlyOfDispatch() {
        when(buildRepository.findBuildsByStatus(any(), any(Pageable.class))).thenReturn(Collections.emptyList());

        worker.runTrackingCycle();

        verify(recoveryService, never()).recoverStaleTriggerAttempts();
        verify(buildRepository, never()).findPendingBuildsForExecution(any(), any());
        verify(buildRepository, atLeastOnce()).findBuildsByStatus(eq(BuildStatus.QUEUED), any(Pageable.class));
        verify(buildRepository, atLeastOnce()).findBuildsByStatus(eq(BuildStatus.BUILDING), any(Pageable.class));
    }

    @Test
    @DisplayName("Should ensure exception on one build during tracking does not abort subsequent builds")
    void trackActiveBuilds_ExceptionOnOneBuildDoesNotAbortCycle() {
        Build queuedBuild1 = Build.builder().id(201L).user(testUser).repository(testRepo).pipeline(testPipeline).status(BuildStatus.QUEUED).build();
        Build queuedBuild2 = Build.builder().id(202L).user(testUser).repository(testRepo).pipeline(testPipeline).status(BuildStatus.QUEUED).build();

        when(buildRepository.findBuildsByStatus(eq(BuildStatus.QUEUED), any(Pageable.class)))
                .thenReturn(List.of(queuedBuild1, queuedBuild2));
        when(buildRepository.findBuildsByStatus(eq(BuildStatus.BUILDING), any(Pageable.class)))
                .thenReturn(Collections.emptyList());

        doThrow(new RuntimeException("Transient Jenkins error")).when(jenkinsService).updateBuildFromQueue(1L, 201L);

        assertDoesNotThrow(() -> worker.trackActiveBuilds());

        verify(jenkinsService).updateBuildFromQueue(1L, 201L);
        verify(jenkinsService).updateBuildFromQueue(1L, 202L);
    }

    @Test
    @DisplayName("Worker construction without BuildOrchestrationEngine must fail-fast with NullPointerException")
    void constructor_NullOrchestrationEngine_ThrowsNullPointerException() {
        assertThrows(NullPointerException.class, () -> new BuildExecutionWorker(
                properties,
                buildRepository,
                buildService,
                jenkinsService,
                recoveryService,
                jenkinsApiClient,
                null,
                concurrencyLimiter
        ));

        assertThrows(NullPointerException.class, () -> new BuildExecutionWorker(
                properties,
                buildRepository,
                buildService,
                jenkinsService,
                recoveryService,
                jenkinsApiClient,
                null
        ));
    }

    @Test
    @DisplayName("Every worker dispatch delegates strictly to orchestration engine without direct Jenkins trigger fallback")
    void dispatch_StrictlyDelegatesToOrchestration_NeverDirectJenkinsTrigger() {
        BuildExecutionResult queuedResult = BuildExecutionResult.queued(
                101L, BuildEngineType.JENKINS, Instant.now(), 55L, "http://localhost/queue/55", Collections.emptyMap());
        when(orchestrationEngine.orchestrateBuild(1L, 101L)).thenReturn(queuedResult);

        worker.processPendingBuild(1L, 101L);

        verify(orchestrationEngine, times(1)).orchestrateBuild(1L, 101L);
        verify(jenkinsService, never()).triggerPlatformBuild(anyLong(), anyLong());
        verify(jenkinsService, never()).triggerPlatformBuild(anyLong(), anyLong(), any());
        verify(jenkinsService, never()).triggerJob(anyString());
        verify(jenkinsService, never()).triggerJobWithParameters(anyString(), anyMap());
    }
}
