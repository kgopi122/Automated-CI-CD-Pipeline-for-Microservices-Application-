package com.platform.cicd.jenkins;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.user.User;
import com.platform.cicd.jenkins.JenkinsAction;
import com.platform.cicd.jenkins.JenkinsParameterValue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class JenkinsCancellationAndRaceTest {

    @Mock
    private JenkinsApiClient jenkinsApiClient;

    @Mock
    private BuildRepository buildRepository;

    @Mock
    private JenkinsJobRepository jenkinsJobRepository;

    @Mock
    private JenkinsRecoveryService jenkinsRecoveryService;

    @Mock
    private JenkinsBuildStateManager jenkinsBuildStateManager;

    @InjectMocks
    private JenkinsService jenkinsService;

    private User testUser;
    private Repository testRepo;
    private Pipeline testPipeline;
    private Build testBuild;

    @BeforeEach
    void setUp() {
        testUser = User.builder().id(1L).username("testuser").build();
        testRepo = Repository.builder()
                .id(10L)
                .repoName("test-repo")
                .ownerName("testuser")
                .fullName("testuser/test-repo")
                .cloneUrl("http://github.com/testuser/test-repo.git")
                .user(testUser)
                .build();
        testPipeline = Pipeline.builder().id(20L).name("test-pipe").user(testUser).repository(testRepo).build();
        testBuild = Build.builder()
                .id(100L)
                .buildNumber(1)
                .user(testUser)
                .repository(testRepo)
                .pipeline(testPipeline)
                .status(BuildStatus.PENDING)
                .build();
    }

    @Test
    @DisplayName("Scenario 1: Cancellation wins before a worker claims the build")
    void testCancellationWinsBeforeWorkerClaim() {
        when(buildRepository.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(testBuild));

        Build abortedBuild = Build.builder()
                .id(100L)
                .buildNumber(1)
                .user(testUser)
                .repository(testRepo)
                .pipeline(testPipeline)
                .status(BuildStatus.ABORTED)
                .errorMessage("Build cancelled by user before execution")
                .build();
        when(jenkinsBuildStateManager.recordPendingCancelled(100L, 1L)).thenReturn(abortedBuild);

        Build cancelled = jenkinsService.cancelBuild(1L, 100L);

        assertNotNull(cancelled);
        assertEquals(BuildStatus.ABORTED, cancelled.getStatus());
        verify(jenkinsBuildStateManager).recordPendingCancelled(100L, 1L);
        verifyNoInteractions(jenkinsApiClient);

        // Subsequent worker attempt to claim the build fails
        when(jenkinsBuildStateManager.claimBuildForTrigger(1L, 100L))
                .thenThrow(new ResourceConflictException("Cannot trigger build #1 with status ABORTED. Only PENDING builds can be claimed and triggered."));

        assertThrows(ResourceConflictException.class, () -> jenkinsService.triggerPlatformBuild(1L, 100L));
    }

    @Test
    @DisplayName("Scenario 2: Worker claim wins before cancellation")
    void testWorkerClaimWinsBeforeCancellation() {
        testBuild.setStatus(BuildStatus.PENDING);
        Build triggeringBuild = Build.builder()
                .id(100L)
                .buildNumber(1)
                .user(testUser)
                .repository(testRepo)
                .pipeline(testPipeline)
                .status(BuildStatus.TRIGGERING)
                .build();

        // Worker claims PENDING -> TRIGGERING
        when(jenkinsBuildStateManager.claimBuildForTrigger(1L, 100L)).thenReturn(triggeringBuild);
        when(jenkinsApiClient.jobExists(anyString())).thenReturn(true);
        when(jenkinsApiClient.triggerBuildWithParameters(anyString(), anyMap())).thenReturn("http://localhost:8081/queue/item/77/");
        when(jenkinsApiClient.extractQueueId("http://localhost:8081/queue/item/77/")).thenReturn(77L);

        Build queuedBuild = Build.builder()
                .id(100L)
                .buildNumber(1)
                .user(testUser)
                .repository(testRepo)
                .pipeline(testPipeline)
                .status(BuildStatus.QUEUED)
                .jenkinsQueueId(77L)
                .build();
        when(jenkinsBuildStateManager.recordTriggerSuccess(100L, "http://localhost:8081/queue/item/77/", 77L))
                .thenReturn(queuedBuild);

        Build triggered = jenkinsService.triggerPlatformBuild(1L, 100L);
        assertEquals(BuildStatus.QUEUED, triggered.getStatus());

        // Subsequent user cancellation on QUEUED build cancels the queue item on Jenkins
        when(buildRepository.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(queuedBuild));
        when(jenkinsApiClient.cancelQueueItem(77L)).thenReturn(true);

        Build abortedBuild = Build.builder()
                .id(100L)
                .user(testUser)
                .status(BuildStatus.ABORTED)
                .build();
        when(jenkinsBuildStateManager.recordQueueCancelled(100L)).thenReturn(abortedBuild);

        Build cancelled = jenkinsService.cancelBuild(1L, 100L);
        assertEquals(BuildStatus.ABORTED, cancelled.getStatus());
        verify(jenkinsApiClient).cancelQueueItem(77L);
    }

    @Test
    @DisplayName("Scenario 3: Cancellation races with Jenkins trigger submission (aborts before network call)")
    void testCancellationRacesWithTriggerSubmission_AbortsBeforeCallingJenkins() {
        Build triggeringBuild = Build.builder()
                .id(100L)
                .buildNumber(1)
                .user(testUser)
                .repository(testRepo)
                .pipeline(testPipeline)
                .status(BuildStatus.TRIGGERING)
                .build();
        when(jenkinsBuildStateManager.claimBuildForTrigger(1L, 100L)).thenReturn(triggeringBuild);
        when(jenkinsApiClient.jobExists(anyString())).thenReturn(true);

        // In the database, user requested cancellation before trigger HTTP request was submitted
        Build flaggedBuild = Build.builder()
                .id(100L)
                .buildNumber(1)
                .user(testUser)
                .repository(testRepo)
                .pipeline(testPipeline)
                .status(BuildStatus.CANCELLATION_REQUESTED)
                .build();
        when(buildRepository.findById(100L)).thenReturn(Optional.of(flaggedBuild));

        assertThrows(ResourceConflictException.class, () -> jenkinsService.triggerPlatformBuild(1L, 100L));

        verify(jenkinsBuildStateManager).recordTriggerCancelled(eq(100L), isNull(), isNull(), contains("Cancelled by user before trigger"));
        verify(jenkinsApiClient, never()).triggerBuildWithParameters(anyString(), anyMap());
    }

    @Test
    @DisplayName("Scenario 4: Jenkins accepts a trigger while cancellation was requested (worker cancels newly created queue item)")
    void testJenkinsAcceptsTriggerWhileCancellationRequested_WorkerCancelsQueueItem() {
        Build triggeringBuild = Build.builder()
                .id(100L)
                .buildNumber(1)
                .user(testUser)
                .repository(testRepo)
                .pipeline(testPipeline)
                .status(BuildStatus.TRIGGERING)
                .build();
        when(jenkinsBuildStateManager.claimBuildForTrigger(1L, 100L)).thenReturn(triggeringBuild);
        when(jenkinsApiClient.jobExists(anyString())).thenReturn(true);
        when(buildRepository.findById(100L)).thenReturn(Optional.of(triggeringBuild));
        when(jenkinsApiClient.triggerBuildWithParameters(anyString(), anyMap())).thenReturn("http://localhost:8081/queue/item/77/");
        when(jenkinsApiClient.extractQueueId("http://localhost:8081/queue/item/77/")).thenReturn(77L);

        // recordTriggerSuccess returns null because CANCELLATION_REQUESTED was set while HTTP was in-flight
        when(jenkinsBuildStateManager.recordTriggerSuccess(100L, "http://localhost:8081/queue/item/77/", 77L))
                .thenReturn(null);
        when(jenkinsApiClient.cancelQueueItem(77L)).thenReturn(true);

        Build abortedBuild = Build.builder()
                .id(100L)
                .user(testUser)
                .status(BuildStatus.ABORTED)
                .build();
        when(jenkinsBuildStateManager.recordTriggerCancelled(eq(100L), anyString(), eq(77L), anyString()))
                .thenReturn(abortedBuild);

        Build result = jenkinsService.triggerPlatformBuild(1L, 100L);

        assertNotNull(result);
        assertEquals(BuildStatus.ABORTED, result.getStatus());
        verify(jenkinsApiClient).cancelQueueItem(77L);
        verify(jenkinsBuildStateManager).recordTriggerCancelled(eq(100L), eq("http://localhost:8081/queue/item/77/"), eq(77L), contains("cancelled"));
    }

    @Test
    @DisplayName("Scenario 5: Queued Jenkins job cancellation succeeds")
    void testQueuedJobCancellationSucceeds() {
        testBuild.setStatus(BuildStatus.QUEUED);
        testBuild.setJenkinsQueueId(88L);
        testBuild.setJenkinsQueueUrl("http://localhost:8081/queue/item/88/");
        when(buildRepository.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(testBuild));
        when(jenkinsApiClient.cancelQueueItem(88L)).thenReturn(true);

        Build abortedBuild = Build.builder().id(100L).status(BuildStatus.ABORTED).build();
        when(jenkinsBuildStateManager.recordQueueCancelled(100L)).thenReturn(abortedBuild);

        Build cancelled = jenkinsService.cancelBuild(1L, 100L);

        assertEquals(BuildStatus.ABORTED, cancelled.getStatus());
        verify(jenkinsApiClient).cancelQueueItem(88L);
        verify(jenkinsBuildStateManager).recordQueueCancelled(100L);
    }

    @Test
    @DisplayName("Scenario 6: Running Jenkins build cancellation succeeds")
    void testRunningBuildCancellationSucceeds() {
        testBuild.setStatus(BuildStatus.BUILDING);
        testBuild.setJenkinsBuildNumber(14);
        when(buildRepository.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(testBuild));
        when(jenkinsApiClient.stopBuild(anyString(), eq(14))).thenReturn(true);

        Build abortedBuild = Build.builder().id(100L).status(BuildStatus.ABORTED).build();
        when(jenkinsBuildStateManager.recordBuildStopped(eq(100L), anyString())).thenReturn(abortedBuild);

        Build cancelled = jenkinsService.cancelBuild(1L, 100L);

        assertEquals(BuildStatus.ABORTED, cancelled.getStatus());
        verify(jenkinsApiClient).stopBuild(anyString(), eq(14));
        verify(jenkinsBuildStateManager).recordBuildStopped(eq(100L), contains("stopped by user"));
    }

    @Test
    @DisplayName("Scenario 7: Jenkins timeout produces an uncertain outcome")
    void testJenkinsTimeoutProducesUncertainOutcome() {
        testBuild.setStatus(BuildStatus.QUEUED);
        testBuild.setJenkinsQueueId(88L);
        when(buildRepository.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(testBuild));
        when(jenkinsApiClient.cancelQueueItem(88L))
                .thenThrow(new JenkinsTimeoutException("Read timed out", "queue-88", new RuntimeException()));

        Build uncertainBuild = Build.builder().id(100L).status(BuildStatus.UNCERTAIN).build();
        when(jenkinsBuildStateManager.recordTriggerUncertain(eq(100L), anyString())).thenReturn(uncertainBuild);

        Build result = jenkinsService.cancelBuild(1L, 100L);

        assertEquals(BuildStatus.UNCERTAIN, result.getStatus());
        verify(jenkinsBuildStateManager).recordTriggerUncertain(eq(100L), contains("timed out"));
    }

    @Test
    @DisplayName("Scenario 8: Duplicate cancellation requests (idempotent, zero remote calls)")
    void testDuplicateCancellationRequests_Idempotent() {
        testBuild.setStatus(BuildStatus.ABORTED);
        when(buildRepository.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(testBuild));

        Build result = jenkinsService.cancelBuild(1L, 100L);

        assertEquals(BuildStatus.ABORTED, result.getStatus());
        verifyNoInteractions(jenkinsApiClient);
        verifyNoInteractions(jenkinsBuildStateManager);
    }

    @Test
    @DisplayName("Scenario 9: Cross-tenant cancellation attempts throw 404 ResourceNotFoundException")
    void testCrossTenantCancellation_ThrowsNotFound() {
        when(buildRepository.findByIdAndUserId(100L, 999L)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () -> jenkinsService.cancelBuild(999L, 100L));
        verifyNoInteractions(jenkinsApiClient);
        verifyNoInteractions(jenkinsBuildStateManager);
    }

    @Test
    @DisplayName("Scenario 10: Idle Jenkins/empty scan on UNCERTAIN build retains UNCERTAIN (never falsely ABORTED)")
    void testApplicationRestartDuringUncertainCancellation_EmptyScanRetainsUncertain() {
        testBuild.setStatus(BuildStatus.UNCERTAIN);
        when(buildRepository.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(testBuild));

        // Reconcile with Jenkins: active queue empty, recent builds empty
        JenkinsQueueInfo emptyQueue = new JenkinsQueueInfo();
        emptyQueue.setItems(Collections.emptyList());
        when(jenkinsApiClient.getQueue()).thenReturn(emptyQueue);

        JenkinsJobDetails jobDetails = new JenkinsJobDetails();
        jobDetails.setBuilds(Collections.emptyList());
        when(jenkinsApiClient.getJobDetails(anyString())).thenReturn(jobDetails);

        Build uncertainBuild = Build.builder().id(100L).status(BuildStatus.UNCERTAIN).build();
        when(jenkinsBuildStateManager.recordTriggerUncertain(eq(100L), anyString())).thenReturn(uncertainBuild);

        Build result = jenkinsService.cancelBuild(1L, 100L);

        assertEquals(BuildStatus.UNCERTAIN, result.getStatus());
        verify(jenkinsBuildStateManager).recordTriggerUncertain(eq(100L), contains("Cancellation outcome cannot be positively established"));
        // Never automatically retriggered
        verify(jenkinsApiClient, never()).triggerBuildWithParameters(anyString(), anyMap());
    }

    @Test
    @DisplayName("Scenario 10b: Positive evidence on UNCERTAIN build (running build found and stopped on Jenkins) transitions to ABORTED")
    void testUncertainCancellation_PositiveEvidenceRunningBuild_TransitionsToAborted() {
        testBuild.setStatus(BuildStatus.UNCERTAIN);
        when(buildRepository.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(testBuild));

        JenkinsQueueInfo emptyQueue = new JenkinsQueueInfo();
        emptyQueue.setItems(Collections.emptyList());
        when(jenkinsApiClient.getQueue()).thenReturn(emptyQueue);

        JenkinsJobDetails jobDetails = new JenkinsJobDetails();
        JenkinsBuildSummary summary = JenkinsBuildSummary.builder().number(7).build();
        jobDetails.setBuilds(List.of(summary));
        when(jenkinsApiClient.getJobDetails(anyString())).thenReturn(jobDetails);

        JenkinsBuildDetails details = new JenkinsBuildDetails();
        details.setNumber(7);
        details.setBuilding(true);
        details.setActions(List.of(
                JenkinsAction.builder()
                        .parameters(List.of(JenkinsParameterValue.builder()
                                .name(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME)
                                .value("100")
                                .build()))
                        .build()
        ));
        when(jenkinsApiClient.getBuildDetails(anyString(), eq(7))).thenReturn(details);

        Build abortedBuild = Build.builder().id(100L).status(BuildStatus.ABORTED).build();
        when(jenkinsBuildStateManager.recordBuildStopped(eq(100L), contains("Running build #7 stopped"))).thenReturn(abortedBuild);

        Build result = jenkinsService.cancelBuild(1L, 100L);

        assertEquals(BuildStatus.ABORTED, result.getStatus());
        verify(jenkinsApiClient).stopBuild(anyString(), eq(7));
        verify(jenkinsBuildStateManager).recordBuildStopped(eq(100L), contains("Running build #7 stopped"));
        verify(jenkinsApiClient, never()).triggerBuildWithParameters(anyString(), anyMap());
    }

    @Test
    @DisplayName("Scenario 10c: Positive evidence on UNCERTAIN build (queue item found and cancelled on Jenkins) transitions to ABORTED")
    void testUncertainCancellation_PositiveEvidenceQueueItem_TransitionsToAborted() {
        testBuild.setStatus(BuildStatus.UNCERTAIN);
        when(buildRepository.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(testBuild));

        JenkinsQueueItem queueItem = JenkinsQueueItem.builder()
                .id(999L)
                .task(JenkinsNamedObject.builder().name("cicd_u1_r10_pipeline").build())
                .actions(List.of(
                        JenkinsAction.builder()
                                .parameters(List.of(JenkinsParameterValue.builder()
                                        .name(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME)
                                        .value("100")
                                        .build()))
                                .build()
                ))
                .build();

        JenkinsQueueInfo queueInfo = new JenkinsQueueInfo();
        queueInfo.setItems(List.of(queueItem));
        when(jenkinsApiClient.getQueue()).thenReturn(queueInfo);

        Build abortedBuild = Build.builder().id(100L).status(BuildStatus.ABORTED).build();
        when(jenkinsBuildStateManager.recordQueueCancelled(eq(100L))).thenReturn(abortedBuild);

        Build result = jenkinsService.cancelBuild(1L, 100L);

        assertEquals(BuildStatus.ABORTED, result.getStatus());
        verify(jenkinsApiClient).cancelQueueItem(999L);
        verify(jenkinsBuildStateManager).recordQueueCancelled(eq(100L));
        verify(jenkinsApiClient, never()).triggerBuildWithParameters(anyString(), anyMap());
    }

    @Test
    @DisplayName("Scenario 11: Build already completed on Jenkins with SUCCESS before cancellation (does not falsely report ABORTED)")
    void testBuildAlreadyCompletedOnJenkins_DoesNotFalselyReportAborted() {
        testBuild.setStatus(BuildStatus.QUEUED);
        testBuild.setJenkinsQueueId(88L);
        when(buildRepository.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(testBuild));
        when(jenkinsApiClient.cancelQueueItem(88L)).thenReturn(false); // Departed queue

        // Reconcile: Not in queue, found in builds as completed SUCCESS
        JenkinsQueueInfo emptyQueue = new JenkinsQueueInfo();
        emptyQueue.setItems(Collections.emptyList());
        when(jenkinsApiClient.getQueue()).thenReturn(emptyQueue);

        JenkinsJobDetails jobDetails = new JenkinsJobDetails();
        JenkinsBuildSummary summary = JenkinsBuildSummary.builder().number(5).build();
        jobDetails.setBuilds(List.of(summary));
        when(jenkinsApiClient.getJobDetails(anyString())).thenReturn(jobDetails);

        JenkinsAction action = JenkinsAction.builder()
                .parameters(List.of(JenkinsParameterValue.builder()
                        .name(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME)
                        .value("100")
                        .build()))
                .build();
        JenkinsBuildDetails completedDetails = JenkinsBuildDetails.builder()
                .number(5)
                .building(false)
                .result("SUCCESS")
                .actions(List.of(action))
                .build();
        when(jenkinsApiClient.getBuildDetails(anyString(), eq(5))).thenReturn(completedDetails);

        // Attempt to cancel throws ResourceConflictException and records SUCCESS
        assertThrows(ResourceConflictException.class, () -> jenkinsService.cancelBuild(1L, 100L));

        verify(jenkinsBuildStateManager).recordBuildCompleted(eq(100L), eq(BuildStatus.SUCCESS), contains("SUCCESS before cancellation"));
        verify(jenkinsBuildStateManager, never()).recordBuildStopped(eq(100L), anyString());
    }

    @Test
    @DisplayName("Scenario 12: Queued item cancellation discovers item promoted to running build (stops running build)")
    void testQueuedItemPromotedToRunningBuild_StopsRunningBuild() {
        testBuild.setStatus(BuildStatus.QUEUED);
        testBuild.setJenkinsQueueId(88L);
        when(buildRepository.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(testBuild));
        when(jenkinsApiClient.cancelQueueItem(88L)).thenReturn(false); // Queue removal returned false because promoted

        // Reconcile finds it running as build #6
        JenkinsQueueInfo emptyQueue = new JenkinsQueueInfo();
        emptyQueue.setItems(Collections.emptyList());
        when(jenkinsApiClient.getQueue()).thenReturn(emptyQueue);

        JenkinsJobDetails jobDetails = new JenkinsJobDetails();
        JenkinsBuildSummary summary = JenkinsBuildSummary.builder().number(6).build();
        jobDetails.setBuilds(List.of(summary));
        when(jenkinsApiClient.getJobDetails(anyString())).thenReturn(jobDetails);

        JenkinsAction action = JenkinsAction.builder()
                .parameters(List.of(JenkinsParameterValue.builder()
                        .name(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME)
                        .value("100")
                        .build()))
                .build();
        JenkinsBuildDetails runningDetails = JenkinsBuildDetails.builder()
                .number(6)
                .building(true)
                .actions(List.of(action))
                .build();
        when(jenkinsApiClient.getBuildDetails(anyString(), eq(6))).thenReturn(runningDetails);
        when(jenkinsApiClient.stopBuild(anyString(), eq(6))).thenReturn(true);

        Build abortedBuild = Build.builder().id(100L).status(BuildStatus.ABORTED).build();
        when(jenkinsBuildStateManager.recordBuildStopped(eq(100L), anyString())).thenReturn(abortedBuild);

        Build result = jenkinsService.cancelBuild(1L, 100L);

        assertEquals(BuildStatus.ABORTED, result.getStatus());
        verify(jenkinsApiClient).stopBuild(anyString(), eq(6));
        verify(jenkinsBuildStateManager).recordBuildStopped(eq(100L), contains("Running build #6 stopped"));
    }
}

