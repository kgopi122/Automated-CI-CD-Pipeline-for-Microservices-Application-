package com.platform.cicd.build;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.cicd.build.dto.BuildLogResponse;
import com.platform.cicd.build.dto.BuildResponse;
import com.platform.cicd.build.dto.BuildStageResponse;
import com.platform.cicd.build.dto.TriggerBuildRequest;
import com.platform.cicd.build.event.BuildEvent;
import com.platform.cicd.build.event.BuildEventStreamService;
import com.platform.cicd.build.event.BuildEventType;
import com.platform.cicd.build.event.InternalBuildDomainEvent;
import com.platform.cicd.build.log.BuildLogCollector;
import com.platform.cicd.build.log.LocalFilesystemBuildLogStorage;
import com.platform.cicd.build.orchestration.*;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.docker.resource.BuildAdmissionGate;
import com.platform.cicd.docker.resource.BuildAdmissionRejectedException;
import com.platform.cicd.docker.resource.BuildConcurrencyLimiter;
import com.platform.cicd.jenkins.*;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.pipeline.PipelineRepository;
import com.platform.cicd.pipeline.PipelineStatus;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.repository.RepositoryRepository;
import com.platform.cicd.security.CustomUserDetails;
import com.platform.cicd.user.User;
import com.platform.cicd.user.UserRole;
import com.platform.cicd.user.UserStatus;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * End-to-End Build Execution Lifecycle Integration Test.
 *
 * <p>Validates the complete connected build execution lifecycle across real application components:
 * <ul>
 *   <li>{@link BuildController} (MockMvc REST layer)</li>
 *   <li>{@link BuildService}</li>
 *   <li>{@link BuildExecutionWorker}</li>
 *   <li>{@link DefaultBuildOrchestrationEngine}</li>
 *   <li>{@link BuildExecutionAdapterRegistry}</li>
 *   <li>{@link JenkinsBuildExecutionAdapter}</li>
 *   <li>{@link JenkinsLogIngestionService}</li>
 *   <li>{@link BuildLogCollector} + {@link LocalFilesystemBuildLogStorage}</li>
 *   <li>{@link BuildStageExecutionCoordinator}</li>
 *   <li>{@link BuildConcurrencyLimiter}</li>
 *   <li>{@link BuildEventStreamService} (SSE real-time streaming)</li>
 * </ul>
 *
 * <p>Controlled Test Doubles:
 * <ul>
 *   <li>{@link JenkinsApiClient} is controlled deterministically without calling a live external Jenkins controller.</li>
 *   <li>In-memory repository layer provides atomic, thread-safe persistence without altering the user's MySQL database.</li>
 * </ul>
 */
public class BuildExecutionLifecycleIntegrationTest {

    @TempDir
    Path tempLogDir;

    private final ObjectMapper objectMapper = new ObjectMapper();

    // In-memory persistence store
    private final ConcurrentHashMap<Long, Build> buildsDb = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, BuildStage> stagesDb = new ConcurrentHashMap<>();
    private final AtomicLong buildIdGenerator = new AtomicLong(100L);
    private final AtomicLong stageIdGenerator = new AtomicLong(1L);

    // Repositories
    private BuildRepository buildRepository;
    private BuildStageRepository buildStageRepository;
    private PipelineRepository pipelineRepository;
    private RepositoryRepository repositoryRepository;
    private JenkinsJobRepository jenkinsJobRepository;
    private EntityManager entityManager;

    // Real Components
    private LocalFilesystemBuildLogStorage logStorage;
    private BuildEventStreamService eventStreamService;
    private BuildLogCollector logCollector;
    private BuildStageExecutionCoordinator stageCoordinator;
    private BuildConcurrencyLimiter concurrencyLimiter;
    private BuildAdmissionGate admissionGate;
    private ApplicationEventPublisher eventPublisher;

    private JenkinsApiClient jenkinsApiClient;
    private JenkinsBuildStateManager jenkinsBuildStateManager;
    private JenkinsRecoveryService jenkinsRecoveryService;
    private JenkinsService jenkinsService;
    private JenkinsBuildExecutionAdapter jenkinsAdapter;
    private BuildExecutionAdapterRegistry adapterRegistry;
    private JenkinsLogIngestionService logIngestionService;
    private DefaultBuildOrchestrationEngine orchestrationEngine;
    private BuildService buildService;
    private BuildExecutionWorker worker;
    private BuildController buildController;

    private MockMvc mockMvc;

    // Test Domain Entities
    private User tenantUser1;
    private User tenantUser2;
    private CustomUserDetails principalUser1;
    private CustomUserDetails principalUser2;
    private Repository testRepo1;
    private Pipeline testPipeline1;

    // Thread-local current user for MockMvc
    private final ThreadLocal<CustomUserDetails> activePrincipal = new ThreadLocal<>();
    private final List<InternalBuildDomainEvent> capturedDomainEvents = new CopyOnWriteArrayList<>();

    @BeforeEach
    void setUp() {
        buildsDb.clear();
        stagesDb.clear();
        capturedDomainEvents.clear();
        buildIdGenerator.set(100L);
        stageIdGenerator.set(1L);

        tenantUser1 = User.builder()
                .id(1L)
                .publicId("usr-tenant-1")
                .username("dev-tenant-1")
                .email("tenant1@example.com")
                .role(UserRole.ROLE_USER)
                .status(UserStatus.ACTIVE)
                .build();
        principalUser1 = new CustomUserDetails(tenantUser1);

        tenantUser2 = User.builder()
                .id(2L)
                .publicId("usr-tenant-2")
                .username("dev-tenant-2")
                .email("tenant2@example.com")
                .role(UserRole.ROLE_USER)
                .status(UserStatus.ACTIVE)
                .build();
        principalUser2 = new CustomUserDetails(tenantUser2);
        activePrincipal.set(principalUser1);

        testRepo1 = Repository.builder()
                .id(10L)
                .user(tenantUser1)
                .ownerName("platform-org")
                .repoName("microservice-app")
                .fullName("platform-org/microservice-app")
                .cloneUrl("https://github.com/platform-org/microservice-app.git")
                .defaultBranch("main")
                .build();

        testPipeline1 = Pipeline.builder()
                .id(20L)
                .user(tenantUser1)
                .repository(testRepo1)
                .name("main-ci")
                .status(PipelineStatus.IDLE)
                .build();

        // 1. Setup in-memory repository mocks
        buildRepository = mock(BuildRepository.class);
        buildStageRepository = mock(BuildStageRepository.class);
        pipelineRepository = mock(PipelineRepository.class);
        repositoryRepository = mock(RepositoryRepository.class);
        jenkinsJobRepository = mock(JenkinsJobRepository.class);
        entityManager = mock(EntityManager.class);

        setupInMemoryRepositoryStubbing();

        // 2. Setup real storage & logging
        logStorage = new LocalFilesystemBuildLogStorage(tempLogDir.toString());
        eventStreamService = new BuildEventStreamService(buildRepository, 50, 100, 1800000L);

        logCollector = new BuildLogCollector(
                logStorage,
                buildRepository,
                32768,
                10485760L,
                new SimpleObjectProvider<>(eventStreamService)
        );

        // 3. Setup event publisher to bridge domain events to eventStreamService
        eventPublisher = event -> {
            if (event instanceof InternalBuildDomainEvent domainEvent) {
                capturedDomainEvents.add(domainEvent);
                eventStreamService.onTransactionalBuildEvent(domainEvent);
            }
        };

        // 4. Setup real stage coordinator
        stageCoordinator = new BuildStageExecutionCoordinator(buildStageRepository, buildRepository, eventPublisher);

        // 5. Setup admission gate and concurrency limiter
        admissionGate = new BuildAdmissionGate();
        admissionGate.transitionToReady("Verified clean test baseline");
        concurrencyLimiter = new BuildConcurrencyLimiter(2);

        // 6. Setup Jenkins client test double
        jenkinsApiClient = mock(JenkinsApiClient.class);
        when(jenkinsApiClient.checkHealth()).thenReturn(true);
        when(jenkinsApiClient.jobExists(anyString())).thenReturn(true);

        // 7. Setup Jenkins services
        jenkinsBuildStateManager = new JenkinsBuildStateManager(buildRepository, eventPublisher);

        jenkinsRecoveryService = new JenkinsRecoveryService(
                jenkinsApiClient,
                new JenkinsConfiguration(),
                jenkinsJobRepository,
                buildRepository,
                concurrencyLimiter,
                mock(BuildService.class),
                stageCoordinator,
                jenkinsBuildStateManager
        );

        jenkinsService = new JenkinsService(
                jenkinsApiClient,
                buildRepository,
                jenkinsJobRepository,
                jenkinsRecoveryService,
                jenkinsBuildStateManager
        );
        jenkinsService.setAdmissionGate(admissionGate);

        // 8. Setup adapter & registry
        jenkinsAdapter = new JenkinsBuildExecutionAdapter(jenkinsService, buildRepository, admissionGate);
        adapterRegistry = new BuildExecutionAdapterRegistry(List.of(jenkinsAdapter));

        // 9. Setup log ingestion service
        logIngestionService = new JenkinsLogIngestionService(jenkinsApiClient, logCollector, 131072);

        // 10. Setup orchestration engine
        orchestrationEngine = new DefaultBuildOrchestrationEngine(
                buildRepository,
                null, // will be wired after buildService is created
                admissionGate,
                concurrencyLimiter,
                adapterRegistry,
                stageCoordinator,
                logCollector,
                "JENKINS"
        );
        orchestrationEngine.setLogIngestionService(logIngestionService);

        // 11. Setup build service
        buildService = new BuildService(buildRepository, pipelineRepository, entityManager, admissionGate, eventPublisher);

        // Wire buildService into orchestrationEngine and recoveryService
        // Use reflection to set buildService in DefaultBuildOrchestrationEngine
        try {
            java.lang.reflect.Field bsField = DefaultBuildOrchestrationEngine.class.getDeclaredField("buildService");
            bsField.setAccessible(true);
            bsField.set(orchestrationEngine, buildService);
        } catch (Exception e) {
            throw new RuntimeException("Failed to wire buildService into orchestrationEngine", e);
        }

        // 12. Setup execution worker
        BuildWorkerProperties workerProps = new BuildWorkerProperties();
        workerProps.setEnabled(true);
        workerProps.setMaxBuildsPerPoll(10);
        workerProps.setMaxConcurrentTriggers(2);
        workerProps.setShutdownTimeoutMs(2000);

        worker = new BuildExecutionWorker(
                workerProps,
                buildRepository,
                buildService,
                jenkinsService,
                jenkinsRecoveryService,
                jenkinsApiClient,
                orchestrationEngine,
                concurrencyLimiter
        );
        worker.setAdmissionGate(admissionGate);
        worker.setLogIngestionService(logIngestionService);
        worker.init();

        // 13. Setup BuildController
        buildController = new BuildController(
                buildRepository,
                buildService,
                pipelineRepository,
                repositoryRepository,
                stageCoordinator,
                logCollector,
                eventStreamService,
                jenkinsService,
                orchestrationEngine
        );

        // 14. Setup MockMvc with dynamic principal resolver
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
                return activePrincipal.get();
            }
        };

        mockMvc = MockMvcBuilders.standaloneSetup(buildController)
                .setCustomArgumentResolvers(principalResolver)
                .setControllerAdvice(new com.platform.cicd.common.GlobalExceptionHandler())
                .build();
    }

    private void setupInMemoryRepositoryStubbing() {
        when(buildRepository.save(any(Build.class))).thenAnswer(inv -> {
            Build b = inv.getArgument(0);
            if (b.getId() == null) {
                b.setId(buildIdGenerator.incrementAndGet());
            }
            buildsDb.put(b.getId(), b);
            return b;
        });

        when(buildRepository.findById(anyLong())).thenAnswer(inv -> {
            Long id = inv.getArgument(0);
            return Optional.ofNullable(buildsDb.get(id));
        });

        when(buildRepository.findByIdAndUserId(anyLong(), anyLong())).thenAnswer(inv -> {
            Long id = inv.getArgument(0);
            Long uid = inv.getArgument(1);
            Build b = buildsDb.get(id);
            if (b != null && b.getUser() != null && uid.equals(b.getUser().getId())) {
                return Optional.of(b);
            }
            return Optional.empty();
        });

        when(buildRepository.findTopByPipelineIdAndUserIdOrderByBuildNumberDesc(anyLong(), anyLong())).thenAnswer(inv -> {
            Long pid = inv.getArgument(0);
            Long uid = inv.getArgument(1);
            return buildsDb.values().stream()
                    .filter(b -> b.getPipeline() != null && pid.equals(b.getPipeline().getId()))
                    .filter(b -> b.getUser() != null && uid.equals(b.getUser().getId()))
                    .max(Comparator.comparingInt(b -> b.getBuildNumber() != null ? b.getBuildNumber() : 0));
        });

        when(buildRepository.findPendingBuildsForExecution(eq(BuildStatus.PENDING), any())).thenAnswer(inv ->
                buildsDb.values().stream()
                        .filter(b -> b.getStatus() == BuildStatus.PENDING)
                        .sorted(Comparator.comparing(b -> b.getId() != null ? b.getId() : 0L))
                        .toList()
        );

        when(buildRepository.findBuildsByStatus(any(), any())).thenAnswer(inv -> {
            BuildStatus status = inv.getArgument(0);
            return buildsDb.values().stream()
                    .filter(b -> b.getStatus() == status)
                    .sorted(Comparator.comparing(b -> b.getId() != null ? b.getId() : 0L))
                    .toList();
        });

        when(buildRepository.claimBuildForTrigger(anyLong(), anyLong(), any(), any())).thenAnswer(inv -> {
            Long bid = inv.getArgument(0);
            Long uid = inv.getArgument(1);
            Build b = buildsDb.get(bid);
            if (b != null && b.getUser() != null && uid.equals(b.getUser().getId()) && b.getStatus() == BuildStatus.PENDING) {
                b.setStatus(BuildStatus.TRIGGERING);
                return 1;
            }
            return 0;
        });

        when(buildRepository.transitionTriggeringToQueued(anyLong(), any(), any(), any(), any())).thenAnswer(inv -> {
            Long bid = inv.getArgument(0);
            String queueUrl = inv.getArgument(3);
            Long queueId = inv.getArgument(4);
            Build b = buildsDb.get(bid);
            if (b != null && b.getStatus() == BuildStatus.TRIGGERING) {
                b.setStatus(BuildStatus.QUEUED);
                b.setJenkinsQueueUrl(queueUrl);
                b.setJenkinsQueueId(queueId);
                return 1;
            }
            return 0;
        });

        when(buildRepository.transitionBuildStatusAtomic(anyLong(), anyLong(), any(), any(), any(), any())).thenAnswer(inv -> {
            Long bid = inv.getArgument(0);
            Long uid = inv.getArgument(1);
            BuildStatus current = inv.getArgument(2);
            BuildStatus target = inv.getArgument(3);
            Build b = buildsDb.get(bid);
            if (b != null && b.getUser() != null && uid.equals(b.getUser().getId()) && b.getStatus() == current) {
                b.setStatus(target);
                return 1;
            }
            return 0;
        });

        when(buildRepository.claimUncertainBuildForRecovery(anyLong(), any(), any(), any())).thenAnswer(inv -> {
            Long bid = inv.getArgument(0);
            Build b = buildsDb.get(bid);
            if (b != null && b.getStatus() == BuildStatus.UNCERTAIN) {
                b.setRecoveredAt(Instant.now());
                b.setUpdatedAt(Instant.now());
                return 1;
            }
            return 0;
        });

        // BuildStage repository
        when(buildStageRepository.save(any(BuildStage.class))).thenAnswer(inv -> {
            BuildStage s = inv.getArgument(0);
            if (s.getId() == null) {
                s.setId(stageIdGenerator.incrementAndGet());
            }
            stagesDb.put(s.getId(), s);
            return s;
        });

        when(buildStageRepository.saveAll(any())).thenAnswer(inv -> {
            Iterable<BuildStage> list = inv.getArgument(0);
            for (BuildStage s : list) {
                if (s.getId() == null) {
                    s.setId(stageIdGenerator.incrementAndGet());
                }
                stagesDb.put(s.getId(), s);
            }
            return list;
        });

        when(buildStageRepository.findByBuildIdOrderByStageOrderAsc(anyLong())).thenAnswer(inv -> {
            Long bid = inv.getArgument(0);
            return stagesDb.values().stream()
                    .filter(s -> s.getBuild() != null && bid.equals(s.getBuild().getId()))
                    .sorted(Comparator.comparingInt(BuildStage::getStageOrder))
                    .toList();
        });

        when(buildStageRepository.findByBuildIdAndBuildUserIdOrderByStageOrderAsc(anyLong(), anyLong())).thenAnswer(inv -> {
            Long bid = inv.getArgument(0);
            Long uid = inv.getArgument(1);
            return stagesDb.values().stream()
                    .filter(s -> s.getBuild() != null && bid.equals(s.getBuild().getId()))
                    .filter(s -> s.getBuild().getUser() != null && uid.equals(s.getBuild().getUser().getId()))
                    .sorted(Comparator.comparingInt(BuildStage::getStageOrder))
                    .toList();
        });

        when(buildStageRepository.findByBuildIdAndStageOrder(anyLong(), anyInt())).thenAnswer(inv -> {
            Long bid = inv.getArgument(0);
            Integer order = inv.getArgument(1);
            return stagesDb.values().stream()
                    .filter(s -> s.getBuild() != null && bid.equals(s.getBuild().getId()))
                    .filter(s -> order.equals(s.getStageOrder()))
                    .findFirst();
        });

        when(buildStageRepository.findByBuildIdAndBuildUserIdAndStageOrder(anyLong(), anyLong(), anyInt())).thenAnswer(inv -> {
            Long bid = inv.getArgument(0);
            Long uid = inv.getArgument(1);
            Integer order = inv.getArgument(2);
            return stagesDb.values().stream()
                    .filter(s -> s.getBuild() != null && bid.equals(s.getBuild().getId()))
                    .filter(s -> s.getBuild().getUser() != null && uid.equals(s.getBuild().getUser().getId()))
                    .filter(s -> order.equals(s.getStageOrder()))
                    .findFirst();
        });

        // Pipeline and Repository lookups
        when(pipelineRepository.findByIdAndUserId(eq(20L), eq(1L))).thenReturn(Optional.of(testPipeline1));
        when(repositoryRepository.findByIdAndUserId(eq(10L), eq(1L))).thenReturn(Optional.of(testRepo1));
        when(entityManager.find(eq(Pipeline.class), eq(20L), any(LockModeType.class))).thenReturn(testPipeline1);
    }

    // =========================================================================
    // Scenario 1: Primary Complete End-to-End Connected Lifecycle (Steps 1-16)
    // =========================================================================

    @Test
    @DisplayName("Scenario 1: Primary Lifecycle — Complete Connected Sequence (Trigger -> Orchestration -> Queue -> Building -> Logs -> Success -> SSE -> REST)")
    void primaryLifecycle_CompleteConnectedSequence() throws Exception {
        // --- Setup Test Doubles for Jenkins Execution ---
        String expectedJobName = "cicd_u1_r10_pipeline";
        Long expectedQueueId = 501L;
        String queueUrl = "http://localhost:8081/queue/item/" + expectedQueueId + "/";
        int jenkinsBuildNum = 12;

        // Capture parameters submitted to Jenkins
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> paramsCaptor = ArgumentCaptor.forClass(Map.class);
        when(jenkinsApiClient.triggerBuildWithParameters(eq(expectedJobName), paramsCaptor.capture()))
                .thenReturn(queueUrl);
        when(jenkinsApiClient.extractQueueId(eq(queueUrl))).thenReturn(expectedQueueId);

        // Queue item poll: reports executable Jenkins build #12
        JenkinsQueueItem executableItem = JenkinsQueueItem.builder()
                .id(expectedQueueId)
                .cancelled(false)
                .executable(JenkinsExecutable.builder().number(jenkinsBuildNum).url("http://localhost:8081/job/" + expectedJobName + "/12/").build())
                .build();
        when(jenkinsApiClient.getQueueItem(expectedQueueId)).thenReturn(executableItem);
        when(jenkinsApiClient.getQueueItemByUrl(eq(queueUrl))).thenReturn(executableItem);

        // Progressive log chunk 1
        byte[] logChunk1 = "STEP 1: Compiling Java source files...\nSTEP 2: Running unit tests...\n".getBytes(StandardCharsets.UTF_8);
        JenkinsProgressiveLog progressiveChunk1 = JenkinsProgressiveLog.builder()
                .rawBytes(logChunk1)
                .startOffset(0L)
                .nextByteOffset(logChunk1.length)
                .hasMoreData(true)
                .bytesRead(logChunk1.length)
                .build();

        // Progressive log chunk 2 (final)
        byte[] logChunk2 = "STEP 3: Packaging JAR artifact...\nSUCCESS: Build completed successfully!\n".getBytes(StandardCharsets.UTF_8);
        JenkinsProgressiveLog progressiveChunk2 = JenkinsProgressiveLog.builder()
                .rawBytes(logChunk2)
                .startOffset(logChunk1.length)
                .nextByteOffset(logChunk1.length + logChunk2.length)
                .hasMoreData(false)
                .bytesRead(logChunk2.length)
                .build();

        when(jenkinsApiClient.getProgressiveLog(eq(expectedJobName), eq(jenkinsBuildNum), eq(0L)))
                .thenReturn(progressiveChunk1);
        when(jenkinsApiClient.getProgressiveLog(eq(expectedJobName), eq(jenkinsBuildNum), eq((long) logChunk1.length)))
                .thenReturn(progressiveChunk2);

        // Jenkins build details: First active (building = true), then completed (building = false, SUCCESS)
        JenkinsBuildDetails runningDetails = JenkinsBuildDetails.builder()
                .number(jenkinsBuildNum)
                .building(true)
                .result(null)
                .build();
        JenkinsBuildDetails finishedDetails = JenkinsBuildDetails.builder()
                .number(jenkinsBuildNum)
                .building(false)
                .result("SUCCESS")
                .build();

        when(jenkinsApiClient.getBuildDetails(eq(expectedJobName), eq(jenkinsBuildNum)))
                .thenReturn(runningDetails, runningDetails, finishedDetails);

        // -----------------------------------------------------------------
        // Step 1: Authenticated tenant submits build trigger request via REST
        // -----------------------------------------------------------------
        TriggerBuildRequest triggerReq = TriggerBuildRequest.builder()
                .pipelineId(20L)
                .branch("main")
                .commitHash("f00ba42c0ffeebadb00b55551111222233334444")
                .commitMessage("feat: Connected lifecycle integration")
                .commitAuthor("developer1")
                .build();

        String responseJson = mockMvc.perform(post("/api/builds/trigger")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(triggerReq)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.pipelineId").value(20))
                .andExpect(jsonPath("$.status").value("PENDING"))
                .andExpect(jsonPath("$.buildNumber").value(1))
                .andReturn().getResponse().getContentAsString();

        BuildResponse createdBuild = objectMapper.readValue(responseJson, BuildResponse.class);
        Long buildId = createdBuild.getId();
        assertThat(buildId).isNotNull();

        // Step 2: Build record is durably persisted
        Build persistedBuild = buildsDb.get(buildId);
        assertThat(persistedBuild).isNotNull();
        assertThat(persistedBuild.getStatus()).isEqualTo(BuildStatus.PENDING);

        // Subscribe an SSE client to the real-time event stream for this build
        SseEmitter sseEmitter = eventStreamService.subscribe(1L, buildId, null);
        assertThat(sseEmitter).isNotNull();
        assertThat(eventStreamService.getSubscriberCount(buildId)).isEqualTo(1);

        // -----------------------------------------------------------------
        // Step 3 & 4: Worker claims and dispatches the build via orchestration engine
        // -----------------------------------------------------------------
        assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(2);
        worker.processPendingBuild(1L, buildId);

        // Step 5: Jenkins trigger submitted with exact PLATFORM_BUILD_ID correlation parameter
        verify(jenkinsApiClient, times(1)).triggerBuildWithParameters(eq(expectedJobName), anyMap());
        Map<String, String> submittedParams = paramsCaptor.getValue();
        assertThat(submittedParams).containsKey(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME);
        assertThat(submittedParams.get(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME)).isEqualTo(String.valueOf(buildId));

        // Step 6: Jenkins queue response is tracked
        assertThat(persistedBuild.getStatus()).isEqualTo(BuildStatus.QUEUED);
        assertThat(persistedBuild.getJenkinsQueueId()).isEqualTo(expectedQueueId);
        assertThat(concurrencyLimiter.isBuildTracked(buildId)).isTrue();
        assertThat(concurrencyLimiter.getActiveCount()).isEqualTo(1);

        // -----------------------------------------------------------------
        // Step 7: Worker tracking cycle converts QUEUED build to BUILDING #12
        // -----------------------------------------------------------------
        worker.trackActiveBuilds();
        assertThat(persistedBuild.getStatus()).isEqualTo(BuildStatus.BUILDING);
        assertThat(persistedBuild.getJenkinsBuildNumber()).isEqualTo(jenkinsBuildNum);

        // -----------------------------------------------------------------
        // Step 8 & 9: Progressive logs polled & in-progress stages inspected
        // -----------------------------------------------------------------
        worker.trackActiveBuilds(); // Polls running build: ingests chunk 1
        verify(jenkinsApiClient, times(1)).getProgressiveLog(eq(expectedJobName), eq(jenkinsBuildNum), eq(0L));

        // Inspect in-progress build stages via REST
        mockMvc.perform(get("/api/builds/" + buildId + "/stages"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].stageName").value("VALIDATION"))
                .andExpect(jsonPath("$[0].status").value("SUCCESS"))
                .andExpect(jsonPath("$[1].stageName").value("WORKSPACE_PREPARATION"))
                .andExpect(jsonPath("$[1].status").value("SUCCESS"))
                .andExpect(jsonPath("$[2].stageName").value("BUILD"))
                .andExpect(jsonPath("$[2].status").value("RUNNING"))
                .andExpect(jsonPath("$[3].stageName").value("FINALIZATION"))
                .andExpect(jsonPath("$[3].status").value("PENDING"));

        // -----------------------------------------------------------------
        // Step 10 & 11: Jenkins reports terminal SUCCESS & final progressive log drain completes
        // -----------------------------------------------------------------
        worker.trackActiveBuilds(); // Polls finished build: ingests chunk 2, completes execution

        // -----------------------------------------------------------------
        // Step 12: Stage 3 and Stage 4 reach correct terminal states (SUCCESS)
        // -----------------------------------------------------------------
        List<BuildStage> stages = stageCoordinator.getStagesForBuild(1L, buildId);
        assertThat(stages).hasSize(4);
        assertThat(stages.get(0).getStatus()).isEqualTo(BuildStageStatus.SUCCESS); // VALIDATION
        assertThat(stages.get(1).getStatus()).isEqualTo(BuildStageStatus.SUCCESS); // WORKSPACE_PREPARATION
        assertThat(stages.get(2).getStatus()).isEqualTo(BuildStageStatus.SUCCESS); // BUILD
        assertThat(stages.get(3).getStatus()).isEqualTo(BuildStageStatus.SUCCESS); // FINALIZATION

        // -----------------------------------------------------------------
        // Step 13: BuildConcurrencyLimiter releases permit exactly once
        // -----------------------------------------------------------------
        assertThat(concurrencyLimiter.isBuildTracked(buildId)).isFalse();
        assertThat(concurrencyLimiter.getActiveCount()).isEqualTo(0);
        assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(2);

        // -----------------------------------------------------------------
        // Step 14 & 15: Terminal domain event published & received by SSE subscriber
        // -----------------------------------------------------------------
        assertThat(capturedDomainEvents).isNotEmpty();
        boolean hasTerminalSuccessEvent = capturedDomainEvents.stream()
                .anyMatch(e -> e.getEventType() == BuildEventType.BUILD_STATUS_CHANGED
                        && "SUCCESS".equals(String.valueOf(e.getData().get("status"))));
        assertThat(hasTerminalSuccessEvent).isTrue();

        // -----------------------------------------------------------------
        // Step 16: REST status and log endpoints return final persisted state
        // -----------------------------------------------------------------
        mockMvc.perform(get("/api/builds/" + buildId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(buildId))
                .andExpect(jsonPath("$.status").value("SUCCESS"))
                .andExpect(jsonPath("$.buildNumber").value(1));

        mockMvc.perform(get("/api/builds/" + buildId + "/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"));

        // Check full persisted log content from physical filesystem storage
        mockMvc.perform(get("/api/builds/" + buildId + "/logs"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.hasLogs").value(true));

        List<String> diskLines = logStorage.readLog(1L, buildId, 0L, 100).getLines();
        String fullLogText = String.join("\n", diskLines);
        assertThat(fullLogText).contains("STEP 1: Compiling Java source files");
        assertThat(fullLogText).contains("STEP 2: Running unit tests");
        assertThat(fullLogText).contains("STEP 3: Packaging JAR artifact");
        assertThat(fullLogText).contains("SUCCESS: Build completed successfully");
    }

    // =========================================================================
    // Scenario 2: Jenkins Build Failure Lifecycle
    // =========================================================================

    @Test
    @DisplayName("Scenario 2: Jenkins Build Failure Lifecycle — Stage 3 FAILED, Stage 4 SUCCESS, Build FAILED, Permit Released Exactly Once")
    void jenkinsBuildFailure_Lifecycle() throws Exception {
        String jobName = "cicd_u1_r10_pipeline";
        Long queueId = 502L;
        String queueUrl = "http://localhost:8081/queue/item/" + queueId + "/";
        int buildNum = 13;

        when(jenkinsApiClient.triggerBuildWithParameters(eq(jobName), anyMap())).thenReturn(queueUrl);
        when(jenkinsApiClient.extractQueueId(eq(queueUrl))).thenReturn(queueId);

        JenkinsQueueItem executableItem = JenkinsQueueItem.builder()
                .id(queueId)
                .cancelled(false)
                .executable(JenkinsExecutable.builder().number(buildNum).build())
                .build();
        when(jenkinsApiClient.getQueueItem(queueId)).thenReturn(executableItem);
        when(jenkinsApiClient.getQueueItemByUrl(eq(queueUrl))).thenReturn(executableItem);

        // Progressive log with error
        byte[] failLog = "ERROR: Compilation error at line 42: ';' expected\nBUILD FAILED\n".getBytes(StandardCharsets.UTF_8);
        when(jenkinsApiClient.getProgressiveLog(eq(jobName), eq(buildNum), eq(0L)))
                .thenReturn(JenkinsProgressiveLog.builder().rawBytes(failLog).startOffset(0L).nextByteOffset(failLog.length).hasMoreData(false).bytesRead(failLog.length).build());

        // Jenkins reports running then FAILURE
        JenkinsBuildDetails runningDetails = JenkinsBuildDetails.builder()
                .number(buildNum)
                .building(true)
                .result(null)
                .build();
        JenkinsBuildDetails failureDetails = JenkinsBuildDetails.builder()
                .number(buildNum)
                .building(false)
                .result("FAILURE")
                .build();
        when(jenkinsApiClient.getBuildDetails(eq(jobName), eq(buildNum))).thenReturn(runningDetails, failureDetails);

        // 1. Create build
        Build build = buildService.createBuild(1L, 20L, "aabbccddeeff00112233445566778899aabbccdd", "fix: compiler error", "dev", "main");
        Long buildId = build.getId();

        // 2. Dispatch
        worker.processPendingBuild(1L, buildId);
        assertThat(concurrencyLimiter.getActiveCount()).isEqualTo(1);

        // 3. Track queue -> building
        worker.trackActiveBuilds();
        assertThat(build.getStatus()).isEqualTo(BuildStatus.BUILDING);

        // 4. Track building -> terminal failure
        worker.trackActiveBuilds();
        assertThat(build.getStatus()).isEqualTo(BuildStatus.FAILED);

        // 5. Verify Stage 3 is FAILED, Stage 4 is SUCCESS (finalization completed cleanly)
        List<BuildStage> stages = stageCoordinator.getStagesForBuild(1L, buildId);
        assertThat(stages.get(2).getStatus()).isEqualTo(BuildStageStatus.FAILED);
        assertThat(stages.get(2).getErrorMessage()).contains("Jenkins build completed with FAILURE");
        assertThat(stages.get(3).getStatus()).isEqualTo(BuildStageStatus.SUCCESS);

        // 6. Concurrency permit released exactly once
        assertThat(concurrencyLimiter.isBuildTracked(buildId)).isFalse();
        assertThat(concurrencyLimiter.getActiveCount()).isEqualTo(0);

        // 7. REST verification
        mockMvc.perform(get("/api/builds/" + buildId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"));
    }

    // =========================================================================
    // Scenario 3: Confirmed Queue Cancellation Lifecycle
    // =========================================================================

    @Test
    @DisplayName("Scenario 3: Confirmed Queue Cancellation — Build Transitions to ABORTED, Stage 3 FAILED, Stage 4 SUCCESS, Permit Released")
    void confirmedQueueCancellation_Lifecycle() throws Exception {
        String jobName = "cicd_u1_r10_pipeline";
        Long queueId = 503L;
        String queueUrl = "http://localhost:8081/queue/item/" + queueId + "/";

        when(jenkinsApiClient.triggerBuildWithParameters(eq(jobName), anyMap())).thenReturn(queueUrl);
        when(jenkinsApiClient.extractQueueId(eq(queueUrl))).thenReturn(queueId);

        // Remote Jenkins reports queue item cancelled
        JenkinsQueueItem cancelledQueueItem = JenkinsQueueItem.builder()
                .id(queueId)
                .cancelled(true)
                .build();
        when(jenkinsApiClient.getQueueItem(queueId)).thenReturn(cancelledQueueItem);
        when(jenkinsApiClient.getQueueItemByUrl(eq(queueUrl))).thenReturn(cancelledQueueItem);

        Build build = buildService.createBuild(1L, 20L, "11223344556677889900aabbccddeeff11223344", "test: queue cancellation", "dev", "main");
        Long buildId = build.getId();

        worker.processPendingBuild(1L, buildId);
        assertThat(build.getStatus()).isEqualTo(BuildStatus.QUEUED);
        assertThat(concurrencyLimiter.getActiveCount()).isEqualTo(1);

        // Worker tracks queue item and discovers cancellation
        worker.trackActiveBuilds();

        // Verified: Build transitions to ABORTED, Stage 3 FAILED with abort message, Stage 4 SUCCESS, permit released
        assertThat(build.getStatus()).isEqualTo(BuildStatus.ABORTED);
        List<BuildStage> stages = stageCoordinator.getStagesForBuild(1L, buildId);
        assertThat(stages.get(2).getStatus()).isEqualTo(BuildStageStatus.FAILED);
        assertThat(stages.get(2).getErrorMessage()).contains("cancelled on Jenkins");
        assertThat(stages.get(3).getStatus()).isEqualTo(BuildStageStatus.SUCCESS);

        assertThat(concurrencyLimiter.isBuildTracked(buildId)).isFalse();
        assertThat(concurrencyLimiter.getActiveCount()).isEqualTo(0);

        mockMvc.perform(get("/api/builds/" + buildId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ABORTED"));
    }

    // =========================================================================
    // Scenario 4: Confirmed Running Build Cancellation Lifecycle
    // =========================================================================

    @Test
    @DisplayName("Scenario 4: Confirmed Running Build Cancellation via REST — Stop on Jenkins, ABORTED Status, Permit Released")
    void confirmedRunningBuildCancellation_Lifecycle() throws Exception {
        String jobName = "cicd_u1_r10_pipeline";
        int buildNum = 14;

        Build build = buildService.createBuild(1L, 20L, "11223344556677889900aabbccddeeff11223344", "test: running cancel", "dev", "main");
        Long buildId = build.getId();
        build.setStatus(BuildStatus.BUILDING);
        build.setJenkinsBuildNumber(buildNum);
        buildsDb.put(buildId, build);

        concurrencyLimiter.acquireSlot(buildId, Duration.ofSeconds(1));
        stageCoordinator.initializeStages(1L, buildId, null);
        stageCoordinator.startStage(1L, buildId, 1);
        stageCoordinator.completeStageSuccess(1L, buildId, 1);
        stageCoordinator.startStage(1L, buildId, 2);
        stageCoordinator.completeStageSuccess(1L, buildId, 2);
        stageCoordinator.startStage(1L, buildId, 3);

        // Remote Jenkins reports build stop succeeded
        when(jenkinsApiClient.stopBuild(eq(jobName), eq(buildNum))).thenReturn(true);
        when(jenkinsApiClient.getBuildDetails(eq(jobName), eq(buildNum))).thenReturn(
                JenkinsBuildDetails.builder().number(buildNum).building(false).result("ABORTED").build()
        );

        // User requests cancellation via REST POST /api/builds/{id}/cancel
        mockMvc.perform(post("/api/builds/" + buildId + "/cancel"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ABORTED"));

        // Stage 3 FAILED (aborted), Stage 4 SUCCESS, permit released exactly once
        List<BuildStage> stages = stageCoordinator.getStagesForBuild(1L, buildId);
        assertThat(stages.get(2).getStatus()).isEqualTo(BuildStageStatus.FAILED);
        assertThat(stages.get(3).getStatus()).isEqualTo(BuildStageStatus.SUCCESS);

        assertThat(concurrencyLimiter.isBuildTracked(buildId)).isFalse();
        assertThat(concurrencyLimiter.getActiveCount()).isEqualTo(0);
    }

    // =========================================================================
    // Scenario 5: Uncertain Trigger Response (Slot Retained)
    // =========================================================================

    @Test
    @DisplayName("Scenario 5: Uncertain Trigger Response — Timeout Leaves Outcome UNCERTAIN and RETAINS Concurrency Permit Indefinitely")
    void uncertainTriggerResponse_Lifecycle() {
        String jobName = "cicd_u1_r10_pipeline";

        when(jenkinsApiClient.triggerBuildWithParameters(eq(jobName), anyMap()))
                .thenThrow(new JenkinsTimeoutException("Read timed out waiting for Jenkins trigger response", jobName, new java.util.concurrent.TimeoutException()));

        Build build = buildService.createBuild(1L, 20L, "11223344556677889900aabbccddeeff11223344", "test: timeout", "dev", "main");
        Long buildId = build.getId();

        worker.processPendingBuild(1L, buildId);

        // Build transitions to UNCERTAIN
        assertThat(build.getStatus()).isEqualTo(BuildStatus.UNCERTAIN);

        // Strict Invariant: Permit MUST be retained unconfirmed indefinitely; never auto-released
        assertThat(concurrencyLimiter.isBuildTracked(buildId)).isTrue();
        assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(1); // 1 out of 2 slots remains blocked
    }

    // =========================================================================
    // Scenario 6: Worker Restart & Authoritative Recovery of UNCERTAIN Build
    // =========================================================================

    @Test
    @DisplayName("Scenario 6: Worker Restart & Authoritative Recovery — UNCERTAIN Build Resolved via Positive Evidence, Permit Released")
    void workerRestartAndRecovery_UncertainBuild() {
        String jobName = "cicd_u1_r10_pipeline";
        int confirmedBuildNum = 15;

        Build build = buildService.createBuild(1L, 20L, "11223344556677889900aabbccddeeff11223344", "test: recovery", "dev", "main");
        Long buildId = build.getId();
        build.setStatus(BuildStatus.UNCERTAIN);
        build.setJenkinsBuildNumber(confirmedBuildNum);
        build.setJenkinsQueueId(505L);
        buildsDb.put(buildId, build);

        concurrencyLimiter.acquireSlot(buildId, Duration.ofSeconds(1));
        concurrencyLimiter.retainSlotUnconfirmed(buildId, "Initial uncertain timeout");
        assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(1);

        // Positive authoritative evidence discovered on Jenkins: build #15 succeeded!
        JenkinsQueueItem queueItem = JenkinsQueueItem.builder()
                .id(505L)
                .executable(JenkinsExecutable.builder().number(confirmedBuildNum).build())
                .build();
        when(jenkinsApiClient.getQueueItem(505L)).thenReturn(queueItem);

        JenkinsBuildDetails completedDetails = JenkinsBuildDetails.builder()
                .number(confirmedBuildNum)
                .building(false)
                .result("SUCCESS")
                .build();
        when(jenkinsApiClient.getBuildDetails(eq(jobName), eq(confirmedBuildNum))).thenReturn(completedDetails);

        // Perform explicit authoritative recovery
        jenkinsRecoveryService.recoverUncertainBuild(buildId);

        // Verified: Build transitions to SUCCESS, permit released safely
        assertThat(build.getStatus()).isEqualTo(BuildStatus.SUCCESS);
        assertThat(concurrencyLimiter.isBuildTracked(buildId)).isFalse();
        assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(2);
    }

    // =========================================================================
    // Scenario 7: Duplicate Completion Requests (Idempotency)
    // =========================================================================

    @Test
    @DisplayName("Scenario 7: Duplicate Completion Requests — Second Invocations Are Idempotent No-Ops Without Double Permit Release")
    void duplicateCompletionRequests_Idempotent() {
        Build build = buildService.createBuild(1L, 20L, "11223344556677889900aabbccddeeff11223344", "test: duplicate", "dev", "main");
        Long buildId = build.getId();
        build.setStatus(BuildStatus.BUILDING);
        buildsDb.put(buildId, build);

        concurrencyLimiter.acquireSlot(buildId, Duration.ofSeconds(1));
        stageCoordinator.initializeStages(1L, buildId, null);

        BuildExecutionResult terminalResult = BuildExecutionResult.builder()
                .buildId(buildId)
                .finalStatus(BuildStatus.SUCCESS)
                .engineType(BuildEngineType.JENKINS)
                .startedAt(Instant.now().minusSeconds(10))
                .completedAt(Instant.now())
                .duration(Duration.ofSeconds(10))
                .build();

        // First completion
        BuildExecutionResult res1 = orchestrationEngine.completeBuildExecution(1L, buildId, terminalResult);
        assertThat(res1.getFinalStatus()).isEqualTo(BuildStatus.SUCCESS);
        assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(2);

        // Duplicate completion attempt for the same build
        BuildExecutionResult res2 = orchestrationEngine.completeBuildExecution(1L, buildId, terminalResult);
        assertThat(res2.getFinalStatus()).isEqualTo(BuildStatus.SUCCESS);

        // Capacity and stages remain unaffected (no double release, no duplicate stage execution)
        assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(2);
        assertThat(build.getStatus()).isEqualTo(BuildStatus.SUCCESS);
    }

    // =========================================================================
    // Scenario 8: Tenant Isolation Across All REST Endpoints
    // =========================================================================

    @Test
    @DisplayName("Scenario 8: Tenant Isolation — Unauthorized Tenant Receives 404 For Build, Stages, and Logs")
    void tenantIsolation_EnforcedAcrossAllEndpoints() throws Exception {
        Build build = buildService.createBuild(1L, 20L, "11223344556677889900aabbccddeeff11223344", "test: isolation", "dev", "main");
        Long buildId = build.getId();

        // Switch active principal to Tenant 2
        activePrincipal.set(principalUser2);

        // Tenant 2 attempting to view Tenant 1's build
        mockMvc.perform(get("/api/builds/" + buildId))
                .andExpect(status().isNotFound());

        // Tenant 2 attempting to view Tenant 1's stages
        mockMvc.perform(get("/api/builds/" + buildId + "/stages"))
                .andExpect(status().isNotFound());

        // Tenant 2 attempting to view Tenant 1's logs
        mockMvc.perform(get("/api/builds/" + buildId + "/logs"))
                .andExpect(status().isNotFound());

        // Tenant 2 attempting to cancel Tenant 1's build
        mockMvc.perform(post("/api/builds/" + buildId + "/cancel"))
                .andExpect(status().isNotFound());
    }

    // =========================================================================
    // Scenario 9: Progressive Log Ingestion with Partial Lines
    // =========================================================================

    @Test
    @DisplayName("Scenario 9: Progressive Log Ingestion — Partial Lines Reconstructed Correctly Across Polling Cycles")
    void progressiveLogIngestion_PartialLines() throws Exception {
        String jobName = "cicd_u1_r10_pipeline";
        int buildNum = 16;
        Build build = buildService.createBuild(1L, 20L, "11223344556677889900aabbccddeeff11223344", "test: logs", "dev", "main");
        Long buildId = build.getId();

        // Chunk 1 has a partial line without newline at the end
        byte[] line1Bytes = "Line 1: Compiling\n".getBytes(StandardCharsets.UTF_8);
        byte[] chunk1 = "Line 1: Compiling\nLine 2: Incomplete ".getBytes(StandardCharsets.UTF_8);
        when(jenkinsApiClient.getProgressiveLog(eq(jobName), eq(buildNum), eq(0L)))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(chunk1)
                        .startOffset(0L)
                        .nextByteOffset(chunk1.length)
                        .hasMoreData(true)
                        .bytesRead(chunk1.length)
                        .build());

        // Chunk 2 finishes the line starting from offset of the committed complete line
        byte[] chunk2 = "Line 2: Incomplete fragment completed\nLine 3: Finished\n".getBytes(StandardCharsets.UTF_8);
        when(jenkinsApiClient.getProgressiveLog(eq(jobName), eq(buildNum), eq((long) line1Bytes.length)))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(chunk2)
                        .startOffset(line1Bytes.length)
                        .nextByteOffset(line1Bytes.length + chunk2.length)
                        .hasMoreData(false)
                        .bytesRead(chunk2.length)
                        .build());

        int linesIngested1 = logIngestionService.pollProgressiveLog(1L, buildId, jobName, buildNum);
        int linesIngested2 = logIngestionService.pollProgressiveLog(1L, buildId, jobName, buildNum);

        assertThat(linesIngested1).isGreaterThanOrEqualTo(1);
        assertThat(linesIngested2).isGreaterThanOrEqualTo(1);

        List<String> lines = logStorage.readLog(1L, buildId, 0L, 100).getLines();
        String combinedLogs = String.join("\n", lines);
        assertThat(combinedLogs).contains("Line 1: Compiling");
        assertThat(combinedLogs).contains("Line 2: Incomplete fragment completed");
        assertThat(combinedLogs).contains("Line 3: Finished");
    }

    // =========================================================================
    // Scenario 10: Log Checkpoint Corruption Fail-Closed Behavior
    // =========================================================================

    @Test
    @DisplayName("Scenario 10: Log Checkpoint Corruption — Strict Fail-Closed Behavior Prevents Reset to Zero")
    void logCheckpointCorruption_FailsClosedSafely() throws IOException {
        Long buildId = 200L;
        // Ingest legitimate log line and commit checkpoint
        logStorage.commitLogChunk(1L, buildId, List.of("First valid log chunk\n"), 100L);

        Path checkpointPath = tempLogDir.resolve("tenant_1").resolve("build_200.checkpoint");
        Path offsetPath = tempLogDir.resolve("tenant_1").resolve("build_200.offset");
        assertThat(Files.exists(checkpointPath)).isTrue();

        // Delete fallback legacy offset file to ensure checkpoint corruption fails closed
        Files.deleteIfExists(offsetPath);

        // Corrupt checkpoint file content
        Files.writeString(checkpointPath, "CORRUPTED_CRC_DATA_VERSION=99999\n", StandardCharsets.UTF_8);

        // Attempting to read corrupted checkpoint must fail closed with CorruptedLogCheckpointException
        assertThatThrownBy(() -> logStorage.ensureCrashConsistent(1L, buildId))
                .isInstanceOf(LocalFilesystemBuildLogStorage.CorruptedLogCheckpointException.class);
    }

    // =========================================================================
    // Scenario 11: SSE Subscriber Disconnect and REST Reconciliation
    // =========================================================================

    @Test
    @DisplayName("Scenario 11: SSE Client Disconnect — REST Endpoint Reconciles Authoritative Database State")
    void sseSubscriberDisconnect_RestReconciliation() throws Exception {
        Build build = buildService.createBuild(1L, 20L, "11223344556677889900aabbccddeeff11223344", "test: sse disconnect", "dev", "main");
        Long buildId = build.getId();

        // Client connects then disconnects
        SseEmitter emitter = eventStreamService.subscribe(1L, buildId, null);
        emitter.complete(); // Disconnect

        // Build transitions behind the scenes
        buildService.transitionStatus(1L, buildId, BuildStatus.BUILDING);
        buildService.transitionStatus(1L, buildId, BuildStatus.SUCCESS);

        // REST status query returns authoritative database state regardless of SSE disconnect
        mockMvc.perform(get("/api/builds/" + buildId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("SUCCESS"));
    }

    // =========================================================================
    // Scenario 12: Locked BuildAdmissionGate Strictly Blocks Execution
    // =========================================================================

    @Test
    @DisplayName("Scenario 12: Locked BuildAdmissionGate — Strict Fail-Closed Policy Blocks New Builds and Rejects Execution")
    void lockedBuildAdmissionGate_StrictFailClosedEnforcement() {
        BuildAdmissionGate lockedGate = new BuildAdmissionGate();
        lockedGate.lock("Security baseline locked fail-closed");

        BuildService securedBuildService = new BuildService(buildRepository, pipelineRepository, entityManager, lockedGate, eventPublisher);

        // Triggering build with locked gate throws BuildAdmissionRejectedException
        assertThatThrownBy(() -> securedBuildService.createBuild(1L, 20L, "11223344556677889900aabbccddeeff11223344", "msg", "author", "main"))
                .isInstanceOf(BuildAdmissionRejectedException.class)
                .hasMessageContaining("Gate is in state LOCKED");

        // Worker with locked gate aborts dispatch without touching Jenkins
        Build build = Build.builder().id(300L).user(tenantUser1).pipeline(testPipeline1).repository(testRepo1).status(BuildStatus.PENDING).build();
        buildsDb.put(300L, build);

        worker.setAdmissionGate(lockedGate);
        worker.processPendingBuild(1L, 300L);

        verify(jenkinsApiClient, never()).triggerBuildWithParameters(anyString(), anyMap());
    }

    // Helper class for Spring ObjectProvider simulation
    private static class SimpleObjectProvider<T> implements org.springframework.beans.factory.ObjectProvider<T> {
        private final T instance;
        public SimpleObjectProvider(T instance) { this.instance = instance; }
        @Override public T getObject() { return instance; }
        @Override public T getObject(Object... args) { return instance; }
        @Override public T getIfAvailable() { return instance; }
        @Override public T getIfUnique() { return instance; }
    }
}

