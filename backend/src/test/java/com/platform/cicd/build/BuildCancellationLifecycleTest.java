package com.platform.cicd.build;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.cicd.build.event.BuildEventStreamService;
import com.platform.cicd.build.log.BuildLogCollector;
import com.platform.cicd.build.log.BuildLogStreamType;
import com.platform.cicd.build.orchestration.BuildEngineType;
import com.platform.cicd.build.orchestration.BuildExecutionAdapterRegistry;
import com.platform.cicd.build.orchestration.BuildExecutionResult;
import com.platform.cicd.build.orchestration.BuildOrchestrationEngine;
import com.platform.cicd.build.orchestration.BuildStageExecutionCoordinator;
import com.platform.cicd.build.orchestration.DefaultBuildOrchestrationEngine;
import com.platform.cicd.common.GlobalExceptionHandler;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.docker.resource.BuildAdmissionGate;
import com.platform.cicd.docker.resource.BuildConcurrencyLimiter;
import com.platform.cicd.jenkins.JenkinsBuildStateManager;
import com.platform.cicd.jenkins.JenkinsLogIngestionService;
import com.platform.cicd.jenkins.JenkinsService;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.pipeline.PipelineRepository;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.repository.RepositoryRepository;
import com.platform.cicd.security.CustomUserDetails;
import com.platform.cicd.user.User;
import com.platform.cicd.user.UserRole;
import com.platform.cicd.user.UserStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class BuildCancellationLifecycleTest {

    private MockMvc mockMvc;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Mock
    private BuildRepository buildRepository;

    @Mock
    private BuildService buildService;

    @Mock
    private PipelineRepository pipelineRepository;

    @Mock
    private RepositoryRepository repositoryRepository;

    @Mock
    private BuildStageExecutionCoordinator stageCoordinator;

    @Mock
    private BuildLogCollector logCollector;

    @Mock
    private BuildEventStreamService eventStreamService;

    @Mock
    private JenkinsService jenkinsService;

    @Mock
    private BuildOrchestrationEngine mockOrchestrationEngine;

    @Mock
    private BuildExecutionAdapterRegistry adapterRegistry;

    @Mock
    private JenkinsLogIngestionService logIngestionService;

    private BuildController buildController;
    private DefaultBuildOrchestrationEngine orchestrationEngine;
    private BuildConcurrencyLimiter concurrencyLimiter;

    private CustomUserDetails mockPrincipal;
    private User testUser;
    private Repository testRepo;
    private Pipeline testPipeline;
    private Build testBuild;

    @BeforeEach
    void setUp() {
        testUser = User.builder()
                .id(1L)
                .username("testuser")
                .email("test@example.com")
                .role(UserRole.ROLE_USER)
                .status(UserStatus.ACTIVE)
                .build();
        mockPrincipal = new CustomUserDetails(testUser);

        testRepo = Repository.builder()
                .id(100L)
                .user(testUser)
                .ownerName("testuser")
                .repoName("demo-repo")
                .fullName("testuser/demo-repo")
                .cloneUrl("https://github.com/testuser/demo-repo.git")
                .defaultBranch("main")
                .build();

        testPipeline = Pipeline.builder()
                .id(200L)
                .user(testUser)
                .repository(testRepo)
                .name("demo-pipe")
                .build();

        testBuild = Build.builder()
                .id(300L)
                .user(testUser)
                .repository(testRepo)
                .pipeline(testPipeline)
                .buildNumber(1)
                .commitHash("0123456789abcdef0123456789abcdef01234567")
                .branch("main")
                .status(BuildStatus.QUEUED)
                .jenkinsQueueId(888L)
                .jenkinsQueueUrl("http://localhost:8080/queue/item/888/")
                .createdAt(Instant.now())
                .startedAt(Instant.now().minusSeconds(30))
                .build();

        concurrencyLimiter = new BuildConcurrencyLimiter(2);

        orchestrationEngine = new DefaultBuildOrchestrationEngine(
                buildRepository,
                buildService,
                null,
                concurrencyLimiter,
                adapterRegistry,
                stageCoordinator,
                logCollector,
                "JENKINS"
        );
        orchestrationEngine.setLogIngestionService(logIngestionService);

        buildController = new BuildController(
                buildRepository,
                buildService,
                pipelineRepository,
                repositoryRepository,
                stageCoordinator,
                logCollector,
                eventStreamService,
                jenkinsService,
                mockOrchestrationEngine
        );

        HandlerMethodArgumentResolver principalResolver = new HandlerMethodArgumentResolver() {
            @Override
            public boolean supportsParameter(MethodParameter parameter) {
                return parameter.hasParameterAnnotation(AuthenticationPrincipal.class);
            }

            @Override
            public Object resolveArgument(MethodParameter parameter,
                                          ModelAndViewContainer mavContainer,
                                          NativeWebRequest webRequest,
                                          WebDataBinderFactory binderFactory) {
                return mockPrincipal;
            }
        };

        mockMvc = MockMvcBuilders.standaloneSetup(buildController)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(principalResolver)
                .build();
    }

    @Nested
    @DisplayName("1. REST Cancellation Controller Orchestration Coordination")
    class ControllerCancellationTests {

        @Test
        @DisplayName("Should coordinate confirmed queue cancellation through orchestration engine as ABORTED")
        void testCancelQueuedBuild_coordinatesWithOrchestration() throws Exception {
            Build abortedBuild = Build.builder()
                    .id(300L)
                    .user(testUser)
                    .repository(testRepo)
                    .pipeline(testPipeline)
                    .buildNumber(1)
                    .status(BuildStatus.ABORTED)
                    .startedAt(Instant.now().minusSeconds(10))
                    .completedAt(Instant.now())
                    .errorMessage("Queue item cancelled")
                    .build();

            when(jenkinsService.cancelBuild(1L, 300L)).thenReturn(abortedBuild);
            when(buildRepository.findByIdAndUserId(300L, 1L)).thenReturn(Optional.of(abortedBuild));
            when(logCollector.hasLog(1L, 300L)).thenReturn(true);

            mockMvc.perform(post("/api/builds/300/cancel")
                            .contentType(MediaType.APPLICATION_JSON))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.id").value(300))
                    .andExpect(jsonPath("$.status").value("ABORTED"))
                    .andExpect(jsonPath("$.errorMessage").value("Queue item cancelled"))
                    .andExpect(jsonPath("$.hasLogs").value(true));

            verify(mockOrchestrationEngine).completeBuildExecution(
                    eq(1L),
                    eq(300L),
                    argThat(result -> result.getFinalStatus() == BuildStatus.ABORTED
                            && result.getEngineType() == BuildEngineType.JENKINS
                            && "Queue item cancelled".equals(result.getErrorMessage()))
            );
        }

        @Test
        @DisplayName("Should coordinate uncertain cancellation through orchestration engine as UNCERTAIN")
        void testCancelBuild_uncertain_coordinatesWithOrchestration() throws Exception {
            Build uncertainBuild = Build.builder()
                    .id(300L)
                    .user(testUser)
                    .repository(testRepo)
                    .pipeline(testPipeline)
                    .buildNumber(1)
                    .status(BuildStatus.UNCERTAIN)
                    .startedAt(Instant.now().minusSeconds(15))
                    .completedAt(Instant.now())
                    .errorMessage("Remote build stop timed out")
                    .build();

            when(jenkinsService.cancelBuild(1L, 300L)).thenReturn(uncertainBuild);
            when(buildRepository.findByIdAndUserId(300L, 1L)).thenReturn(Optional.of(uncertainBuild));

            mockMvc.perform(post("/api/builds/300/cancel")
                            .contentType(MediaType.APPLICATION_JSON))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("UNCERTAIN"))
                    .andExpect(jsonPath("$.errorMessage").value("Remote build stop timed out"));

            verify(mockOrchestrationEngine).completeBuildExecution(
                    eq(1L),
                    eq(300L),
                    argThat(result -> result.getFinalStatus() == BuildStatus.UNCERTAIN
                            && result.getEngineType() == BuildEngineType.JENKINS)
            );
        }

        @Test
        @DisplayName("Should finalize already finished build as SUCCESS when ResourceConflictException is thrown")
        void testCancelBuild_finishedOnJenkins_finalizesAndReturns409() throws Exception {
            Build successBuild = Build.builder()
                    .id(300L)
                    .user(testUser)
                    .repository(testRepo)
                    .pipeline(testPipeline)
                    .buildNumber(1)
                    .status(BuildStatus.SUCCESS)
                    .imageTag("demo-repo:latest")
                    .build();

            when(jenkinsService.cancelBuild(1L, 300L))
                    .thenThrow(new ResourceConflictException("Cannot cancel build #1: build already completed on Jenkins with result SUCCESS"));
            when(buildRepository.findByIdAndUserId(300L, 1L)).thenReturn(Optional.of(successBuild));

            mockMvc.perform(post("/api/builds/300/cancel")
                            .contentType(MediaType.APPLICATION_JSON))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error").value("Conflict"))
                    .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("build already completed on Jenkins with result SUCCESS")));

            verify(mockOrchestrationEngine).completeBuildExecution(
                    eq(1L),
                    eq(300L),
                    argThat(result -> result.getFinalStatus() == BuildStatus.SUCCESS
                            && "demo-repo:latest".equals(result.getImageTag()))
            );
        }

        @Test
        @DisplayName("Cross-tenant cancellation is rejected with 404 and does not trigger orchestration")
        void testCancelBuild_crossTenant_returns404() throws Exception {
            when(jenkinsService.cancelBuild(1L, 999L))
                    .thenThrow(new ResourceNotFoundException("Build not found with id: 999"));

            mockMvc.perform(post("/api/builds/999/cancel")
                            .contentType(MediaType.APPLICATION_JSON))
                    .andExpect(status().isNotFound());

            verify(mockOrchestrationEngine, never()).completeBuildExecution(anyLong(), anyLong(), any());
        }
    }

    @Nested
    @DisplayName("2. DefaultBuildOrchestrationEngine Cancellation & Finalization Lifecycle")
    class EngineLifecycleTests {

        @Test
        @DisplayName("Confirmed queue cancellation completes Stage 3, Stage 4, releases permit, and finalizes log")
        void testCompleteBuildExecution_confirmedAborted_completesStagesAndReleasesPermit() throws Exception {
            // Hold concurrency permit for build 300
            concurrencyLimiter.acquireSlot(300L, Duration.ofSeconds(1));
            assertThat(concurrencyLimiter.isBuildActive(300L)).isTrue();
            assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(1);

            testBuild.setStatus(BuildStatus.ABORTED);
            testBuild.setErrorMessage("Queue item cancelled");
            when(buildRepository.findByIdAndUserId(300L, 1L)).thenReturn(Optional.of(testBuild));
            when(stageCoordinator.isStageCompleted(1L, 300L, 4)).thenReturn(false);
            when(stageCoordinator.getStagesForBuild(1L, 300L)).thenReturn(List.of(
                    BuildStage.builder().stageOrder(1).build(),
                    BuildStage.builder().stageOrder(2).build(),
                    BuildStage.builder().stageOrder(3).build(),
                    BuildStage.builder().stageOrder(4).build()
            ));
            when(logCollector.finalizeLog(1L, 300L)).thenReturn("file:///data/logs/300.log");

            BuildExecutionResult abortResult = BuildExecutionResult.aborted(
                    300L,
                    BuildEngineType.JENKINS,
                    testBuild.getStartedAt(),
                    "Queue item cancelled"
            );

            BuildExecutionResult result = orchestrationEngine.completeBuildExecution(1L, 300L, abortResult);

            assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.ABORTED);
            assertThat(result.getLogStorageUri()).isEqualTo("file:///data/logs/300.log");

            // Stage 3 completed failure/aborted
            verify(stageCoordinator).completeStageFailure(1L, 300L, 3, "Queue item cancelled");

            // Stage 4 executed
            verify(stageCoordinator).startStage(1L, 300L, 4);
            verify(stageCoordinator).completeStageSuccess(1L, 300L, 4);

            // Log finalized and persisted
            verify(logCollector).finalizeLog(1L, 300L);
            verify(buildService).updateLogStorageUri(1L, 300L, "file:///data/logs/300.log");

            // Concurrency permit must be released
            assertThat(concurrencyLimiter.isBuildActive(300L)).isFalse();
            assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(2);
        }

        @Test
        @DisplayName("Confirmed running-build stop drains progressive logs and completes execution")
        void testCompleteBuildExecution_runningBuildStopped_drainsLogAndReleasesPermit() throws Exception {
            testBuild.setStatus(BuildStatus.BUILDING);
            testBuild.setJenkinsBuildNumber(42);
            concurrencyLimiter.acquireSlot(300L, Duration.ofSeconds(1));

            when(buildRepository.findByIdAndUserId(300L, 1L)).thenReturn(Optional.of(testBuild));
            when(stageCoordinator.isStageCompleted(1L, 300L, 4)).thenReturn(false);
            when(stageCoordinator.getStagesForBuild(1L, 300L)).thenReturn(List.of(
                    BuildStage.builder().stageOrder(1).build(),
                    BuildStage.builder().stageOrder(2).build(),
                    BuildStage.builder().stageOrder(3).build(),
                    BuildStage.builder().stageOrder(4).build()
            ));

            BuildExecutionResult abortResult = BuildExecutionResult.aborted(
                    300L,
                    BuildEngineType.JENKINS,
                    testBuild.getStartedAt(),
                    "Build stopped by user"
            );

            BuildExecutionResult result = orchestrationEngine.completeBuildExecution(1L, 300L, abortResult);

            assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.ABORTED);

            // Progressive final log poll executed for job and build number
            verify(logIngestionService).pollFinalProgressiveLog(eq(1L), eq(300L), anyString(), eq(42));
            verify(logIngestionService).clearBuildTracking(300L);

            // Stage 3 failed, Stage 4 completed
            verify(stageCoordinator).completeStageFailure(1L, 300L, 3, "Build stopped by user");
            verify(stageCoordinator).completeStageSuccess(1L, 300L, 4);

            // Permit released
            assertThat(concurrencyLimiter.isBuildActive(300L)).isFalse();
            assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(2);
        }

        @Test
        @DisplayName("UNCERTAIN cancellation outcome retains concurrency permit unconfirmed")
        void testCompleteBuildExecution_uncertainCancellation_retainsPermit() throws Exception {
            testBuild.setStatus(BuildStatus.UNCERTAIN);
            concurrencyLimiter.acquireSlot(300L, Duration.ofSeconds(1));
            assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(1);

            when(buildRepository.findByIdAndUserId(300L, 1L)).thenReturn(Optional.of(testBuild));
            when(stageCoordinator.isStageCompleted(1L, 300L, 4)).thenReturn(false);
            when(stageCoordinator.getStagesForBuild(1L, 300L)).thenReturn(List.of(
                    BuildStage.builder().stageOrder(1).build(),
                    BuildStage.builder().stageOrder(2).build(),
                    BuildStage.builder().stageOrder(3).build(),
                    BuildStage.builder().stageOrder(4).build()
            ));

            BuildExecutionResult uncertainResult = BuildExecutionResult.uncertain(
                    300L,
                    BuildEngineType.JENKINS,
                    testBuild.getStartedAt(),
                    "Remote queue cancellation timed out"
            );

            BuildExecutionResult result = orchestrationEngine.completeBuildExecution(1L, 300L, uncertainResult);

            assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.UNCERTAIN);

            // Stage 3 marked failure/uncertain and Stage 4 completed
            verify(stageCoordinator).completeStageFailure(1L, 300L, 3, "Remote queue cancellation timed out");
            verify(stageCoordinator).completeStageSuccess(1L, 300L, 4);

            // Slot MUST NOT be released to semaphore! Must be retained unconfirmed!
            assertThat(concurrencyLimiter.isBuildActive(300L)).isFalse();
            assertThat(concurrencyLimiter.isBuildTracked(300L)).isTrue();
            assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(1);
        }

        @Test
        @DisplayName("Repeated completion on already finalized build is idempotent and never re-runs Stage 4 or double-releases permit")
        void testCompleteBuildExecution_repeatedCalls_isIdempotent() throws Exception {
            testBuild.setStatus(BuildStatus.ABORTED);
            when(buildRepository.findByIdAndUserId(300L, 1L)).thenReturn(Optional.of(testBuild));
            when(stageCoordinator.isStageCompleted(1L, 300L, 4)).thenReturn(true);

            BuildExecutionResult abortResult = BuildExecutionResult.aborted(
                    300L,
                    BuildEngineType.JENKINS,
                    testBuild.getStartedAt(),
                    "Queue item cancelled"
            );

            BuildExecutionResult result = orchestrationEngine.completeBuildExecution(1L, 300L, abortResult);

            assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.ABORTED);

            // Stage 3 and Stage 4 are NOT invoked because Stage 4 is already completed
            verify(stageCoordinator, never()).completeStageFailure(anyLong(), anyLong(), anyInt(), anyString());
            verify(stageCoordinator, never()).startStage(anyLong(), anyLong(), anyInt());
            verify(stageCoordinator, never()).completeStageSuccess(anyLong(), anyLong(), anyInt());

            // Permits cannot exceed maximum (2)
            assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(2);
        }

        @Test
        @DisplayName("Concurrent completion race executes Stage 4 and releases permit exactly once")
        void testConcurrentCompletionRace_executesStage4AndReleasesPermitExactlyOnce() throws Exception {
            testBuild.setStatus(BuildStatus.QUEUED);
            concurrencyLimiter.acquireSlot(300L, Duration.ofSeconds(1));
            assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(1);

            when(buildRepository.findByIdAndUserId(300L, 1L)).thenReturn(Optional.of(testBuild));
            when(stageCoordinator.getStagesForBuild(1L, 300L)).thenReturn(List.of(
                    BuildStage.builder().stageOrder(1).build(),
                    BuildStage.builder().stageOrder(2).build(),
                    BuildStage.builder().stageOrder(3).build(),
                    BuildStage.builder().stageOrder(4).build()
            ));

            AtomicInteger stage4Executions = new AtomicInteger(0);
            doAnswer(invocation -> {
                stage4Executions.incrementAndGet();
                when(stageCoordinator.isStageCompleted(1L, 300L, 4)).thenReturn(true);
                return null;
            }).when(stageCoordinator).completeStageSuccess(1L, 300L, 4);

            doAnswer(invocation -> {
                testBuild.setStatus(invocation.getArgument(2));
                return testBuild;
            }).when(buildService).transitionStatus(eq(1L), eq(300L), any());

            int threadCount = 4;
            ExecutorService executor = Executors.newFixedThreadPool(threadCount);
            CountDownLatch startLatch = new CountDownLatch(1);
            CountDownLatch doneLatch = new CountDownLatch(threadCount);

            BuildExecutionResult abortResult = BuildExecutionResult.aborted(
                    300L,
                    BuildEngineType.JENKINS,
                    testBuild.getStartedAt(),
                    "Queue item cancelled"
            );

            for (int i = 0; i < threadCount; i++) {
                executor.submit(() -> {
                    try {
                        startLatch.await();
                        orchestrationEngine.completeBuildExecution(1L, 300L, abortResult);
                    } catch (Exception e) {
                        // ignore thread exceptions
                    } finally {
                        doneLatch.countDown();
                    }
                });
            }

            startLatch.countDown();
            boolean finished = doneLatch.await(5, TimeUnit.SECONDS);
            executor.shutdown();

            assertThat(finished).isTrue();
            // Stage 4 must execute exactly once across concurrent callers
            assertThat(stage4Executions.get()).isEqualTo(1);

            // Concurrency limiter must have released exactly once (available permits = 2, not inflated)
            assertThat(concurrencyLimiter.isBuildActive(300L)).isFalse();
            assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(2);
        }
    }
}
