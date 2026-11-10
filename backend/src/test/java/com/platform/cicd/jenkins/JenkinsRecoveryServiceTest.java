package com.platform.cicd.jenkins;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildService;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.build.orchestration.BuildStageExecutionCoordinator;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.docker.resource.BuildConcurrencyLimiter;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class JenkinsRecoveryServiceTest {

    @Mock
    private JenkinsApiClient jenkinsApiClient;

    @Mock
    private JenkinsConfiguration jenkinsConfiguration;

    @Mock
    private JenkinsJobRepository jenkinsJobRepository;

    @Mock
    private BuildRepository buildRepository;

    @Mock
    private BuildConcurrencyLimiter concurrencyLimiter;

    @Mock
    private BuildService buildService;

    @Mock
    private BuildStageExecutionCoordinator stageCoordinator;

    @Mock
    private JenkinsBuildStateManager buildStateManager;

    @InjectMocks
    private JenkinsRecoveryService recoveryService;

    private User testUser;
    private Repository testRepo;
    private Pipeline testPipeline;
    private Build staleBuild;

    @BeforeEach
    void setUp() {
        testUser = User.builder().id(1L).email("user@example.com").build();
        testRepo = Repository.builder().id(2L).user(testUser).ownerName("owner").repoName("repo").build();
        testPipeline = Pipeline.builder().id(3L).user(testUser).repository(testRepo).build();

        staleBuild = Build.builder()
                .id(10L)
                .buildNumber(1)
                .pipeline(testPipeline)
                .user(testUser)
                .repository(testRepo)
                .branch("main")
                .commitHash("abc1234")
                .status(BuildStatus.TRIGGERING)
                .createdAt(Instant.now().minusSeconds(600))
                .updatedAt(Instant.now().minusSeconds(400))
                .build();
    }

    private JenkinsAction createParameterAction(String paramName, String paramValue) {
        JenkinsParameterValue param = JenkinsParameterValue.builder()
                .name(paramName)
                .value(paramValue)
                .build();
        return JenkinsAction.builder()
                .parameters(List.of(param))
                .build();
    }

    @Test
    @DisplayName("Should detect and process stale TRIGGERING builds older than configured timeout")
    void recoverStaleTriggerAttempts_DetectsStaleBuilds() {
        when(jenkinsConfiguration.getStaleTriggerTimeout()).thenReturn(Duration.ofSeconds(300));
        when(buildRepository.findStaleTriggeringBuilds(eq(BuildStatus.TRIGGERING), any(Instant.class)))
                .thenReturn(List.of(staleBuild));
        when(buildRepository.claimStaleBuildForRecovery(eq(10L), eq(BuildStatus.TRIGGERING), any(Instant.class), any(Instant.class)))
                .thenReturn(1);
        when(buildRepository.findById(10L)).thenReturn(Optional.of(staleBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(invocation -> invocation.getArgument(0));

        when(jenkinsJobRepository.findByRepositoryIdAndRepositoryUserIdAndJobType(anyLong(), anyLong(), anyString()))
                .thenReturn(Optional.empty());
        when(jenkinsApiClient.getQueue()).thenReturn(JenkinsQueueInfo.builder().items(Collections.emptyList()).build());
        when(jenkinsApiClient.getJobDetails(anyString())).thenReturn(JenkinsJobDetails.builder().builds(Collections.emptyList()).build());

        List<Build> recovered = recoveryService.recoverStaleTriggerAttempts();

        assertEquals(1, recovered.size());
        Build result = recovered.get(0);
        assertEquals(BuildStatus.UNCERTAIN, result.getStatus());
        assertNotNull(result.getRecoveredAt());
        assertNotNull(result.getErrorMessage());
        verify(buildRepository).findStaleTriggeringBuilds(eq(BuildStatus.TRIGGERING), any(Instant.class));
        verify(buildRepository).claimStaleBuildForRecovery(eq(10L), eq(BuildStatus.TRIGGERING), any(Instant.class), any(Instant.class));
    }

    @Test
    @DisplayName("Should recover stale build via exact correlation identifier match in active queue")
    void recoverStaleBuild_ExactCorrelationMatch_ActiveQueue() {
        String jobName = "cicd_u1_r2_pipeline";

        when(jenkinsConfiguration.getStaleTriggerTimeout()).thenReturn(Duration.ofSeconds(300));
        when(jenkinsConfiguration.getCleanBaseUrl()).thenReturn("http://localhost:8081");
        when(buildRepository.claimStaleBuildForRecovery(eq(10L), eq(BuildStatus.TRIGGERING), any(Instant.class), any(Instant.class)))
                .thenReturn(1);
        when(buildRepository.findById(10L)).thenReturn(Optional.of(staleBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(invocation -> invocation.getArgument(0));

        JenkinsNamedObject task = JenkinsNamedObject.builder().name(jobName).build();
        JenkinsQueueItem queueItem = JenkinsQueueItem.builder()
                .id(205L)
                .task(task)
                .actions(List.of(createParameterAction("PLATFORM_BUILD_ID", "10")))
                .cancelled(false)
                .executable(null)
                .build();
        when(jenkinsApiClient.getQueue()).thenReturn(JenkinsQueueInfo.builder().items(List.of(queueItem)).build());
        when(jenkinsApiClient.validateAndNormalizeQueueUrl("http://localhost:8081/queue/item/205/"))
                .thenReturn("http://localhost:8081/queue/item/205/");

        Optional<Build> resultOpt = recoveryService.recoverStaleBuild(10L);

        assertTrue(resultOpt.isPresent());
        Build recovered = resultOpt.get();
        assertEquals(BuildStatus.QUEUED, recovered.getStatus());
        assertEquals(205L, recovered.getJenkinsQueueId());
        assertEquals("http://localhost:8081/queue/item/205/", recovered.getJenkinsQueueUrl());
        assertNotNull(recovered.getRecoveredAt());
        assertTrue(recovered.getErrorMessage().contains("correlation ID [10]"));
        assertTrue(recovered.getErrorMessage().contains("205"));
    }

    @Test
    @DisplayName("Should match only the exact correlation identifier when multiple queue items exist for the same Jenkins job")
    void recoverStaleBuild_MultipleQueueItemsForSameJob_MatchesOnlyExactCorrelation() {
        String jobName = "cicd_u1_r2_pipeline";

        when(jenkinsConfiguration.getStaleTriggerTimeout()).thenReturn(Duration.ofSeconds(300));
        when(jenkinsConfiguration.getCleanBaseUrl()).thenReturn("http://localhost:8081");
        when(buildRepository.claimStaleBuildForRecovery(eq(10L), eq(BuildStatus.TRIGGERING), any(Instant.class), any(Instant.class)))
                .thenReturn(1);
        when(buildRepository.findById(10L)).thenReturn(Optional.of(staleBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(invocation -> invocation.getArgument(0));

        JenkinsNamedObject task = JenkinsNamedObject.builder().name(jobName).build();
        JenkinsQueueItem item1 = JenkinsQueueItem.builder()
                .id(101L)
                .task(task)
                .actions(List.of(createParameterAction("PLATFORM_BUILD_ID", "8")))
                .build();
        JenkinsQueueItem item2 = JenkinsQueueItem.builder()
                .id(102L)
                .task(task)
                .actions(List.of(createParameterAction("PLATFORM_BUILD_ID", "9")))
                .build();
        JenkinsQueueItem itemTarget = JenkinsQueueItem.builder()
                .id(103L)
                .task(task)
                .actions(List.of(createParameterAction("PLATFORM_BUILD_ID", "10")))
                .executable(JenkinsExecutable.builder().number(55).build())
                .build();
        JenkinsQueueItem item4 = JenkinsQueueItem.builder()
                .id(104L)
                .task(task)
                .actions(List.of(createParameterAction("PLATFORM_BUILD_ID", "11")))
                .build();

        when(jenkinsApiClient.getQueue()).thenReturn(JenkinsQueueInfo.builder()
                .items(List.of(item1, item2, itemTarget, item4))
                .build());
        when(jenkinsApiClient.validateAndNormalizeQueueUrl("http://localhost:8081/queue/item/103/"))
                .thenReturn("http://localhost:8081/queue/item/103/");

        Optional<Build> resultOpt = recoveryService.recoverStaleBuild(10L);

        assertTrue(resultOpt.isPresent());
        Build recovered = resultOpt.get();
        assertEquals(BuildStatus.BUILDING, recovered.getStatus());
        assertEquals(103L, recovered.getJenkinsQueueId());
        assertEquals(55, recovered.getJenkinsBuildNumber());
        assertNotNull(recovered.getStartedAt());
        assertNotNull(recovered.getRecoveredAt());
    }

    @Test
    @DisplayName("Should isolate and distinguish executions when two platform users trigger the same job")
    void recoverStaleBuild_TwoUsersTriggeringSameJob_MatchesOnlyCorrectUserBuild() {
        String jobName = "cicd_u1_r2_pipeline";

        when(jenkinsConfiguration.getStaleTriggerTimeout()).thenReturn(Duration.ofSeconds(300));
        when(jenkinsConfiguration.getCleanBaseUrl()).thenReturn("http://localhost:8081");
        when(buildRepository.claimStaleBuildForRecovery(eq(10L), eq(BuildStatus.TRIGGERING), any(Instant.class), any(Instant.class)))
                .thenReturn(1);
        when(buildRepository.findById(10L)).thenReturn(Optional.of(staleBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(invocation -> invocation.getArgument(0));

        JenkinsNamedObject task = JenkinsNamedObject.builder().name(jobName).build();
        // User B's build in queue for the same job
        JenkinsQueueItem userBItem = JenkinsQueueItem.builder()
                .id(301L)
                .task(task)
                .actions(List.of(createParameterAction("PLATFORM_BUILD_ID", "99")))
                .build();
        // User A's build (staleBuild ID=10) in queue
        JenkinsQueueItem userAItem = JenkinsQueueItem.builder()
                .id(302L)
                .task(task)
                .actions(List.of(createParameterAction("PLATFORM_BUILD_ID", "10")))
                .build();

        when(jenkinsApiClient.getQueue()).thenReturn(JenkinsQueueInfo.builder()
                .items(List.of(userBItem, userAItem))
                .build());
        when(jenkinsApiClient.validateAndNormalizeQueueUrl("http://localhost:8081/queue/item/302/"))
                .thenReturn("http://localhost:8081/queue/item/302/");

        Optional<Build> resultOpt = recoveryService.recoverStaleBuild(10L);

        assertTrue(resultOpt.isPresent());
        Build recovered = resultOpt.get();
        assertEquals(BuildStatus.QUEUED, recovered.getStatus());
        assertEquals(302L, recovered.getJenkinsQueueId());
    }

    @Test
    @DisplayName("Should transition to UNCERTAIN when correlation identifier is missing or mismatched (no heuristic guesswork)")
    void recoverStaleBuild_MissingOrMismatchedCorrelation_TransitionsToUncertain() {
        String jobName = "cicd_u1_r2_pipeline";

        when(jenkinsConfiguration.getStaleTriggerTimeout()).thenReturn(Duration.ofSeconds(300));
        when(buildRepository.claimStaleBuildForRecovery(eq(10L), eq(BuildStatus.TRIGGERING), any(Instant.class), any(Instant.class)))
                .thenReturn(1);
        when(buildRepository.findById(10L)).thenReturn(Optional.of(staleBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(invocation -> invocation.getArgument(0));

        JenkinsNamedObject task = JenkinsNamedObject.builder().name(jobName).build();
        // Queue item belongs to this job, but has a different correlation ID
        JenkinsQueueItem mismatchedItem = JenkinsQueueItem.builder()
                .id(401L)
                .task(task)
                .actions(List.of(createParameterAction("PLATFORM_BUILD_ID", "999")))
                .build();

        // Queue item with NO correlation parameter
        JenkinsQueueItem unparameterizedItem = JenkinsQueueItem.builder()
                .id(402L)
                .task(task)
                .actions(Collections.emptyList())
                .build();

        when(jenkinsApiClient.getQueue()).thenReturn(JenkinsQueueInfo.builder()
                .items(List.of(mismatchedItem, unparameterizedItem))
                .build());
        when(jenkinsApiClient.getJobDetails(jobName)).thenReturn(JenkinsJobDetails.builder().builds(Collections.emptyList()).build());

        Optional<Build> resultOpt = recoveryService.recoverStaleBuild(10L);

        assertTrue(resultOpt.isPresent());
        Build recovered = resultOpt.get();
        assertEquals(BuildStatus.UNCERTAIN, recovered.getStatus());
        assertNotNull(recovered.getCompletedAt());
        assertNotNull(recovered.getRecoveredAt());
        assertTrue(recovered.getErrorMessage().contains("No Jenkins execution found matching correlation ID [10]"));
    }

    @Test
    @DisplayName("Should recover Jenkins build execution after backend crash before queue ID was saved")
    void recoverStaleBuild_BackendInterruption_RecoversFromGraduatedBuildWithCorrelation() {
        String jobName = "cicd_u1_r2_pipeline";

        when(jenkinsConfiguration.getStaleTriggerTimeout()).thenReturn(Duration.ofSeconds(300));
        when(buildRepository.claimStaleBuildForRecovery(eq(10L), eq(BuildStatus.TRIGGERING), any(Instant.class), any(Instant.class)))
                .thenReturn(1);
        when(buildRepository.findById(10L)).thenReturn(Optional.of(staleBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(invocation -> invocation.getArgument(0));

        // Queue is empty (execution has already started and left the queue)
        when(jenkinsApiClient.getQueue()).thenReturn(JenkinsQueueInfo.builder().items(Collections.emptyList()).build());

        // Job history contains builds: build 12 has mismatched correlation, build 13 has exact correlation
        JenkinsBuildSummary summary12 = JenkinsBuildSummary.builder().number(12).build();
        JenkinsBuildSummary summary13 = JenkinsBuildSummary.builder().number(13).build();
        when(jenkinsApiClient.getJobDetails(jobName)).thenReturn(JenkinsJobDetails.builder().builds(List.of(summary12, summary13)).build());

        JenkinsBuildDetails details12 = JenkinsBuildDetails.builder()
                .number(12)
                .actions(List.of(createParameterAction("PLATFORM_BUILD_ID", "7")))
                .building(false)
                .result("SUCCESS")
                .build();
        when(jenkinsApiClient.getBuildDetails(jobName, 12)).thenReturn(details12);

        JenkinsBuildDetails details13 = JenkinsBuildDetails.builder()
                .number(13)
                .actions(List.of(createParameterAction("PLATFORM_BUILD_ID", "10")))
                .building(true)
                .build();
        when(jenkinsApiClient.getBuildDetails(jobName, 13)).thenReturn(details13);

        Optional<Build> resultOpt = recoveryService.recoverStaleBuild(10L);

        assertTrue(resultOpt.isPresent());
        Build recovered = resultOpt.get();
        assertEquals(BuildStatus.BUILDING, recovered.getStatus());
        assertEquals(13, recovered.getJenkinsBuildNumber());
        assertNotNull(recovered.getStartedAt());
        assertNotNull(recovered.getRecoveredAt());
        assertTrue(recovered.getErrorMessage().contains("exact correlation ID [10]"));
    }

    @Test
    @DisplayName("Should detect correlation mismatch on known queue item and reject association")
    void recoverStaleBuild_KnownQueueId_MismatchedCorrelation_TransitionsToUncertain() {
        staleBuild.setJenkinsQueueId(101L);
        String jobName = "cicd_u1_r2_pipeline";

        when(jenkinsConfiguration.getStaleTriggerTimeout()).thenReturn(Duration.ofSeconds(300));
        when(buildRepository.claimStaleBuildForRecovery(eq(10L), eq(BuildStatus.TRIGGERING), any(Instant.class), any(Instant.class)))
                .thenReturn(1);
        when(buildRepository.findById(10L)).thenReturn(Optional.of(staleBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(invocation -> invocation.getArgument(0));

        // Queue item #101 exists, but its correlation parameter is "999" (mismatch / tampering)
        JenkinsQueueItem queueItem = JenkinsQueueItem.builder()
                .id(101L)
                .actions(List.of(createParameterAction("PLATFORM_BUILD_ID", "999")))
                .build();
        when(jenkinsApiClient.getQueueItem(101L)).thenReturn(queueItem);

        // Fallback scan: queue and job details have no match for "10"
        when(jenkinsApiClient.getQueue()).thenReturn(JenkinsQueueInfo.builder().items(List.of(queueItem)).build());
        when(jenkinsApiClient.getJobDetails(jobName)).thenReturn(JenkinsJobDetails.builder().builds(Collections.emptyList()).build());

        Optional<Build> resultOpt = recoveryService.recoverStaleBuild(10L);

        assertTrue(resultOpt.isPresent());
        Build recovered = resultOpt.get();
        assertEquals(BuildStatus.UNCERTAIN, recovered.getStatus());
        assertNotNull(recovered.getCompletedAt());
        assertNotNull(recovered.getRecoveredAt());
        assertTrue(recovered.getErrorMessage().contains("No Jenkins execution found matching correlation ID [10]"));
    }

    @Test
    @DisplayName("Should ensure concurrent recovery attempts allow only one winner")
    void recoverStaleBuild_ConcurrentAttempts_OnlyOneSucceeds() {
        when(jenkinsConfiguration.getStaleTriggerTimeout()).thenReturn(Duration.ofSeconds(300));

        // Instance 1 wins the claim
        when(buildRepository.claimStaleBuildForRecovery(eq(10L), eq(BuildStatus.TRIGGERING), any(Instant.class), any(Instant.class)))
                .thenReturn(1);
        when(buildRepository.findById(10L)).thenReturn(Optional.of(staleBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(jenkinsApiClient.getQueue()).thenReturn(JenkinsQueueInfo.builder().items(Collections.emptyList()).build());
        when(jenkinsApiClient.getJobDetails(anyString())).thenReturn(JenkinsJobDetails.builder().builds(Collections.emptyList()).build());

        Optional<Build> winner = recoveryService.recoverStaleBuild(10L);
        assertTrue(winner.isPresent());

        // Instance 2 loses the claim (already claimed)
        when(buildRepository.claimStaleBuildForRecovery(eq(10L), eq(BuildStatus.TRIGGERING), any(Instant.class), any(Instant.class)))
                .thenReturn(0);

        Optional<Build> loser = recoveryService.recoverStaleBuild(10L);
        assertTrue(loser.isEmpty());

        verify(buildRepository, times(1)).save(any(Build.class));
    }

    @Test
    @DisplayName("Should NEVER automatically trigger Jenkins during recovery")
    void recoverStaleBuild_NeverTriggersJenkins() {
        when(jenkinsConfiguration.getStaleTriggerTimeout()).thenReturn(Duration.ofSeconds(300));
        when(buildRepository.claimStaleBuildForRecovery(eq(10L), eq(BuildStatus.TRIGGERING), any(Instant.class), any(Instant.class)))
                .thenReturn(1);
        when(buildRepository.findById(10L)).thenReturn(Optional.of(staleBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(jenkinsApiClient.getQueue()).thenReturn(JenkinsQueueInfo.builder().items(Collections.emptyList()).build());
        when(jenkinsApiClient.getJobDetails(anyString())).thenReturn(JenkinsJobDetails.builder().builds(Collections.emptyList()).build());

        recoveryService.recoverStaleBuild(10L);

        // Verification of strict restriction: NEVER trigger Jenkins
        verify(jenkinsApiClient, never()).triggerBuild(anyString());
        verify(jenkinsApiClient, never()).triggerBuildWithParameters(anyString(), anyMap());
    }

    @Test
    @DisplayName("Should be idempotent and skip recovery if build is not in TRIGGERING")
    void recoverStaleBuild_Idempotent_SkipsNonTriggeringBuild() {
        when(jenkinsConfiguration.getStaleTriggerTimeout()).thenReturn(Duration.ofSeconds(300));
        when(buildRepository.claimStaleBuildForRecovery(eq(10L), eq(BuildStatus.TRIGGERING), any(Instant.class), any(Instant.class)))
                .thenReturn(0);

        Optional<Build> result = recoveryService.recoverStaleBuild(10L);

        assertTrue(result.isEmpty());
        verify(jenkinsApiClient, never()).getQueueItem(anyLong());
        verify(jenkinsApiClient, never()).getQueue();
        verify(buildRepository, never()).save(any(Build.class));
    }

    @Test
    @DisplayName("CANCELLATION_REQUESTED: No match found after bounded reconciliation transitions to UNCERTAIN (never ABORTED)")
    void recoverStaleBuild_CancellationRequested_NotFoundAfterBoundedReconciliation_TransitionsToUncertain() {
        staleBuild.setStatus(BuildStatus.CANCELLATION_REQUESTED);
        when(jenkinsConfiguration.getStaleTriggerTimeout()).thenReturn(Duration.ofSeconds(300));
        when(buildRepository.claimStaleBuildForRecovery(eq(10L), eq(BuildStatus.TRIGGERING), any(Instant.class), any(Instant.class)))
                .thenReturn(0);
        when(buildRepository.claimStaleBuildForRecovery(eq(10L), eq(BuildStatus.CANCELLATION_REQUESTED), any(Instant.class), any(Instant.class)))
                .thenReturn(1);
        when(buildRepository.findById(10L)).thenReturn(Optional.of(staleBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(invocation -> invocation.getArgument(0));

        when(jenkinsApiClient.getQueue()).thenReturn(JenkinsQueueInfo.builder().items(Collections.emptyList()).build());
        when(jenkinsApiClient.getJobDetails(anyString())).thenReturn(JenkinsJobDetails.builder().builds(Collections.emptyList()).build());

        Optional<Build> resultOpt = recoveryService.recoverStaleBuild(10L);

        assertTrue(resultOpt.isPresent());
        Build recovered = resultOpt.get();
        assertEquals(BuildStatus.UNCERTAIN, recovered.getStatus(), "Must retain UNCERTAIN, never falsely claim ABORTED");
        assertNotNull(recovered.getRecoveredAt());
        assertTrue(recovered.getErrorMessage().contains("No Jenkins execution found matching correlation ID [10]"));
        assertTrue(recovered.getErrorMessage().contains("marked UNCERTAIN to prevent auto-retrigger"));
    }

    @Test
    @DisplayName("CANCELLATION_REQUESTED: Jenkins temporarily unavailable is distinguished and marks UNCERTAIN")
    void recoverStaleBuild_CancellationRequested_JenkinsUnavailable_MarksUncertain() {
        staleBuild.setStatus(BuildStatus.CANCELLATION_REQUESTED);
        when(jenkinsConfiguration.getStaleTriggerTimeout()).thenReturn(Duration.ofSeconds(300));
        when(buildRepository.claimStaleBuildForRecovery(eq(10L), eq(BuildStatus.TRIGGERING), any(Instant.class), any(Instant.class)))
                .thenReturn(0);
        when(buildRepository.claimStaleBuildForRecovery(eq(10L), eq(BuildStatus.CANCELLATION_REQUESTED), any(Instant.class), any(Instant.class)))
                .thenReturn(1);
        when(buildRepository.findById(10L)).thenReturn(Optional.of(staleBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(invocation -> invocation.getArgument(0));

        when(jenkinsApiClient.getQueue()).thenThrow(new JenkinsServerException("Connection refused"));
        when(jenkinsApiClient.getJobDetails(anyString())).thenThrow(new JenkinsServerException("Connection refused"));

        Optional<Build> resultOpt = recoveryService.recoverStaleBuild(10L);

        assertTrue(resultOpt.isPresent());
        Build recovered = resultOpt.get();
        assertEquals(BuildStatus.UNCERTAIN, recovered.getStatus());
        assertTrue(recovered.getErrorMessage().contains("Jenkins controller unavailable/unhealthy during recovery"));
        assertTrue(recovered.getErrorMessage().contains("correlation ID [10] retained UNCERTAIN"));
    }

    @Test
    @DisplayName("CANCELLATION_REQUESTED: Delayed queue visibility discovered on bounded scan confirms ABORTED")
    void recoverStaleBuild_CancellationRequested_DelayedQueueVisibility_CancelsAndAborts() {
        staleBuild.setStatus(BuildStatus.CANCELLATION_REQUESTED);
        when(jenkinsConfiguration.getStaleTriggerTimeout()).thenReturn(Duration.ofSeconds(300));
        when(buildRepository.claimStaleBuildForRecovery(eq(10L), eq(BuildStatus.TRIGGERING), any(Instant.class), any(Instant.class)))
                .thenReturn(0);
        when(buildRepository.claimStaleBuildForRecovery(eq(10L), eq(BuildStatus.CANCELLATION_REQUESTED), any(Instant.class), any(Instant.class)))
                .thenReturn(1);
        when(buildRepository.findById(10L)).thenReturn(Optional.of(staleBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(invocation -> invocation.getArgument(0));
        when(jenkinsConfiguration.getCleanBaseUrl()).thenReturn("http://localhost:8081");
        when(jenkinsApiClient.validateAndNormalizeQueueUrl(anyString())).thenReturn("http://localhost:8081/queue/item/77/");

        // Queue item discovered with matching correlation ID "10"
        JenkinsQueueItem queueItem = JenkinsQueueItem.builder()
                .id(77L)
                .task(JenkinsNamedObject.builder().name("cicd_u1_r2_pipeline").build())
                .actions(List.of(createParameterAction("PLATFORM_BUILD_ID", "10")))
                .build();
        when(jenkinsApiClient.getQueue()).thenReturn(JenkinsQueueInfo.builder().items(List.of(queueItem)).build());
        when(jenkinsApiClient.cancelQueueItem(77L)).thenReturn(true);

        Optional<Build> resultOpt = recoveryService.recoverStaleBuild(10L);

        assertTrue(resultOpt.isPresent());
        Build recovered = resultOpt.get();
        assertEquals(BuildStatus.ABORTED, recovered.getStatus(), "Positively confirmed queue cancellation marks ABORTED");
        verify(jenkinsApiClient).cancelQueueItem(77L);
        assertTrue(recovered.getErrorMessage().contains("Queue item #77 cancelled on Jenkins"));
    }

    @Test
    @DisplayName("CANCELLATION_REQUESTED: Discovered running build is stopped and confirmed ABORTED")
    void recoverStaleBuild_CancellationRequested_DiscoveredRunningBuild_StopsAndAborts() {
        staleBuild.setStatus(BuildStatus.CANCELLATION_REQUESTED);
        when(jenkinsConfiguration.getStaleTriggerTimeout()).thenReturn(Duration.ofSeconds(300));
        when(buildRepository.claimStaleBuildForRecovery(eq(10L), eq(BuildStatus.TRIGGERING), any(Instant.class), any(Instant.class)))
                .thenReturn(0);
        when(buildRepository.claimStaleBuildForRecovery(eq(10L), eq(BuildStatus.CANCELLATION_REQUESTED), any(Instant.class), any(Instant.class)))
                .thenReturn(1);
        when(buildRepository.findById(10L)).thenReturn(Optional.of(staleBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(invocation -> invocation.getArgument(0));

        when(jenkinsApiClient.getQueue()).thenReturn(JenkinsQueueInfo.builder().items(Collections.emptyList()).build());

        String jobName = "cicd_u1_r2_pipeline";
        JenkinsBuildSummary summary = JenkinsBuildSummary.builder().number(5).build();
        when(jenkinsApiClient.getJobDetails(jobName)).thenReturn(JenkinsJobDetails.builder().builds(List.of(summary)).build());

        JenkinsBuildDetails details = JenkinsBuildDetails.builder()
                .number(5)
                .building(true)
                .actions(List.of(createParameterAction("PLATFORM_BUILD_ID", "10")))
                .build();
        when(jenkinsApiClient.getBuildDetails(jobName, 5)).thenReturn(details);
        when(jenkinsApiClient.stopBuild(jobName, 5)).thenReturn(true);

        Optional<Build> resultOpt = recoveryService.recoverStaleBuild(10L);

        assertTrue(resultOpt.isPresent());
        Build recovered = resultOpt.get();
        assertEquals(BuildStatus.ABORTED, recovered.getStatus());
        verify(jenkinsApiClient).stopBuild(jobName, 5);
        assertTrue(recovered.getErrorMessage().contains("Running build #5 stopped on Jenkins"));
    }

    @Test
    @DisplayName("Should authoritatively resolve UNCERTAIN build to SUCCESS based on positive Jenkins build completion")
    void recoverUncertainBuild_SuccessEvidence_ResolvesToSuccessAndReleasesPermit() {
        Build uncertainBuild = Build.builder()
                .id(10L)
                .buildNumber(1)
                .pipeline(testPipeline)
                .user(testUser)
                .repository(testRepo)
                .branch("main")
                .commitHash("abc1234")
                .status(BuildStatus.UNCERTAIN)
                .build();

        String jobName = "cicd_u1_r2_pipeline";
        when(buildRepository.findByIdAndUserId(10L, 1L)).thenReturn(Optional.of(uncertainBuild));
        when(buildRepository.claimUncertainBuildForRecovery(eq(10L), eq(BuildStatus.UNCERTAIN), any(Instant.class), any(Instant.class)))
                .thenReturn(1);
        when(buildRepository.findById(10L)).thenReturn(Optional.of(uncertainBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(inv -> inv.getArgument(0));

        JenkinsBuildSummary summary = JenkinsBuildSummary.builder().number(42).build();
        when(jenkinsApiClient.getJobDetails(jobName)).thenReturn(JenkinsJobDetails.builder().builds(List.of(summary)).build());

        JenkinsBuildDetails details = JenkinsBuildDetails.builder()
                .number(42)
                .building(false)
                .result("SUCCESS")
                .actions(List.of(createParameterAction("PLATFORM_BUILD_ID", "10")))
                .build();
        when(jenkinsApiClient.getBuildDetails(jobName, 42)).thenReturn(details);
        when(buildService.transitionStatus(1L, 10L, BuildStatus.SUCCESS)).thenAnswer(inv -> {
            uncertainBuild.setStatus(BuildStatus.SUCCESS);
            return uncertainBuild;
        });

        Optional<Build> resultOpt = recoveryService.recoverUncertainBuild(1L, 10L);

        assertTrue(resultOpt.isPresent());
        Build recovered = resultOpt.get();
        assertEquals(BuildStatus.SUCCESS, recovered.getStatus());
        assertEquals(42, recovered.getJenkinsBuildNumber());
        assertNotNull(recovered.getCompletedAt());
        assertTrue(recovered.getErrorMessage().contains("completed SUCCESS"));

        // Stage 3 and 4 completed
        verify(stageCoordinator).completeStageSuccess(1L, 10L, 3);
        verify(stageCoordinator).completeStageSuccess(1L, 10L, 4);

        // Concurrency permit released
        verify(concurrencyLimiter).releaseOrRecoverSlot(eq(10L), contains("SUCCESS"));
    }

    @Test
    @DisplayName("Should authoritatively resolve UNCERTAIN build to FAILED based on positive Jenkins build failure")
    void recoverUncertainBuild_FailureEvidence_ResolvesToFailedAndReleasesPermit() {
        Build uncertainBuild = Build.builder()
                .id(10L)
                .buildNumber(1)
                .pipeline(testPipeline)
                .user(testUser)
                .repository(testRepo)
                .branch("main")
                .commitHash("abc1234")
                .status(BuildStatus.UNCERTAIN)
                .build();

        String jobName = "cicd_u1_r2_pipeline";
        when(buildRepository.findByIdAndUserId(10L, 1L)).thenReturn(Optional.of(uncertainBuild));
        when(buildRepository.claimUncertainBuildForRecovery(eq(10L), eq(BuildStatus.UNCERTAIN), any(Instant.class), any(Instant.class)))
                .thenReturn(1);
        when(buildRepository.findById(10L)).thenReturn(Optional.of(uncertainBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(inv -> inv.getArgument(0));

        JenkinsBuildSummary summary = JenkinsBuildSummary.builder().number(43).build();
        when(jenkinsApiClient.getJobDetails(jobName)).thenReturn(JenkinsJobDetails.builder().builds(List.of(summary)).build());

        JenkinsBuildDetails details = JenkinsBuildDetails.builder()
                .number(43)
                .building(false)
                .result("FAILURE")
                .actions(List.of(createParameterAction("PLATFORM_BUILD_ID", "10")))
                .build();
        when(jenkinsApiClient.getBuildDetails(jobName, 43)).thenReturn(details);
        when(buildService.transitionStatus(1L, 10L, BuildStatus.FAILED)).thenAnswer(inv -> {
            uncertainBuild.setStatus(BuildStatus.FAILED);
            return uncertainBuild;
        });

        Optional<Build> resultOpt = recoveryService.recoverUncertainBuild(1L, 10L);

        assertTrue(resultOpt.isPresent());
        Build recovered = resultOpt.get();
        assertEquals(BuildStatus.FAILED, recovered.getStatus());
        assertEquals(43, recovered.getJenkinsBuildNumber());
        assertTrue(recovered.getErrorMessage().contains("completed FAILURE"));

        // Stage 3 failed, Stage 4 completed
        verify(stageCoordinator).completeStageFailure(eq(1L), eq(10L), eq(3), anyString());
        verify(stageCoordinator).completeStageSuccess(1L, 10L, 4);

        // Concurrency permit released
        verify(concurrencyLimiter).releaseOrRecoverSlot(eq(10L), contains("FAILED"));
    }

    @Test
    @DisplayName("Should authoritatively resolve UNCERTAIN build to ABORTED when cancelled on Jenkins")
    void recoverUncertainBuild_AbortedEvidence_ResolvesToAbortedAndReleasesPermit() {
        Build uncertainBuild = Build.builder()
                .id(10L)
                .buildNumber(1)
                .pipeline(testPipeline)
                .user(testUser)
                .repository(testRepo)
                .jenkinsQueueId(99L)
                .status(BuildStatus.UNCERTAIN)
                .build();

        when(buildRepository.findByIdAndUserId(10L, 1L)).thenReturn(Optional.of(uncertainBuild));
        when(buildRepository.claimUncertainBuildForRecovery(eq(10L), eq(BuildStatus.UNCERTAIN), any(Instant.class), any(Instant.class)))
                .thenReturn(1);
        when(buildRepository.findById(10L)).thenReturn(Optional.of(uncertainBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(inv -> inv.getArgument(0));

        JenkinsQueueItem item = JenkinsQueueItem.builder()
                .id(99L)
                .cancelled(true)
                .actions(List.of(createParameterAction("PLATFORM_BUILD_ID", "10")))
                .build();
        when(jenkinsApiClient.getQueueItem(99L)).thenReturn(item);
        when(buildService.transitionStatus(1L, 10L, BuildStatus.ABORTED)).thenAnswer(inv -> {
            uncertainBuild.setStatus(BuildStatus.ABORTED);
            return uncertainBuild;
        });

        Optional<Build> resultOpt = recoveryService.recoverUncertainBuild(1L, 10L);

        assertTrue(resultOpt.isPresent());
        Build recovered = resultOpt.get();
        assertEquals(BuildStatus.ABORTED, recovered.getStatus());
        assertTrue(recovered.getErrorMessage().contains("cancelled on Jenkins"));

        // Concurrency permit released
        verify(concurrencyLimiter).releaseOrRecoverSlot(eq(10L), contains("ABORTED"));
    }

    @Test
    @DisplayName("Should retain UNCERTAIN status and preserve permit when authoritative evidence is unavailable")
    void recoverUncertainBuild_EvidenceUnavailable_RetainsUncertainAndPermit() {
        Build uncertainBuild = Build.builder()
                .id(10L)
                .buildNumber(1)
                .pipeline(testPipeline)
                .user(testUser)
                .repository(testRepo)
                .errorMessage("Original uncertain trigger timeout")
                .status(BuildStatus.UNCERTAIN)
                .build();

        String jobName = "cicd_u1_r2_pipeline";
        when(buildRepository.findByIdAndUserId(10L, 1L)).thenReturn(Optional.of(uncertainBuild));
        when(buildRepository.claimUncertainBuildForRecovery(eq(10L), eq(BuildStatus.UNCERTAIN), any(Instant.class), any(Instant.class)))
                .thenReturn(1);
        when(buildRepository.findById(10L)).thenReturn(Optional.of(uncertainBuild));

        // Controller error or empty builds list
        when(jenkinsApiClient.getJobDetails(jobName)).thenThrow(new RuntimeException("Jenkins controller offline"));

        Optional<Build> resultOpt = recoveryService.recoverUncertainBuild(1L, 10L);

        assertTrue(resultOpt.isPresent());
        Build recovered = resultOpt.get();
        // Status remains UNCERTAIN!
        assertEquals(BuildStatus.UNCERTAIN, recovered.getStatus());

        // Concurrency permit is NEVER released!
        verify(concurrencyLimiter, never()).releaseOrRecoverSlot(anyLong(), anyString());
        verify(concurrencyLimiter, never()).releaseSlot(anyLong());
        verify(stageCoordinator, never()).completeStageSuccess(anyLong(), anyLong(), anyInt());
    }

    @Test
    @DisplayName("Should skip recovery idempotently if build was already resolved to terminal status")
    void recoverUncertainBuild_AlreadyResolvedTerminal_IdempotentReturn() {
        Build resolvedBuild = Build.builder()
                .id(10L)
                .buildNumber(1)
                .pipeline(testPipeline)
                .user(testUser)
                .repository(testRepo)
                .status(BuildStatus.SUCCESS)
                .build();

        when(buildRepository.findByIdAndUserId(10L, 1L)).thenReturn(Optional.of(resolvedBuild));

        Optional<Build> resultOpt = recoveryService.recoverUncertainBuild(1L, 10L);

        assertTrue(resultOpt.isPresent());
        assertEquals(BuildStatus.SUCCESS, resultOpt.get().getStatus());

        // Does not query Jenkins
        verify(jenkinsApiClient, never()).getJobDetails(anyString());
        verify(buildRepository, never()).claimUncertainBuildForRecovery(anyLong(), any(), any(), any());
    }

    @Test
    @DisplayName("Should return existing build if concurrent recovery attempt holds the claim")
    void recoverUncertainBuild_ConcurrentClaim_ReturnsCurrentBuildIdempotently() {
        Build uncertainBuild = Build.builder()
                .id(10L)
                .pipeline(testPipeline)
                .user(testUser)
                .repository(testRepo)
                .status(BuildStatus.UNCERTAIN)
                .build();

        when(buildRepository.findByIdAndUserId(10L, 1L)).thenReturn(Optional.of(uncertainBuild));
        // Concurrent recovery attempt already claimed it!
        when(buildRepository.claimUncertainBuildForRecovery(eq(10L), eq(BuildStatus.UNCERTAIN), any(Instant.class), any(Instant.class)))
                .thenReturn(0);
        when(buildRepository.findById(10L)).thenReturn(Optional.of(uncertainBuild));

        Optional<Build> resultOpt = recoveryService.recoverUncertainBuild(1L, 10L);

        assertTrue(resultOpt.isPresent());
        assertEquals(BuildStatus.UNCERTAIN, resultOpt.get().getStatus());

        // Does not inspect Jenkins
        verify(jenkinsApiClient, never()).getJobDetails(anyString());
    }

    @Test
    @DisplayName("Should enforce tenant scoping and reject unauthorized user recovery attempt")
    void recoverUncertainBuild_TenantScoping_RejectsUnauthorizedUser() {
        when(buildRepository.findByIdAndUserId(10L, 999L)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () -> recoveryService.recoverUncertainBuild(999L, 10L));
    }

    @Test
    @DisplayName("Should strictly never trigger Jenkins jobs during recovery operations")
    void recoverUncertainBuild_StrictNoRetriggerGuarantee() {
        Build uncertainBuild = Build.builder()
                .id(10L)
                .pipeline(testPipeline)
                .user(testUser)
                .repository(testRepo)
                .status(BuildStatus.UNCERTAIN)
                .build();

        when(buildRepository.findByIdAndUserId(10L, 1L)).thenReturn(Optional.of(uncertainBuild));
        when(buildRepository.claimUncertainBuildForRecovery(eq(10L), eq(BuildStatus.UNCERTAIN), any(Instant.class), any(Instant.class)))
                .thenReturn(1);
        when(buildRepository.findById(10L)).thenReturn(Optional.of(uncertainBuild));
        when(jenkinsApiClient.getJobDetails(anyString())).thenReturn(JenkinsJobDetails.builder().builds(Collections.emptyList()).build());

        recoveryService.recoverUncertainBuild(1L, 10L);

        // Positive guarantee: Never triggers Jenkins
        verify(jenkinsApiClient, never()).triggerBuild(anyString());
        verify(jenkinsApiClient, never()).triggerBuildWithParameters(anyString(), anyMap());
    }

    @Test
    @DisplayName("Should not repeat Stage 4 finalization during recovery if Stage 4 was already finalized")
    void recoverUncertainBuild_WhenStage4AlreadyFinalized_DoesNotRepeatFinalization() {
        Build uncertainBuild = Build.builder()
                .id(10L)
                .pipeline(testPipeline)
                .user(testUser)
                .repository(testRepo)
                .status(BuildStatus.UNCERTAIN)
                .build();

        String jobName = "cicd_u1_r2_pipeline";
        when(buildRepository.findByIdAndUserId(10L, 1L)).thenReturn(Optional.of(uncertainBuild));
        when(buildRepository.claimUncertainBuildForRecovery(eq(10L), eq(BuildStatus.UNCERTAIN), any(Instant.class), any(Instant.class)))
                .thenReturn(1);
        when(buildRepository.findById(10L)).thenReturn(Optional.of(uncertainBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(inv -> inv.getArgument(0));

        JenkinsBuildSummary summary = JenkinsBuildSummary.builder().number(42).build();
        when(jenkinsApiClient.getJobDetails(jobName)).thenReturn(JenkinsJobDetails.builder().builds(List.of(summary)).build());

        JenkinsBuildDetails details = JenkinsBuildDetails.builder()
                .number(42)
                .building(false)
                .result("SUCCESS")
                .actions(List.of(createParameterAction("PLATFORM_BUILD_ID", "10")))
                .build();
        when(jenkinsApiClient.getBuildDetails(jobName, 42)).thenReturn(details);
        when(buildService.transitionStatus(1L, 10L, BuildStatus.SUCCESS)).thenAnswer(inv -> {
            uncertainBuild.setStatus(BuildStatus.SUCCESS);
            return uncertainBuild;
        });

        // Stage 4 was ALREADY finalized when uncertainty was recorded
        when(stageCoordinator.isStageCompleted(1L, 10L, 4)).thenReturn(true);

        Optional<Build> resultOpt = recoveryService.recoverUncertainBuild(1L, 10L);

        assertTrue(resultOpt.isPresent());
        assertEquals(BuildStatus.SUCCESS, resultOpt.get().getStatus());

        // Stage 3 completed
        verify(stageCoordinator).completeStageSuccess(1L, 10L, 3);

        // Stage 4 was already finalized: MUST NOT call startStage(4) or completeStageSuccess(4)
        verify(stageCoordinator, never()).startStage(1L, 10L, 4);
        verify(stageCoordinator, never()).completeStageSuccess(1L, 10L, 4);

        // Concurrency permit released
        verify(concurrencyLimiter).releaseOrRecoverSlot(eq(10L), contains("SUCCESS"));
    }

    @Test
    @DisplayName("Should complete Stage 4 finalization during recovery if Stage 4 was not yet finalized")
    void recoverUncertainBuild_WhenStage4NotFinalized_CompletesStages3And4() {
        Build uncertainBuild = Build.builder()
                .id(10L)
                .pipeline(testPipeline)
                .user(testUser)
                .repository(testRepo)
                .status(BuildStatus.UNCERTAIN)
                .build();

        String jobName = "cicd_u1_r2_pipeline";
        when(buildRepository.findByIdAndUserId(10L, 1L)).thenReturn(Optional.of(uncertainBuild));
        when(buildRepository.claimUncertainBuildForRecovery(eq(10L), eq(BuildStatus.UNCERTAIN), any(Instant.class), any(Instant.class)))
                .thenReturn(1);
        when(buildRepository.findById(10L)).thenReturn(Optional.of(uncertainBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(inv -> inv.getArgument(0));

        JenkinsBuildSummary summary = JenkinsBuildSummary.builder().number(42).build();
        when(jenkinsApiClient.getJobDetails(jobName)).thenReturn(JenkinsJobDetails.builder().builds(List.of(summary)).build());

        JenkinsBuildDetails details = JenkinsBuildDetails.builder()
                .number(42)
                .building(false)
                .result("SUCCESS")
                .actions(List.of(createParameterAction("PLATFORM_BUILD_ID", "10")))
                .build();
        when(jenkinsApiClient.getBuildDetails(jobName, 42)).thenReturn(details);
        when(buildService.transitionStatus(1L, 10L, BuildStatus.SUCCESS)).thenAnswer(inv -> {
            uncertainBuild.setStatus(BuildStatus.SUCCESS);
            return uncertainBuild;
        });

        // Stage 4 was NOT yet finalized
        when(stageCoordinator.isStageCompleted(1L, 10L, 4)).thenReturn(false);

        Optional<Build> resultOpt = recoveryService.recoverUncertainBuild(1L, 10L);

        assertTrue(resultOpt.isPresent());
        assertEquals(BuildStatus.SUCCESS, resultOpt.get().getStatus());

        // Both Stage 3 and Stage 4 completed
        verify(stageCoordinator).completeStageSuccess(1L, 10L, 3);
        verify(stageCoordinator).startStage(1L, 10L, 4);
        verify(stageCoordinator).completeStageSuccess(1L, 10L, 4);

        // Concurrency permit released
        verify(concurrencyLimiter).releaseOrRecoverSlot(eq(10L), contains("SUCCESS"));
    }
}
