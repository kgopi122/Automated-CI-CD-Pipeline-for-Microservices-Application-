package com.platform.cicd.deployment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.docker.DockerContainerInspectResult;
import com.platform.cicd.docker.DockerImageInspectResult;
import com.platform.cicd.docker.DockerService;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.repository.RepositoryRepository;
import com.platform.cicd.security.EncryptionService;
import com.platform.cicd.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DeploymentHibernateAndLifecycleTest {

    @Mock private DeploymentRepository deploymentRepository;
    @Mock private BuildRepository buildRepository;
    @Mock private RepositoryRepository repositoryRepository;
    @Mock private DockerService dockerService;
    @Mock private DeploymentHealthCheckService healthCheckService;
    @Mock private PlatformTransactionManager transactionManager;

    private DeploymentService deploymentService;
    private DeploymentHealthMonitor healthMonitor;

    private User user;
    private Repository repository;
    private Pipeline pipeline;
    private Build build;

    @BeforeEach
    void setUp() {
        lenient().when(transactionManager.getTransaction(any(TransactionDefinition.class)))
                .thenReturn(new SimpleTransactionStatus());

        deploymentService = new DeploymentService(
                deploymentRepository,
                buildRepository,
                repositoryRepository,
                dockerService,
                new DeploymentPortDetectorService(dockerService),
                healthCheckService,
                new DeploymentEventStreamService(),
                new EncryptionService("0123456789abcdef0123456789abcdef"),
                new ObjectMapper()
        );
        ReflectionTestUtils.setField(deploymentService, "transactionManager", transactionManager);

        healthMonitor = new DeploymentHealthMonitor(
                deploymentRepository, deploymentService, healthCheckService, dockerService);

        user = new User();
        user.setId(70L);

        repository = new Repository();
        repository.setId(117L);
        repository.setUser(user);
        repository.setFullName("kgopi122/deep-fake-detection-system");

        pipeline = new Pipeline();
        pipeline.setId(10L);
        pipeline.setUser(user);
        pipeline.setRepository(repository);
        pipeline.setName("deep-fake-detection-system-ci");

        build = new Build();
        build.setId(347L);
        build.setBuildNumber(1);
        build.setUser(user);
        build.setRepository(repository);
        build.setPipeline(pipeline);
        build.setBranch("main");
        build.setStatus(BuildStatus.SUCCESS);
        build.setImageTag("kgopi122/deep-fake-detection-system-frontend:latest");
        build.setCompletedAt(Instant.now());
    }

    @Test
    void test1_listDeploymentResponses_mapsWithoutLazyProxyLeak() {
        Deployment dep = Deployment.builder()
                .id(1L).build(build).user(user).repository(repository)
                .containerName("deep-fake-detection-system-ci-b1")
                .previewSubdomain("df-1").previewUrl("http://localhost:8100")
                .allocatedPort(8100).containerPort(80).status(DeploymentStatus.RUNNING)
                .healthStatus(DeploymentHealthStatus.HEALTHY).approvalStatus(DeploymentApprovalStatus.APPROVED)
                .imageTag("kgopi122/deep-fake-detection-system-frontend:latest")
                .build();

        when(deploymentRepository.findByUserIdOrderByCreatedAtDesc(70L)).thenReturn(List.of(dep));

        List<DeploymentResponse> responses = deploymentService.getUserDeploymentResponses(70L);

        assertEquals(1, responses.size());
        assertEquals(347L, responses.get(0).getBuildId());
        assertEquals(1, responses.get(0).getBuildNumber());
        assertEquals("deep-fake-detection-system-ci", responses.get(0).getPipelineName());
    }

    @Test
    void test2_getDeploymentResponse_mapsDetailsInsideTransaction() {
        Deployment dep = Deployment.builder()
                .id(2L).build(build).user(user).repository(repository)
                .containerName("c2").previewSubdomain("c2-sub").previewUrl("http://localhost:8101")
                .allocatedPort(8101).containerPort(80).status(DeploymentStatus.RUNNING)
                .healthStatus(DeploymentHealthStatus.HEALTHY).approvalStatus(DeploymentApprovalStatus.APPROVED)
                .build();
        when(deploymentRepository.findByIdAndUserId(2L, 70L)).thenReturn(Optional.of(dep));

        DeploymentResponse resp = deploymentService.getDeploymentResponse(70L, 2L);
        assertEquals("main", resp.getBranch());
        assertEquals("kgopi122/deep-fake-detection-system", resp.getRepositoryFullName());
    }

    @Test
    void test3_dtoMappingIncludesAssociatedBuildInfo() {
        Deployment dep = Deployment.builder()
                .id(3L).build(build).user(user).repository(repository)
                .environmentName("local").previewSubdomain("s3").previewUrl("http://localhost:8102")
                .status(DeploymentStatus.STARTING).approvalStatus(DeploymentApprovalStatus.APPROVED)
                .build();

        DeploymentResponse dto = DeploymentResponse.fromEntity(dep);
        assertEquals(347L, dto.getBuildId());
        assertEquals(1, dto.getBuildNumber());
        assertEquals(10L, dto.getPipelineId());
    }

    @Test
    void test4_asyncExecutionRunsInsideTransactionBoundaries() {
        Deployment dep = Deployment.builder()
                .id(4L).build(build).user(user).repository(repository)
                .containerName("c4").previewSubdomain("s4").previewUrl("http://localhost:8103")
                .allocatedPort(8103).containerPort(80).restartPolicy("unless-stopped").healthCheckPath("/")
                .imageTag("kgopi122/deep-fake-detection-system-frontend:latest")
                .status(DeploymentStatus.VALIDATING).healthStatus(DeploymentHealthStatus.UNKNOWN)
                .build();

        when(deploymentRepository.findByIdAndUserId(4L, 70L)).thenReturn(Optional.of(dep));
        when(deploymentRepository.save(any(Deployment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(dockerService.imageExists("kgopi122/deep-fake-detection-system-frontend:latest")).thenReturn(true);
        when(dockerService.createAndStartContainer(any())).thenReturn("cid-4");
        when(healthCheckService.verifyContainerAndEndpoint("cid-4", 8103, "/", 6, 2000L))
                .thenReturn(new DeploymentHealthCheckService.HealthCheckResult(true, DeploymentHealthStatus.HEALTHY, "HTTP 200"));
        when(dockerService.inspectContainer("cid-4"))
                .thenReturn(DockerContainerInspectResult.builder().id("cid-4").running(true).stateStatus("running").build());

        deploymentService.executeContainerDeployment(4L, 70L);

        assertEquals(DeploymentStatus.RUNNING, dep.getStatus());
        assertEquals(DeploymentHealthStatus.HEALTHY, dep.getHealthStatus());
        verify(transactionManager, atLeast(4)).getTransaction(any());
    }

    @Test
    void test5_scheduledHealthCheckUpdatesStoppedContainer() {
        Deployment running = Deployment.builder()
                .id(5L).containerId("cid-5").allocatedPort(8104).healthCheckPath("/")
                .status(DeploymentStatus.RUNNING).healthStatus(DeploymentHealthStatus.HEALTHY)
                .build();

        when(dockerService.isConnected()).thenReturn(true);
        when(deploymentRepository.findByStatus(DeploymentStatus.RUNNING)).thenReturn(List.of(running));
        when(dockerService.inspectContainer("cid-5"))
                .thenReturn(DockerContainerInspectResult.builder().id("cid-5").running(false).stateStatus("exited").build());
        when(deploymentRepository.findById(5L)).thenReturn(Optional.of(running));
        when(deploymentRepository.save(any(Deployment.class))).thenAnswer(inv -> inv.getArgument(0));

        healthMonitor.pollRunningDeployments();

        assertEquals(DeploymentStatus.FAILED, running.getStatus());
        assertEquals(DeploymentHealthStatus.UNHEALTHY, running.getHealthStatus());
        assertTrue(running.getErrorMessage().contains("exited"));
    }

    @Test
    void test6_restartAndRedeployReturnDtosCleanly() {
        Deployment dep = Deployment.builder()
                .id(6L).build(build).user(user).repository(repository)
                .containerId("cid-6").status(DeploymentStatus.STOPPED)
                .approvalStatus(DeploymentApprovalStatus.APPROVED)
                .previewSubdomain("s6").previewUrl("http://localhost:8105")
                .build();

        when(deploymentRepository.findByIdAndUserId(6L, 70L)).thenReturn(Optional.of(dep));
        when(deploymentRepository.save(any(Deployment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(dockerService.isConnected()).thenReturn(true);

        DeploymentResponse restarted = deploymentService.restartDeploymentResponse(70L, 6L);
        assertEquals(DeploymentStatus.RUNNING, restarted.getStatus());
        verify(dockerService).restartContainer("cid-6");

        when(buildRepository.findByIdAndUserIdAndRepositoryId(347L, 70L, 117L)).thenReturn(Optional.of(build));
        DeploymentResponse redeployed = deploymentService.redeployResponse(70L, 6L, 347L);
        assertEquals(DeploymentStatus.VALIDATING, redeployed.getStatus());
    }

    @Test
    void test7_missingBuildHandledSafelyInDtoMapping() {
        Deployment orphan = Deployment.builder()
                .id(7L).build(null).user(user).repository(null)
                .environmentName("local").previewSubdomain("s7").previewUrl("http://localhost:8106")
                .status(DeploymentStatus.FAILED).build();

        DeploymentResponse dto = DeploymentResponse.fromEntity(orphan);
        assertNull(dto.getBuildId());
        assertNull(dto.getBuildNumber());
        assertNull(dto.getPipelineName());
    }

    @Test
    void test8_duplicateInFlightDeploymentReturnsExistingIdempotently() {
        Deployment inFlight = Deployment.builder()
                .id(8L).build(build).user(user).repository(repository)
                .containerName("deep-fake-detection-system-ci-b1")
                .imageTag("kgopi122/deep-fake-detection-system-frontend:latest")
                .allocatedPort(8100).containerPort(80).status(DeploymentStatus.DEPLOYING)
                .build();

        when(buildRepository.findByIdAndUserId(347L, 70L)).thenReturn(Optional.of(build));
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.imageExists("kgopi122/deep-fake-detection-system-frontend:latest")).thenReturn(true);
        when(dockerService.inspectImage("kgopi122/deep-fake-detection-system-frontend:latest"))
                .thenReturn(DockerImageInspectResult.builder().exposedPorts(List.of(80)).build());
        when(deploymentRepository.findFirstByUserIdAndBuildIdAndImageTagAndContainerNameAndStatusInOrderByCreatedAtDesc(
                eq(70L), eq(347L), eq("kgopi122/deep-fake-detection-system-frontend:latest"),
                eq("deep-fake-detection-system-ci-b1"), anyCollection()))
                .thenReturn(Optional.of(inFlight));

        CreateDeploymentRequest req = CreateDeploymentRequest.builder()
                .buildId(347L)
                .containerName("deep-fake-detection-system-ci-b1")
                .hostPort(8100)
                .containerPort(80)
                .build();

        Deployment result = deploymentService.triggerLocalDeployment(70L, req);
        assertEquals(8L, result.getId());
        verify(deploymentRepository, never()).save(any());

        inFlight.setStatus(DeploymentStatus.RUNNING);
        assertThrows(ResourceConflictException.class, () -> deploymentService.triggerLocalDeployment(70L, req));
    }

    @Test
    void test9_preContainerFailureDoesNotMarkHealthUnhealthy() {
        Deployment dep = Deployment.builder()
                .id(9L).build(build).user(user).repository(repository)
                .containerName("c9").previewSubdomain("s9").previewUrl("http://localhost:8107")
                .allocatedPort(8107).containerPort(80).imageTag("missing:latest")
                .status(DeploymentStatus.VALIDATING).healthStatus(DeploymentHealthStatus.UNKNOWN)
                .build();

        when(deploymentRepository.findByIdAndUserId(9L, 70L)).thenReturn(Optional.of(dep));
        when(deploymentRepository.save(any(Deployment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(dockerService.imageExists("missing:latest")).thenReturn(false);

        deploymentService.executeContainerDeployment(9L, 70L);

        assertEquals(DeploymentStatus.FAILED, dep.getStatus());
        assertEquals(DeploymentHealthStatus.UNKNOWN, dep.getHealthStatus());
        assertTrue(dep.getErrorMessage().contains("not found"));
    }

    @Test
    void test10_persistenceOfRunningStatusAfterVerifiedStartup() {
        Deployment dep = Deployment.builder()
                .id(10L).build(build).user(user).repository(repository)
                .containerName("c10").previewSubdomain("s10").previewUrl("http://localhost:8108")
                .allocatedPort(8108).containerPort(80).imageTag("kgopi122/deep-fake-detection-system-frontend:latest")
                .status(DeploymentStatus.VALIDATING).healthStatus(DeploymentHealthStatus.UNKNOWN)
                .build();

        when(deploymentRepository.findByIdAndUserId(10L, 70L)).thenReturn(Optional.of(dep));
        when(deploymentRepository.save(any(Deployment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(dockerService.imageExists("kgopi122/deep-fake-detection-system-frontend:latest")).thenReturn(true);
        when(dockerService.createAndStartContainer(any())).thenReturn("cid-10");
        when(healthCheckService.verifyContainerAndEndpoint("cid-10", 8108, null, 6, 2000L))
                .thenReturn(new DeploymentHealthCheckService.HealthCheckResult(true, DeploymentHealthStatus.HEALTHY, "HTTP 200"));
        when(dockerService.inspectContainer("cid-10"))
                .thenReturn(DockerContainerInspectResult.builder().id("cid-10").running(true).stateStatus("running").build());

        deploymentService.executeContainerDeployment(10L, 70L);

        assertEquals(DeploymentStatus.RUNNING, dep.getStatus());
        assertEquals(DeploymentHealthStatus.HEALTHY, dep.getHealthStatus());
        assertEquals("cid-10", dep.getContainerId());
        assertNull(dep.getErrorMessage());
    }

    @Test
    void test11_recoverInterruptedImagePreparationMarksFailedWithUnknownHealth() {
        Deployment stuckImagePrep = Deployment.builder()
                .id(11L).status(DeploymentStatus.IMAGE_PREPARATION).healthStatus(DeploymentHealthStatus.UNKNOWN)
                .containerId(null)
                .build();
        Deployment stuckStarting = Deployment.builder()
                .id(12L).status(DeploymentStatus.STARTING).healthStatus(DeploymentHealthStatus.UNKNOWN)
                .containerId("cid-12")
                .build();

        when(deploymentRepository.findByStatusIn(anyCollection())).thenReturn(List.of(stuckImagePrep, stuckStarting));
        when(deploymentRepository.save(any(Deployment.class))).thenAnswer(inv -> inv.getArgument(0));

        int recovered = deploymentService.recoverInterruptedDeployments();

        assertEquals(2, recovered);
        assertEquals(DeploymentStatus.FAILED, stuckImagePrep.getStatus());
        assertEquals(DeploymentHealthStatus.UNKNOWN, stuckImagePrep.getHealthStatus());
        assertTrue(stuckImagePrep.getErrorMessage().contains("IMAGE_PREPARATION"));
        assertEquals(DeploymentStatus.FAILED, stuckStarting.getStatus());
        assertEquals(DeploymentHealthStatus.UNHEALTHY, stuckStarting.getHealthStatus());
    }

    @Test
    void test12_restartingCrashLoopContainerFailsStartupCheck() {
        Deployment dep = Deployment.builder()
                .id(13L).build(build).user(user).repository(repository)
                .containerName("c13").previewSubdomain("s13").previewUrl("http://localhost:8109")
                .allocatedPort(8109).containerPort(80).imageTag("kgopi122/deep-fake-detection-system-frontend:latest")
                .status(DeploymentStatus.VALIDATING).healthStatus(DeploymentHealthStatus.UNKNOWN)
                .build();

        when(deploymentRepository.findByIdAndUserId(13L, 70L)).thenReturn(Optional.of(dep));
        when(deploymentRepository.save(any(Deployment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(dockerService.imageExists("kgopi122/deep-fake-detection-system-frontend:latest")).thenReturn(true);
        when(dockerService.createAndStartContainer(any())).thenReturn("cid-13");
        when(healthCheckService.verifyContainerAndEndpoint("cid-13", 8109, null, 6, 2000L))
                .thenReturn(new DeploymentHealthCheckService.HealthCheckResult(false, DeploymentHealthStatus.UNHEALTHY, "Container is crash-looping/restarting"));
        when(dockerService.inspectContainer("cid-13"))
                .thenReturn(DockerContainerInspectResult.builder().id("cid-13").running(true).restarting(true).stateStatus("restarting").build());
        when(dockerService.getContainerLogs("cid-13", 50)).thenReturn("nginx: [emerg] host not found in upstream");

        deploymentService.executeContainerDeployment(13L, 70L);

        assertEquals(DeploymentStatus.FAILED, dep.getStatus());
        assertEquals(DeploymentHealthStatus.UNHEALTHY, dep.getHealthStatus());
        assertTrue(dep.getErrorMessage().contains("crash-looping"));
    }
}
