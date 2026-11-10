package com.platform.cicd.build;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.cicd.build.dto.BuildLogResponse;
import com.platform.cicd.build.dto.BuildResponse;
import com.platform.cicd.build.dto.BuildStageResponse;
import com.platform.cicd.build.dto.BuildStatusResponse;
import com.platform.cicd.build.dto.PagedBuildResponse;
import com.platform.cicd.build.dto.TriggerBuildRequest;
import com.platform.cicd.build.log.BuildLogChunk;
import com.platform.cicd.build.log.BuildLogCollector;
import com.platform.cicd.build.orchestration.BuildStageExecutionCoordinator;
import com.platform.cicd.common.GlobalExceptionHandler;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.docker.resource.BuildAdmissionGate;
import com.platform.cicd.docker.resource.BuildAdmissionRejectedException;
import com.platform.cicd.docker.resource.BuildAdmissionState;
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
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.MethodParameter;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class BuildControllerTest {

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
    private com.platform.cicd.build.event.BuildEventStreamService eventStreamService;

    @Mock
    private com.platform.cicd.jenkins.JenkinsService jenkinsService;

    @Mock
    private com.platform.cicd.build.orchestration.BuildOrchestrationEngine orchestrationEngine;

    @InjectMocks
    private BuildController buildController;

    private CustomUserDetails mockPrincipal;
    private User testUser;
    private Repository testRepo;
    private Pipeline testPipeline;
    private Build testBuild;

    @BeforeEach
    void setUp() {
        testUser = User.builder()
                .id(1L)
                .publicId("pub-1")
                .username("testuser")
                .email("test@example.com")
                .role(UserRole.ROLE_USER)
                .status(UserStatus.ACTIVE)
                .build();

        mockPrincipal = new CustomUserDetails(testUser);

        testRepo = Repository.builder()
                .id(100L)
                .user(testUser)
                .githubRepoId(999999L)
                .ownerName("octocat")
                .repoName("hello-world")
                .fullName("octocat/hello-world")
                .cloneUrl("https://github.com/octocat/hello-world.git")
                .defaultBranch("main")
                .build();

        testPipeline = Pipeline.builder()
                .id(200L)
                .user(testUser)
                .repository(testRepo)
                .name("main-pipeline")
                .build();

        testBuild = Build.builder()
                .id(300L)
                .user(testUser)
                .repository(testRepo)
                .pipeline(testPipeline)
                .buildNumber(1)
                .commitHash("a1b2c3d4e5f6")
                .commitMessage("Test commit")
                .commitAuthor("testuser")
                .branch("main")
                .status(BuildStatus.PENDING)
                .jenkinsBuildNumber(42)
                .jenkinsQueueUrl("http://internal-jenkins/queue/123")
                .logStorageUri("file:///internal/data/builds/300/build.log")
                .errorMessage(null)
                .createdAt(Instant.now())
                .updatedAt(Instant.now())
                .build();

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
                .setCustomArgumentResolvers(principalResolver)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Nested
    @DisplayName("GET /api/builds - List builds with pagination and filtering")
    class ListBuildsTests {

        @Test
        @DisplayName("Should return paginated builds for authenticated user")
        void listBuilds_success() throws Exception {
            when(buildRepository.findUserBuildsWithFilters(eq(1L), eq(null), eq(null), eq(null), any(PageRequest.class)))
                    .thenReturn(new PageImpl<>(List.of(testBuild), PageRequest.of(0, 10), 1));

            mockMvc.perform(get("/api/builds")
                            .param("page", "0")
                            .param("size", "10")
                            .contentType(MediaType.APPLICATION_JSON))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.page").value(0))
                    .andExpect(jsonPath("$.size").value(10))
                    .andExpect(jsonPath("$.totalElements").value(1))
                    .andExpect(jsonPath("$.totalPages").value(1))
                    .andExpect(jsonPath("$.content[0].id").value(300))
                    .andExpect(jsonPath("$.content[0].repositoryId").value(100))
                    .andExpect(jsonPath("$.content[0].pipelineId").value(200))
                    .andExpect(jsonPath("$.content[0].commitHash").value("a1b2c3d4e5f6"))
                    .andExpect(jsonPath("$.content[0].branch").value("main"))
                    .andExpect(jsonPath("$.content[0].status").value("PENDING"))
                    // Verify internal/infrastructure fields are NOT exposed
                    .andExpect(jsonPath("$.content[0].jenkinsBuildNumber").doesNotExist())
                    .andExpect(jsonPath("$.content[0].jenkinsQueueUrl").doesNotExist())
                    .andExpect(jsonPath("$.content[0].logStorageUri").doesNotExist());
        }

        @Test
        @DisplayName("Should apply repository, pipeline and status filters")
        void listBuilds_withFilters() throws Exception {
            when(buildRepository.findUserBuildsWithFilters(eq(1L), eq(100L), eq(200L), eq(BuildStatus.SUCCESS), any(PageRequest.class)))
                    .thenReturn(new PageImpl<>(Collections.emptyList(), PageRequest.of(0, 20), 0));

            mockMvc.perform(get("/api/builds")
                            .param("page", "0")
                            .param("size", "20")
                            .param("repositoryId", "100")
                            .param("pipelineId", "200")
                            .param("status", "SUCCESS")
                            .contentType(MediaType.APPLICATION_JSON))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.totalElements").value(0))
                    .andExpect(jsonPath("$.content").isEmpty());
        }
    }

    @Nested
    @DisplayName("GET /api/builds/{buildId} - Get single build")
    class GetBuildTests {

        @Test
        @DisplayName("Should return build details when user owns the build")
        void getBuild_success() throws Exception {
            when(buildRepository.findByIdAndUserId(300L, 1L))
                    .thenReturn(Optional.of(testBuild));

            mockMvc.perform(get("/api/builds/300")
                            .contentType(MediaType.APPLICATION_JSON))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.id").value(300))
                    .andExpect(jsonPath("$.repositoryId").value(100))
                    .andExpect(jsonPath("$.pipelineId").value(200))
                    .andExpect(jsonPath("$.status").value("PENDING"))
                    // Sensitive infrastructure properties must never leak
                    .andExpect(jsonPath("$.jenkinsBuildNumber").doesNotExist())
                    .andExpect(jsonPath("$.jenkinsQueueUrl").doesNotExist())
                    .andExpect(jsonPath("$.logStorageUri").doesNotExist());
        }

        @Test
        @DisplayName("Should return 404 when build does not belong to user (IDOR prevention)")
        void getBuild_notFound_crossTenant() throws Exception {
            when(buildRepository.findByIdAndUserId(999L, 1L))
                    .thenReturn(Optional.empty());

            mockMvc.perform(get("/api/builds/999")
                            .contentType(MediaType.APPLICATION_JSON))
                    .andExpect(status().isNotFound());
        }
    }

    @Nested
    @DisplayName("GET /api/builds/{buildId}/status - Status polling")
    class GetBuildStatusTests {

        @Test
        @DisplayName("Should return lightweight status object")
        void getStatus_success() throws Exception {
            when(buildRepository.findByIdAndUserId(300L, 1L))
                    .thenReturn(Optional.of(testBuild));

            mockMvc.perform(get("/api/builds/300/status")
                            .contentType(MediaType.APPLICATION_JSON))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.buildId").value(300))
                    .andExpect(jsonPath("$.status").value("PENDING"))
                    .andExpect(jsonPath("$.durationSeconds").doesNotExist());
        }
    }

    @Nested
    @DisplayName("GET /api/builds/{buildId}/stages - Get stages")
    class GetBuildStagesTests {

        @Test
        @DisplayName("Should return ordered stages for owned build")
        void getStages_success() throws Exception {
            when(buildRepository.findByIdAndUserId(300L, 1L))
                    .thenReturn(Optional.of(testBuild));

            BuildStage stage1 = BuildStage.builder()
                    .id(1L)
                    .build(testBuild)
                    .stageName("CLONE")
                    .stageOrder(1)
                    .status(BuildStageStatus.SUCCESS)
                    .startedAt(Instant.now().minusSeconds(60))
                    .completedAt(Instant.now().minusSeconds(40))
                    .durationSeconds(20)
                    .build();

            BuildStage stage2 = BuildStage.builder()
                    .id(2L)
                    .build(testBuild)
                    .stageName("BUILD")
                    .stageOrder(2)
                    .status(BuildStageStatus.RUNNING)
                    .startedAt(Instant.now().minusSeconds(40))
                    .build();

            when(stageCoordinator.getStagesForBuild(1L, 300L))
                    .thenReturn(List.of(stage1, stage2));

            mockMvc.perform(get("/api/builds/300/stages")
                            .contentType(MediaType.APPLICATION_JSON))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].stageName").value("CLONE"))
                    .andExpect(jsonPath("$[0].stageOrder").value(1))
                    .andExpect(jsonPath("$[0].status").value("SUCCESS"))
                    .andExpect(jsonPath("$[0].durationSeconds").value(20))
                    .andExpect(jsonPath("$[1].stageName").value("BUILD"))
                    .andExpect(jsonPath("$[1].stageOrder").value(2))
                    .andExpect(jsonPath("$[1].status").value("RUNNING"));
        }
    }

    @Nested
    @DisplayName("GET /api/builds/{buildId}/logs - Read logs with pagination and byte offset")
    class GetBuildLogsTests {

        @Test
        @DisplayName("Should return logs with byte offset and line count")
        void getLogs_success() throws Exception {
            when(buildRepository.findByIdAndUserId(300L, 1L))
                    .thenReturn(Optional.of(testBuild));

            when(logCollector.hasLog(1L, 300L)).thenReturn(true);

            BuildLogChunk chunk = BuildLogChunk.builder()
                    .lines(List.of("Starting build...", "Stage CLONE complete."))
                    .nextByteOffset(50L)
                    .isEndOfLog(false)
                    .totalBytesRead(50L)
                    .build();

            when(logCollector.readLogs(eq(1L), eq(300L), eq(0L), anyInt()))
                    .thenReturn(chunk);

            mockMvc.perform(get("/api/builds/300/logs")
                            .param("byteOffset", "0")
                            .param("maxLines", "100")
                            .contentType(MediaType.APPLICATION_JSON))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.buildId").value(300))
                    .andExpect(jsonPath("$.hasLogs").value(true))
                    .andExpect(jsonPath("$.lines[0]").value("Starting build..."))
                    .andExpect(jsonPath("$.lines[1]").value("Stage CLONE complete."))
                    .andExpect(jsonPath("$.nextByteOffset").value(50))
                    .andExpect(jsonPath("$.lineCount").value(2))
                    .andExpect(jsonPath("$.endOfLog").value(false));
        }

        @Test
        @DisplayName("Should return empty log response if build has no logs")
        void getLogs_empty() throws Exception {
            when(buildRepository.findByIdAndUserId(300L, 1L))
                    .thenReturn(Optional.of(testBuild));

            when(logCollector.hasLog(1L, 300L)).thenReturn(false);

            mockMvc.perform(get("/api/builds/300/logs")
                            .contentType(MediaType.APPLICATION_JSON))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.buildId").value(300))
                    .andExpect(jsonPath("$.hasLogs").value(false))
                    .andExpect(jsonPath("$.lines").isEmpty())
                    .andExpect(jsonPath("$.lineCount").value(0))
                    .andExpect(jsonPath("$.endOfLog").value(false));
        }
    }

    @Nested
    @DisplayName("POST /api/builds/trigger - Trigger build")
    class TriggerBuildTests {

        @Test
        @DisplayName("Should trigger build successfully when admission gate permits")
        void triggerBuild_success() throws Exception {
            TriggerBuildRequest request = TriggerBuildRequest.builder()
                    .pipelineId(200L)
                    .branch("main")
                    .commitHash("a1b2c3d4e5f6")
                    .commitMessage("Trigger manual build")
                    .commitAuthor("testuser")
                    .build();

            when(pipelineRepository.findByIdAndUserId(200L, 1L))
                    .thenReturn(Optional.of(testPipeline));

            when(buildService.createBuild(eq(1L), eq(200L), eq("a1b2c3d4e5f6"), eq("Trigger manual build"), eq("testuser"), eq("main")))
                    .thenReturn(testBuild);

            mockMvc.perform(post("/api/builds/trigger")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(request)))
                    .andExpect(status().isCreated())
                    .andExpect(jsonPath("$.id").value(300))
                    .andExpect(jsonPath("$.repositoryId").value(100))
                    .andExpect(jsonPath("$.pipelineId").value(200))
                    .andExpect(jsonPath("$.status").value("PENDING"));
        }

        @Test
        @DisplayName("Should reject build creation with 503 Service Unavailable when admission gate is LOCKED")
        void triggerBuild_lockedGate_returns503() throws Exception {
            TriggerBuildRequest request = TriggerBuildRequest.builder()
                    .pipelineId(200L)
                    .branch("main")
                    .commitHash("a1b2c3d4e5f6")
                    .build();

            when(pipelineRepository.findByIdAndUserId(200L, 1L))
                    .thenReturn(Optional.of(testPipeline));

            when(buildService.createBuild(anyLong(), anyLong(), any(), any(), any(), any()))
                    .thenThrow(new BuildAdmissionRejectedException("context-1", BuildAdmissionState.LOCKED, "Locked for Step 11"));

            mockMvc.perform(post("/api/builds/trigger")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(request)))
                    .andExpect(status().isServiceUnavailable())
                    .andExpect(jsonPath("$.error").value("Service Unavailable"))
                    .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("Locked for Step 11")));
        }

        @Test
        @DisplayName("Should reject invalid trigger requests with missing pipelineId")
        void triggerBuild_invalidRequest() throws Exception {
            TriggerBuildRequest request = TriggerBuildRequest.builder()
                    .branch("main")
                    .commitHash("a1b2c3")
                    .build();

            mockMvc.perform(post("/api/builds/trigger")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(objectMapper.writeValueAsString(request)))
                    .andExpect(status().isBadRequest());
        }
    }

    @Nested
    @DisplayName("GET /api/builds/repository/{repositoryId} and /api/builds/pipeline/{pipelineId}")
    class ScopedHistoryTests {

        @Test
        @DisplayName("Should return builds for owned repository")
        void getBuildsByRepository_success() throws Exception {
            when(repositoryRepository.existsByIdAndUserId(100L, 1L)).thenReturn(true);
            when(buildRepository.findByUserIdAndRepositoryId(eq(1L), eq(100L), any(PageRequest.class)))
                    .thenReturn(new PageImpl<>(List.of(testBuild), PageRequest.of(0, 10), 1));

            mockMvc.perform(get("/api/builds/repository/100")
                            .contentType(MediaType.APPLICATION_JSON))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.totalElements").value(1))
                    .andExpect(jsonPath("$.content[0].id").value(300));
        }

        @Test
        @DisplayName("Should return 404 when querying repository of another tenant")
        void getBuildsByRepository_crossTenant_returns404() throws Exception {
            when(repositoryRepository.existsByIdAndUserId(999L, 1L)).thenReturn(false);

            mockMvc.perform(get("/api/builds/repository/999")
                            .contentType(MediaType.APPLICATION_JSON))
                    .andExpect(status().isNotFound());
        }

        @Test
        @DisplayName("Should return builds for owned pipeline")
        void getBuildsByPipeline_success() throws Exception {
            when(pipelineRepository.existsByIdAndUserId(200L, 1L)).thenReturn(true);
            when(buildRepository.findByUserIdAndPipelineId(eq(1L), eq(200L), any(PageRequest.class)))
                    .thenReturn(new PageImpl<>(List.of(testBuild), PageRequest.of(0, 10), 1));

            mockMvc.perform(get("/api/builds/pipeline/200")
                            .contentType(MediaType.APPLICATION_JSON))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.totalElements").value(1))
                    .andExpect(jsonPath("$.content[0].id").value(300));
        }

        @Test
        @DisplayName("Should return 404 when querying pipeline of another tenant")
        void getBuildsByPipeline_crossTenant_returns404() throws Exception {
            when(pipelineRepository.existsByIdAndUserId(888L, 1L)).thenReturn(false);

            mockMvc.perform(get("/api/builds/pipeline/888")
                            .contentType(MediaType.APPLICATION_JSON))
                    .andExpect(status().isNotFound());
        }
    }

    @Nested
    @DisplayName("POST /api/builds/{buildId}/cancel - Cancel build")
    class CancelBuildTests {

        @Test
        @DisplayName("Should cancel PENDING build successfully")
        void cancelBuild_pending_success() throws Exception {
            Build abortedBuild = Build.builder()
                    .id(300L)
                    .user(testUser)
                    .repository(testRepo)
                    .pipeline(testPipeline)
                    .buildNumber(1)
                    .commitHash("a1b2c3d4e5f6")
                    .branch("main")
                    .status(BuildStatus.ABORTED)
                    .errorMessage("Build cancelled by user before execution")
                    .build();

            when(jenkinsService.cancelBuild(1L, 300L))
                    .thenReturn(abortedBuild);

            mockMvc.perform(post("/api/builds/300/cancel")
                            .contentType(MediaType.APPLICATION_JSON))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.status").value("ABORTED"))
                    .andExpect(jsonPath("$.errorMessage").value("Build cancelled by user before execution"));
        }

        @Test
        @DisplayName("Should return 409 Conflict when attempting to cancel an already finished build")
        void cancelBuild_alreadyFinished_returns409() throws Exception {
            when(jenkinsService.cancelBuild(1L, 300L))
                    .thenThrow(new com.platform.cicd.common.ResourceConflictException("Cannot cancel build #1 with terminal status SUCCESS"));

            mockMvc.perform(post("/api/builds/300/cancel")
                            .contentType(MediaType.APPLICATION_JSON))
                    .andExpect(status().isConflict())
                    .andExpect(jsonPath("$.error").value("Conflict"));
        }

        @Test
        @DisplayName("Should return 404 when cancelling build not owned by user")
        void cancelBuild_crossTenant_returns404() throws Exception {
            when(jenkinsService.cancelBuild(1L, 999L))
                    .thenThrow(new ResourceNotFoundException("Build not found with id: 999"));

            mockMvc.perform(post("/api/builds/999/cancel")
                            .contentType(MediaType.APPLICATION_JSON))
                    .andExpect(status().isNotFound());
        }
    }

    @Nested
    @DisplayName("GET /api/builds/{buildId}/events - SSE event stream")
    class SseEventStreamTests {

        @Test
        @DisplayName("Should open SSE event stream for owned build")
        void subscribe_success() throws Exception {
            org.springframework.web.servlet.mvc.method.annotation.SseEmitter emitter =
                    new org.springframework.web.servlet.mvc.method.annotation.SseEmitter(30000L);

            when(eventStreamService.subscribe(eq(1L), eq(300L), eq(null)))
                    .thenReturn(emitter);

            mockMvc.perform(get("/api/builds/300/events")
                            .accept(MediaType.TEXT_EVENT_STREAM_VALUE))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("Should pass Last-Event-ID header to subscription service for replay")
        void subscribe_withLastEventId() throws Exception {
            org.springframework.web.servlet.mvc.method.annotation.SseEmitter emitter =
                    new org.springframework.web.servlet.mvc.method.annotation.SseEmitter(30000L);

            when(eventStreamService.subscribe(eq(1L), eq(300L), eq("300:5")))
                    .thenReturn(emitter);

            mockMvc.perform(get("/api/builds/300/events")
                            .header("Last-Event-ID", "300:5")
                            .accept(MediaType.TEXT_EVENT_STREAM_VALUE))
                    .andExpect(status().isOk());
        }

        @Test
        @DisplayName("Should return 404 when subscribing to a build of another tenant")
        void subscribe_crossTenant_returns404() throws Exception {
            when(eventStreamService.subscribe(eq(1L), eq(999L), any()))
                    .thenThrow(new ResourceNotFoundException("Build not found or access denied for build ID: 999"));

            mockMvc.perform(get("/api/builds/999/events")
                            .accept(MediaType.APPLICATION_JSON, MediaType.TEXT_EVENT_STREAM))
                    .andExpect(status().isNotFound());
        }
    }
}
