package com.platform.cicd.jenkins;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.user.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class JenkinsServiceTest {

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

    @Test
    @DisplayName("Should verify controller connectivity via health check")
    void isConnected() {
        when(jenkinsApiClient.checkHealth()).thenReturn(true);

        assertTrue(jenkinsService.isConnected());
        verify(jenkinsApiClient).checkHealth();
    }

    @Test
    @DisplayName("Should retrieve controller system info")
    void getSystemInfo() {
        JenkinsSystemInfo expected = JenkinsSystemInfo.builder().mode("NORMAL").numExecutors(2).build();
        when(jenkinsApiClient.getSystemInfo()).thenReturn(expected);

        JenkinsSystemInfo actual = jenkinsService.getSystemInfo();
        assertNotNull(actual);
        assertEquals(2, actual.getNumExecutors());
        verify(jenkinsApiClient).getSystemInfo();
    }

    @Test
    @DisplayName("Should check whether job exists")
    void jobExists() {
        when(jenkinsApiClient.jobExists("ci-build")).thenReturn(true);

        assertTrue(jenkinsService.jobExists("ci-build"));
        verify(jenkinsApiClient).jobExists("ci-build");
    }

    @Test
    @DisplayName("Should reject invalid job names with path traversal or blank")
    void jobExists_InvalidJobName() {
        assertThrows(IllegalArgumentException.class, () -> jenkinsService.jobExists(""));
        assertThrows(IllegalArgumentException.class, () -> jenkinsService.jobExists("   "));
        assertThrows(IllegalArgumentException.class, () -> jenkinsService.jobExists("../job-outside"));
        assertThrows(IllegalArgumentException.class, () -> jenkinsService.jobExists("job/outside"));
    }

    @Test
    @DisplayName("Should retrieve job details")
    void getJobDetails() {
        JenkinsJobDetails expected = JenkinsJobDetails.builder().name("sample-job").color("blue").build();
        when(jenkinsApiClient.getJobDetails("sample-job")).thenReturn(expected);

        JenkinsJobDetails actual = jenkinsService.getJobDetails("sample-job");
        assertNotNull(actual);
        assertEquals("sample-job", actual.getName());
        verify(jenkinsApiClient).getJobDetails("sample-job");
    }

    @Test
    @DisplayName("Should retrieve build details")
    void getBuildDetails() {
        JenkinsBuildDetails expected = JenkinsBuildDetails.builder().number(5).result("SUCCESS").build();
        when(jenkinsApiClient.getBuildDetails("sample-job", 5)).thenReturn(expected);

        JenkinsBuildDetails actual = jenkinsService.getBuildDetails("sample-job", 5);
        assertNotNull(actual);
        assertEquals(5, actual.getNumber());
        assertEquals("SUCCESS", actual.getResult());
        verify(jenkinsApiClient).getBuildDetails("sample-job", 5);
    }

    @Test
    @DisplayName("Should validate build number must be positive")
    void getBuildDetails_InvalidBuildNumber() {
        assertThrows(IllegalArgumentException.class, () -> jenkinsService.getBuildDetails("sample-job", 0));
        assertThrows(IllegalArgumentException.class, () -> jenkinsService.getBuildDetails("sample-job", -1));
    }

    @Test
    @DisplayName("Should retrieve console output")
    void getConsoleOutput() {
        when(jenkinsApiClient.getConsoleOutput("sample-job", 1)).thenReturn("Build log output");

        String logs = jenkinsService.getConsoleOutput("sample-job", 1);
        assertEquals("Build log output", logs);
        verify(jenkinsApiClient).getConsoleOutput("sample-job", 1);
    }

    @Test
    @DisplayName("Should retrieve queue information")
    void getQueue() {
        JenkinsQueueInfo expected = JenkinsQueueInfo.builder().items(List.of()).build();
        when(jenkinsApiClient.getQueue()).thenReturn(expected);

        JenkinsQueueInfo actual = jenkinsService.getQueue();
        assertNotNull(actual);
        verify(jenkinsApiClient).getQueue();
    }

    @Test
    @DisplayName("Should generate deterministic job name for user, repository, and job type")
    void generateJobName_Success() {
        String jobName = jenkinsService.generateJobName(42L, 100L, "pipeline");
        assertEquals("cicd_u42_r100_pipeline", jobName);

        String defaultJobName = jenkinsService.generateJobName(1L, 2L, null);
        assertEquals("cicd_u1_r2_pipeline", defaultJobName);
    }

    @Test
    @DisplayName("Should reject invalid parameters when generating job name")
    void generateJobName_InvalidInputs() {
        assertThrows(IllegalArgumentException.class, () -> jenkinsService.generateJobName(null, 1L, "pipeline"));
        assertThrows(IllegalArgumentException.class, () -> jenkinsService.generateJobName(0L, 1L, "pipeline"));
        assertThrows(IllegalArgumentException.class, () -> jenkinsService.generateJobName(1L, null, "pipeline"));
        assertThrows(IllegalArgumentException.class, () -> jenkinsService.generateJobName(1L, -5L, "pipeline"));
        assertThrows(IllegalArgumentException.class, () -> jenkinsService.generateJobName(1L, 1L, "invalid/type"));
    }

    @Test
    @DisplayName("Should create pipeline job with generated XML and return job name")
    void createPipelineJob_Success() {
        ArgumentCaptor<String> xmlCaptor = ArgumentCaptor.forClass(String.class);

        String jobName = jenkinsService.createPipelineJob(10L, 25L, "https://github.com/my-org/my-repo.git", "main", "pipeline");
        assertEquals("cicd_u10_r25_pipeline", jobName);

        verify(jenkinsApiClient).createJob(eq("cicd_u10_r25_pipeline"), xmlCaptor.capture());
        String generatedXml = xmlCaptor.getValue();
        assertTrue(generatedXml.contains("<url>https://github.com/my-org/my-repo.git</url>"));
        assertTrue(generatedXml.contains("<name>*/main</name>"));
        assertTrue(generatedXml.contains("<scriptPath>Jenkinsfile</scriptPath>"));
    }

    @Test
    @DisplayName("Should create generic job with valid name and xml")
    void createJob_Success() {
        jenkinsService.createJob("cicd_u1_r1_pipeline", "<flow-definition/>");
        verify(jenkinsApiClient).createJob("cicd_u1_r1_pipeline", "<flow-definition/>");
    }

    @Test
    @DisplayName("Should reject createJob with invalid name or empty XML")
    void createJob_ValidationFailure() {
        assertThrows(IllegalArgumentException.class, () -> jenkinsService.createJob("invalid/name", "<flow/>"));
        assertThrows(IllegalArgumentException.class, () -> jenkinsService.createJob("valid_name", ""));
        assertThrows(IllegalArgumentException.class, () -> jenkinsService.createJob("valid_name", null));
    }

    @Test
    @DisplayName("Should retrieve job configuration XML")
    void getJobConfigXml_Success() {
        when(jenkinsApiClient.getJobConfigXml("cicd_u1_r1_pipeline")).thenReturn("<flow-definition/>");

        String xml = jenkinsService.getJobConfigXml("cicd_u1_r1_pipeline");
        assertEquals("<flow-definition/>", xml);
        verify(jenkinsApiClient).getJobConfigXml("cicd_u1_r1_pipeline");
    }

    @Test
    @DisplayName("Should update job configuration XML")
    void updateJobConfigXml_Success() {
        jenkinsService.updateJobConfigXml("cicd_u1_r1_pipeline", "<new-flow/>");
        verify(jenkinsApiClient).updateJob("cicd_u1_r1_pipeline", "<new-flow/>");
    }

    @Test
    @DisplayName("Should update pipeline job with new repository and branch")
    void updatePipelineJob_Success() {
        ArgumentCaptor<String> xmlCaptor = ArgumentCaptor.forClass(String.class);

        jenkinsService.updatePipelineJob("cicd_u1_r1_pipeline", "https://github.com/my-org/new-repo.git", "develop");
        verify(jenkinsApiClient).updateJob(eq("cicd_u1_r1_pipeline"), xmlCaptor.capture());

        String updatedXml = xmlCaptor.getValue();
        assertTrue(updatedXml.contains("<url>https://github.com/my-org/new-repo.git</url>"));
        assertTrue(updatedXml.contains("<name>*/develop</name>"));
    }

    @Test
    @DisplayName("Should delete job with validated name")
    void deleteJob_Success() {
        jenkinsService.deleteJob("cicd_u1_r1_pipeline");
        verify(jenkinsApiClient).deleteJob("cicd_u1_r1_pipeline");
    }

    @Test
    @DisplayName("Should reject job name validation for unsafe characters")
    void validateJobName_RejectsUnsafe() {
        assertThrows(IllegalArgumentException.class, () -> jenkinsService.validateJobName(null));
        assertThrows(IllegalArgumentException.class, () -> jenkinsService.validateJobName(""));
        assertThrows(IllegalArgumentException.class, () -> jenkinsService.validateJobName("job with spaces"));
        assertThrows(IllegalArgumentException.class, () -> jenkinsService.validateJobName("job/with/slashes"));
        assertThrows(IllegalArgumentException.class, () -> jenkinsService.validateJobName("../job"));
        assertThrows(IllegalArgumentException.class, () -> jenkinsService.validateJobName("job$special*chars"));
    }

    @Test
    @DisplayName("Should trigger Jenkins job directly and return queue URL")
    void triggerJob_Success() {
        when(jenkinsApiClient.triggerBuild("cicd_u1_r1_pipeline")).thenReturn("http://localhost:8081/queue/item/10/");

        String queueUrl = jenkinsService.triggerJob("cicd_u1_r1_pipeline");
        assertEquals("http://localhost:8081/queue/item/10/", queueUrl);
        verify(jenkinsApiClient).triggerBuild("cicd_u1_r1_pipeline");
    }

    @Test
    @DisplayName("Should trigger Jenkins job with parameters")
    void triggerJobWithParameters_Success() {
        Map<String, String> params = Map.of("BRANCH", "main");
        when(jenkinsApiClient.triggerBuildWithParameters("cicd_u1_r1_pipeline", params))
                .thenReturn("http://localhost:8081/queue/item/20/");

        String queueUrl = jenkinsService.triggerJobWithParameters("cicd_u1_r1_pipeline", params);
        assertEquals("http://localhost:8081/queue/item/20/", queueUrl);
        verify(jenkinsApiClient).triggerBuildWithParameters("cicd_u1_r1_pipeline", params);
    }

    @Test
    @DisplayName("Should claim build atomically, persist queue URL and queue ID in dedicated fields, and leave logStorageUri untouched")
    void triggerPlatformBuild_Success_DedicatedFieldsAndUntouchedLogStorage() {
        User user = User.builder().id(5L).username("testuser").build();
        Repository repository = Repository.builder().id(12L).user(user).fullName("org/repo").build();
        Pipeline pipeline = Pipeline.builder().id(88L).user(user).repository(repository).build();
        Build build = Build.builder()
                .id(100L)
                .buildNumber(3)
                .user(user)
                .repository(repository)
                .pipeline(pipeline)
                .status(BuildStatus.TRIGGERING)
                .logStorageUri("s3://original-logs/build-100.log")
                .commitHash("abc1234567890")
                .branch("main")
                .build();

        when(jenkinsBuildStateManager.claimBuildForTrigger(5L, 100L)).thenReturn(build);
        when(jenkinsJobRepository.findByRepositoryIdAndRepositoryUserIdAndJobType(12L, 5L, "DEFAULT"))
                .thenReturn(Optional.empty());
        when(jenkinsJobRepository.findByRepositoryIdAndRepositoryUserIdAndJobType(12L, 5L, "PIPELINE"))
                .thenReturn(Optional.empty());
        when(jenkinsApiClient.jobExists("cicd_u5_r12_pipeline")).thenReturn(true);
        when(jenkinsApiClient.triggerBuildWithParameters(eq("cicd_u5_r12_pipeline"), anyMap())).thenReturn("http://localhost:8081/queue/item/33/");
        when(jenkinsApiClient.extractQueueId("http://localhost:8081/queue/item/33/")).thenReturn(33L);

        Build queuedBuild = Build.builder()
                .id(100L)
                .buildNumber(3)
                .user(user)
                .repository(repository)
                .pipeline(pipeline)
                .status(BuildStatus.QUEUED)
                .jenkinsQueueUrl("http://localhost:8081/queue/item/33/")
                .jenkinsQueueId(33L)
                .logStorageUri("s3://original-logs/build-100.log")
                .commitHash("abc1234567890")
                .branch("main")
                .build();
        when(jenkinsBuildStateManager.recordTriggerSuccess(100L, "http://localhost:8081/queue/item/33/", 33L)).thenReturn(queuedBuild);

        Build result = jenkinsService.triggerPlatformBuild(5L, 100L);

        assertNotNull(result);
        assertEquals(BuildStatus.QUEUED, result.getStatus());
        assertEquals("http://localhost:8081/queue/item/33/", result.getJenkinsQueueUrl());
        assertEquals(33L, result.getJenkinsQueueId());
        // Verify logStorageUri is completely untouched
        assertEquals("s3://original-logs/build-100.log", result.getLogStorageUri());

        verify(jenkinsBuildStateManager).claimBuildForTrigger(5L, 100L);
        verify(jenkinsApiClient).triggerBuildWithParameters(eq("cicd_u5_r12_pipeline"), anyMap());
        verify(jenkinsBuildStateManager).recordTriggerSuccess(100L, "http://localhost:8081/queue/item/33/", 33L);
    }

    @Test
    @DisplayName("Should prevent tampering and enforce platform-controlled PLATFORM_BUILD_ID parameter")
    void triggerPlatformBuild_PreventsCorrelationTampering() {
        User user = User.builder().id(5L).username("testuser").build();
        Repository repository = Repository.builder().id(12L).user(user).fullName("org/repo").build();
        Pipeline pipeline = Pipeline.builder().id(88L).user(user).repository(repository).build();
        Build build = Build.builder()
                .id(100L)
                .buildNumber(3)
                .user(user)
                .repository(repository)
                .pipeline(pipeline)
                .status(BuildStatus.TRIGGERING)
                .commitHash("abc1234567890")
                .branch("main")
                .build();

        when(jenkinsBuildStateManager.claimBuildForTrigger(5L, 100L)).thenReturn(build);
        when(jenkinsJobRepository.findByRepositoryIdAndRepositoryUserIdAndJobType(any(), any(), any())).thenReturn(Optional.empty());
        when(jenkinsApiClient.jobExists("cicd_u5_r12_pipeline")).thenReturn(true);
        when(jenkinsApiClient.triggerBuildWithParameters(eq("cicd_u5_r12_pipeline"), anyMap())).thenReturn("http://localhost:8081/queue/item/33/");
        when(jenkinsApiClient.extractQueueId(anyString())).thenReturn(33L);
        when(jenkinsBuildStateManager.recordTriggerSuccess(eq(100L), anyString(), anyLong())).thenReturn(build);

        // Attacker attempts to override PLATFORM_BUILD_ID with a fake value
        Map<String, String> userParams = new java.util.HashMap<>();
        userParams.put("PLATFORM_BUILD_ID", "tampered-fake-id-9999");
        userParams.put("CUSTOM_PARAM", "custom_val");

        jenkinsService.triggerPlatformBuild(5L, 100L, userParams);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> paramsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(jenkinsApiClient).triggerBuildWithParameters(eq("cicd_u5_r12_pipeline"), paramsCaptor.capture());

        Map<String, String> sentParams = paramsCaptor.getValue();
        // PLATFORM_BUILD_ID must be overridden with the authentic platform build ID "100"
        assertEquals("100", sentParams.get("PLATFORM_BUILD_ID"));
        assertEquals("custom_val", sentParams.get("CUSTOM_PARAM"));
    }

    @Test
    @DisplayName("Should prevent concurrent trigger attempts so that only one claim succeeds")
    void triggerPlatformBuild_ConcurrentClaim_OnlyOneSucceeds() {
        User user = User.builder().id(5L).build();
        Repository repository = Repository.builder().id(12L).user(user).build();
        Pipeline pipeline = Pipeline.builder().id(88L).user(user).repository(repository).build();
        Build build = Build.builder()
                .id(100L)
                .buildNumber(3)
                .user(user)
                .repository(repository)
                .pipeline(pipeline)
                .status(BuildStatus.TRIGGERING)
                .build();

        // First attempt succeeds in atomic claim
        when(jenkinsBuildStateManager.claimBuildForTrigger(5L, 100L)).thenReturn(build);
        when(jenkinsJobRepository.findByRepositoryIdAndRepositoryUserIdAndJobType(any(), any(), any())).thenReturn(Optional.empty());
        when(jenkinsApiClient.jobExists("cicd_u5_r12_pipeline")).thenReturn(true);
        when(jenkinsApiClient.triggerBuildWithParameters(eq("cicd_u5_r12_pipeline"), anyMap())).thenReturn("http://localhost:8081/queue/item/33/");
        when(jenkinsApiClient.extractQueueId(any())).thenReturn(33L);

        Build queuedBuild = Build.builder().id(100L).user(user).status(BuildStatus.QUEUED).build();
        when(jenkinsBuildStateManager.recordTriggerSuccess(100L, "http://localhost:8081/queue/item/33/", 33L)).thenReturn(queuedBuild);

        Build first = jenkinsService.triggerPlatformBuild(5L, 100L);
        assertEquals(BuildStatus.QUEUED, first.getStatus());

        // Concurrent second attempt fails because claim throws ResourceConflictException
        when(jenkinsBuildStateManager.claimBuildForTrigger(5L, 100L))
                .thenThrow(new ResourceConflictException("Cannot trigger build #3 with status TRIGGERING. Only PENDING builds can be claimed and triggered."));

        assertThrows(ResourceConflictException.class, () -> jenkinsService.triggerPlatformBuild(5L, 100L));

        // Verify Jenkins trigger was invoked exactly once across both attempts
        verify(jenkinsApiClient, times(1)).triggerBuildWithParameters(eq("cicd_u5_r12_pipeline"), anyMap());
    }

    @Test
    @DisplayName("Should persist UNCERTAIN status on read timeout and reject subsequent trigger attempts")
    void triggerPlatformBuild_TimeoutFollowedByAnotherTriggerAttempt() {
        User user = User.builder().id(5L).build();
        Repository repository = Repository.builder().id(12L).user(user).build();
        Pipeline pipeline = Pipeline.builder().id(88L).user(user).repository(repository).build();
        Build build = Build.builder()
                .id(100L)
                .buildNumber(1)
                .user(user)
                .repository(repository)
                .pipeline(pipeline)
                .status(BuildStatus.TRIGGERING)
                .build();

        when(jenkinsBuildStateManager.claimBuildForTrigger(5L, 100L)).thenReturn(build);
        when(jenkinsJobRepository.findByRepositoryIdAndRepositoryUserIdAndJobType(any(), any(), any())).thenReturn(Optional.empty());
        when(jenkinsApiClient.jobExists("cicd_u5_r12_pipeline")).thenReturn(true);
        when(jenkinsApiClient.triggerBuildWithParameters(eq("cicd_u5_r12_pipeline"), anyMap()))
                .thenThrow(new JenkinsTimeoutException("Read timed out", "cicd_u5_r12_pipeline", null));

        // Attempt 1: Times out, updates state to UNCERTAIN, throws exception
        JenkinsTimeoutException ex = assertThrows(JenkinsTimeoutException.class, () -> jenkinsService.triggerPlatformBuild(5L, 100L));
        assertTrue(ex.isOutcomeUncertain());

        verify(jenkinsBuildStateManager).recordTriggerUncertain(eq(100L), contains("Read timed out"));

        // Attempt 2: Another attempt to trigger the uncertain build must be rejected by claim
        when(jenkinsBuildStateManager.claimBuildForTrigger(5L, 100L))
                .thenThrow(new ResourceConflictException("Cannot trigger build #1 with status UNCERTAIN. Only PENDING builds can be claimed and triggered."));

        assertThrows(ResourceConflictException.class, () -> jenkinsService.triggerPlatformBuild(5L, 100L));

        // Verify trigger was not retried blindly
        verify(jenkinsApiClient, times(1)).triggerBuildWithParameters(eq("cicd_u5_r12_pipeline"), anyMap());
    }

    @Test
    @DisplayName("Should persist FAILED status when Jenkins definitively rejects trigger request")
    void triggerPlatformBuild_DefinitiveRejection_PersistsFailed() {
        User user = User.builder().id(5L).build();
        Repository repository = Repository.builder().id(12L).user(user).build();
        Pipeline pipeline = Pipeline.builder().id(88L).user(user).repository(repository).build();

        Build rejectedBuild = Build.builder().id(102L).user(user).repository(repository).pipeline(pipeline).status(BuildStatus.TRIGGERING).build();
        when(jenkinsBuildStateManager.claimBuildForTrigger(5L, 102L)).thenReturn(rejectedBuild);
        when(jenkinsJobRepository.findByRepositoryIdAndRepositoryUserIdAndJobType(any(), any(), any())).thenReturn(Optional.empty());
        when(jenkinsApiClient.jobExists("cicd_u5_r12_pipeline")).thenReturn(true);
        when(jenkinsApiClient.triggerBuildWithParameters(eq("cicd_u5_r12_pipeline"), anyMap()))
                .thenThrow(new JenkinsServerException("400 Bad Request from Jenkins"));

        assertThrows(JenkinsServerException.class, () -> jenkinsService.triggerPlatformBuild(5L, 102L));
        verify(jenkinsBuildStateManager).recordTriggerFailure(eq(102L), contains("400 Bad Request"));
    }

    @Test
    @DisplayName("Should persist UNCERTAIN status when Jenkins trigger outcome is unknown due to timeout")
    void triggerPlatformBuild_UncertainTimeout_PersistsUncertain() {
        User user = User.builder().id(5L).build();
        Repository repository = Repository.builder().id(12L).user(user).build();
        Pipeline pipeline = Pipeline.builder().id(88L).user(user).repository(repository).build();

        Build uncertainBuild = Build.builder().id(103L).user(user).repository(repository).pipeline(pipeline).status(BuildStatus.TRIGGERING).build();
        when(jenkinsBuildStateManager.claimBuildForTrigger(5L, 103L)).thenReturn(uncertainBuild);
        when(jenkinsJobRepository.findByRepositoryIdAndRepositoryUserIdAndJobType(any(), any(), any())).thenReturn(Optional.empty());
        when(jenkinsApiClient.jobExists("cicd_u5_r12_pipeline")).thenReturn(true);
        when(jenkinsApiClient.triggerBuildWithParameters(eq("cicd_u5_r12_pipeline"), anyMap()))
                .thenThrow(new JenkinsTimeoutException("Read timed out", "cicd_u5_r12_pipeline", null));

        assertThrows(JenkinsTimeoutException.class, () -> jenkinsService.triggerPlatformBuild(5L, 103L));
        verify(jenkinsBuildStateManager).recordTriggerUncertain(eq(103L), contains("Read timed out"));
    }

    @Test
    @DisplayName("Should poll queue using dedicated jenkinsQueueUrl and transition build to BUILDING when executable")
    void updateBuildFromQueue_WhenExecutable() {
        User user = User.builder().id(2L).build();
        Build build = Build.builder()
                .id(200L)
                .user(user)
                .status(BuildStatus.QUEUED)
                .jenkinsQueueUrl("http://localhost:8081/queue/item/55/")
                .jenkinsQueueId(55L)
                .logStorageUri(null)
                .build();

        JenkinsExecutable executable = JenkinsExecutable.builder().number(14).url("http://localhost:8081/job/j/14/").build();
        JenkinsQueueItem queueItem = JenkinsQueueItem.builder().id(55L).executable(executable).build();

        when(buildRepository.findByIdAndUserId(200L, 2L)).thenReturn(Optional.of(build));
        when(jenkinsApiClient.getQueueItemByUrl("http://localhost:8081/queue/item/55/")).thenReturn(queueItem);

        Build buildingBuild = Build.builder()
                .id(200L)
                .user(user)
                .status(BuildStatus.BUILDING)
                .jenkinsBuildNumber(14)
                .startedAt(java.time.Instant.now())
                .build();
        when(jenkinsBuildStateManager.recordQueueExecutable(200L, 14)).thenReturn(buildingBuild);

        Build updated = jenkinsService.updateBuildFromQueue(2L, 200L);

        assertEquals(BuildStatus.BUILDING, updated.getStatus());
        assertEquals(14, updated.getJenkinsBuildNumber());
        assertNotNull(updated.getStartedAt());
        assertNull(updated.getLogStorageUri()); // logStorageUri remains unchanged
        verify(jenkinsBuildStateManager).recordQueueExecutable(200L, 14);
    }

    @Test
    @DisplayName("Should poll queue using dedicated jenkinsQueueUrl and transition build to ABORTED when cancelled")
    void updateBuildFromQueue_WhenCancelled() {
        User user = User.builder().id(2L).build();
        Build build = Build.builder()
                .id(201L)
                .user(user)
                .status(BuildStatus.QUEUED)
                .jenkinsQueueUrl("http://localhost:8081/queue/item/56/")
                .jenkinsQueueId(56L)
                .build();

        JenkinsQueueItem queueItem = JenkinsQueueItem.builder().id(56L).cancelled(true).build();

        when(buildRepository.findByIdAndUserId(201L, 2L)).thenReturn(Optional.of(build));
        when(jenkinsApiClient.getQueueItemByUrl("http://localhost:8081/queue/item/56/")).thenReturn(queueItem);

        Build abortedBuild = Build.builder()
                .id(201L)
                .user(user)
                .status(BuildStatus.ABORTED)
                .completedAt(java.time.Instant.now())
                .build();
        when(jenkinsBuildStateManager.recordQueueCancelled(201L)).thenReturn(abortedBuild);

        Build updated = jenkinsService.updateBuildFromQueue(2L, 201L);

        assertEquals(BuildStatus.ABORTED, updated.getStatus());
        assertNotNull(updated.getCompletedAt());
        verify(jenkinsBuildStateManager).recordQueueCancelled(201L);
    }

    @Test
    @DisplayName("Should skip queue polling when build is not in QUEUED status")
    void updateBuildFromQueue_NotQueued_Skips() {
        User user = User.builder().id(2L).build();
        Build build = Build.builder().id(202L).user(user).status(BuildStatus.BUILDING).build();
        when(buildRepository.findByIdAndUserId(202L, 2L)).thenReturn(Optional.of(build));

        Build result = jenkinsService.updateBuildFromQueue(2L, 202L);

        assertEquals(BuildStatus.BUILDING, result.getStatus());
        verify(jenkinsApiClient, never()).getQueueItemByUrl(any());
    }

    @Test
    @DisplayName("Should throw ResourceNotFoundException when build does not belong to trusted user")
    void triggerPlatformBuild_OwnershipMismatch() {
        when(jenkinsBuildStateManager.claimBuildForTrigger(1L, 999L))
                .thenThrow(new ResourceNotFoundException("Build not found with id: 999"));

        assertThrows(ResourceNotFoundException.class, () -> jenkinsService.triggerPlatformBuild(1L, 999L));
    }
}
