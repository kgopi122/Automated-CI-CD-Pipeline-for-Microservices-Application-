package com.platform.cicd.build;

import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.docker.resource.BuildAdmissionGate;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.pipeline.PipelineRepository;
import com.platform.cicd.pipeline.PipelineStatus;
import com.platform.cicd.pipeline.PipelineTriggerType;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.user.User;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BuildServiceTest {

    @Mock
    private BuildRepository buildRepository;

    @Mock
    private PipelineRepository pipelineRepository;

    @Mock
    private EntityManager entityManager;

    @Mock
    private BuildAdmissionGate admissionGate;

    @InjectMocks
    private BuildService buildService;

    private User testUser;
    private Repository testRepo;
    private Pipeline testPipeline;

    @BeforeEach
    void setUp() {
        testUser = User.builder()
                .id(1L)
                .username("devuser")
                .email("dev@example.com")
                .build();

        testRepo = Repository.builder()
                .id(10L)
                .user(testUser)
                .repoName("my-service")
                .defaultBranch("main")
                .build();

        testPipeline = Pipeline.builder()
                .id(100L)
                .user(testUser)
                .repository(testRepo)
                .name("CI Pipeline")
                .triggerType(PipelineTriggerType.PUSH)
                .status(PipelineStatus.IDLE)
                .build();
    }

    @Test
    @DisplayName("Should create first build with buildNumber 1 and initial status PENDING using pessimistic lock")
    void createBuild_FirstBuild_AllocatesNumberOne() {
        when(entityManager.find(eq(Pipeline.class), eq(100L), eq(LockModeType.PESSIMISTIC_WRITE)))
                .thenReturn(testPipeline);
        when(buildRepository.findTopByPipelineIdAndUserIdOrderByBuildNumberDesc(100L, 1L))
                .thenReturn(Optional.empty());

        when(buildRepository.save(any(Build.class))).thenAnswer(invocation -> invocation.getArgument(0));

        Build created = buildService.createBuild(
                1L,
                100L,
                "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2",
                "feat: initial commit",
                "Alice",
                "main"
        );

        assertNotNull(created);
        assertEquals(1, created.getBuildNumber());
        assertEquals(BuildStatus.PENDING, created.getStatus());
        assertEquals("a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2", created.getCommitHash());
        assertEquals("feat: initial commit", created.getCommitMessage());
        assertEquals("Alice", created.getCommitAuthor());
        assertEquals("main", created.getBranch());
        assertEquals(testPipeline, created.getPipeline());
        assertEquals(testUser, created.getUser());
        assertEquals(testRepo, created.getRepository());
        assertEquals(PipelineTriggerType.PUSH, created.getPipeline().getTriggerType());

        // Pipeline status should be updated to RUNNING
        assertEquals(PipelineStatus.RUNNING, testPipeline.getStatus());
        verify(pipelineRepository).save(testPipeline);
    }

    @Test
    @DisplayName("Should safely allocate next incremental buildNumber when previous builds exist")
    void createBuild_SubsequentBuild_AllocatesIncrementalNumber() {
        Build previousBuild = Build.builder()
                .id(50L)
                .buildNumber(7)
                .pipeline(testPipeline)
                .build();

        when(entityManager.find(eq(Pipeline.class), eq(100L), eq(LockModeType.PESSIMISTIC_WRITE)))
                .thenReturn(testPipeline);
        when(buildRepository.findTopByPipelineIdAndUserIdOrderByBuildNumberDesc(100L, 1L))
                .thenReturn(Optional.of(previousBuild));

        ArgumentCaptor<Build> buildCaptor = ArgumentCaptor.forClass(Build.class);
        when(buildRepository.save(buildCaptor.capture())).thenAnswer(invocation -> invocation.getArgument(0));

        buildService.createBuild(
                1L,
                100L,
                "f6e5d4c3b2a1f6e5d4c3b2a1f6e5d4c3b2a1f6e5",
                "fix: null pointer",
                "Bob",
                "develop"
        );

        Build captured = buildCaptor.getValue();
        assertEquals(8, captured.getBuildNumber());
        assertEquals(BuildStatus.PENDING, captured.getStatus());
        assertEquals("develop", captured.getBranch());
    }

    @Test
    @DisplayName("Should reject build creation if pipeline does not belong to trusted user")
    void createBuild_UnauthorizedTenant_ThrowsException() {
        when(entityManager.find(eq(Pipeline.class), eq(100L), eq(LockModeType.PESSIMISTIC_WRITE)))
                .thenReturn(testPipeline);

        assertThrows(ResourceNotFoundException.class, () ->
                buildService.createBuild(999L, 100L, "hash", "msg", "author", "main"));
    }

    @Test
    @DisplayName("Should validate required arguments for build creation")
    void createBuild_MissingHashOrBranch_ThrowsException() {
        assertThrows(IllegalArgumentException.class, () ->
                buildService.createBuild(1L, 100L, "", "msg", "author", "main"));

        assertThrows(IllegalArgumentException.class, () ->
                buildService.createBuild(1L, 100L, "hash", "msg", "author", "   "));
    }

    @Test
    @DisplayName("Should reject build creation when admission gate is not READY")
    void createBuild_AdmissionGateNotReady_ThrowsException() {
        org.mockito.Mockito.doThrow(new IllegalStateException("Build admission rejected: Gate is in state LOCKED"))
                .when(admissionGate).checkAdmission(any());

        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                buildService.createBuild(1L, 100L, "hash123", "msg", "author", "main"));

        assertEquals("Build admission rejected: Gate is in state LOCKED", ex.getMessage());
        org.mockito.Mockito.verify(admissionGate).checkAdmission("pipeline-100");
    }

    @Test
    @DisplayName("Should store originating webhook delivery when provided")
    void createBuild_WithWebhookDelivery_StoresOriginatingDelivery() {
        com.platform.cicd.github.WebhookDelivery delivery = com.platform.cicd.github.WebhookDelivery.builder()
                .id(777L)
                .deliveryId("del-777")
                .build();

        when(entityManager.find(eq(Pipeline.class), eq(100L), eq(LockModeType.PESSIMISTIC_WRITE)))
                .thenReturn(testPipeline);
        when(buildRepository.findTopByPipelineIdAndUserIdOrderByBuildNumberDesc(100L, 1L))
                .thenReturn(Optional.empty());

        ArgumentCaptor<Build> buildCaptor = ArgumentCaptor.forClass(Build.class);
        when(buildRepository.save(buildCaptor.capture())).thenAnswer(invocation -> invocation.getArgument(0));

        Build created = buildService.createBuild(
                1L, 100L, "hash123", "msg", "author", "main", delivery
        );

        assertNotNull(created);
        assertEquals(delivery, created.getWebhookDelivery());
        assertEquals(777L, created.getWebhookDelivery().getId());
    }

    @Test
    @DisplayName("Should leave webhookDelivery null for manual or non-webhook build")
    void createBuild_WithoutWebhookDelivery_LeavesWebhookDeliveryNull() {
        when(entityManager.find(eq(Pipeline.class), eq(100L), eq(LockModeType.PESSIMISTIC_WRITE)))
                .thenReturn(testPipeline);
        when(buildRepository.findTopByPipelineIdAndUserIdOrderByBuildNumberDesc(100L, 1L))
                .thenReturn(Optional.empty());

        ArgumentCaptor<Build> buildCaptor = ArgumentCaptor.forClass(Build.class);
        when(buildRepository.save(buildCaptor.capture())).thenAnswer(invocation -> invocation.getArgument(0));

        Build created = buildService.createBuild(
                1L, 100L, "hash123", "msg", "author", "main"
        );

        assertNotNull(created);
        assertNull(created.getWebhookDelivery());
    }

    @Test
    @DisplayName("Should permit valid build transitions including PENDING to FAILED and BUILDING to UNCERTAIN")
    void transitionStatus_ValidTransitions_Succeed() {
        Build build = Build.builder()
                .id(10L)
                .status(BuildStatus.PENDING)
                .pipeline(testPipeline)
                .user(testUser)
                .repository(testRepo)
                .build();

        when(buildRepository.findByIdAndUserId(10L, 1L)).thenReturn(Optional.of(build));
        when(buildRepository.save(any(Build.class))).thenAnswer(invocation -> invocation.getArgument(0));

        // 1. PENDING -> FAILED
        Build failedBuild = buildService.transitionStatus(1L, 10L, BuildStatus.FAILED);
        assertEquals(BuildStatus.FAILED, failedBuild.getStatus());

        // 2. Idempotent transition to same status
        Build sameStatus = buildService.transitionStatus(1L, 10L, BuildStatus.FAILED);
        assertEquals(BuildStatus.FAILED, sameStatus.getStatus());

        // 3. BUILDING -> UNCERTAIN
        build.setStatus(BuildStatus.BUILDING);
        Build uncertainBuild = buildService.transitionStatus(1L, 10L, BuildStatus.UNCERTAIN);
        assertEquals(BuildStatus.UNCERTAIN, uncertainBuild.getStatus());
    }

    @Test
    @DisplayName("Should reject invalid build transitions from terminal status")
    void transitionStatus_InvalidTransition_ThrowsException() {
        Build build = Build.builder()
                .id(10L)
                .status(BuildStatus.SUCCESS)
                .pipeline(testPipeline)
                .user(testUser)
                .repository(testRepo)
                .build();

        when(buildRepository.findByIdAndUserId(10L, 1L)).thenReturn(Optional.of(build));

        assertThrows(IllegalStateException.class, () ->
                buildService.transitionStatus(1L, 10L, BuildStatus.BUILDING));
    }
}

