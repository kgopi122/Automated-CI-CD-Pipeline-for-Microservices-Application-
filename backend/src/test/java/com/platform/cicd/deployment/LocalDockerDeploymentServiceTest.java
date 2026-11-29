package com.platform.cicd.deployment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.docker.DockerContainerConfig;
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
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class LocalDockerDeploymentServiceTest {

    @Mock private DeploymentRepository deploymentRepository;
    @Mock private BuildRepository buildRepository;
    @Mock private RepositoryRepository repositoryRepository;
    @Mock private DockerService dockerService;
    @Mock private DeploymentHealthCheckService healthCheckService;

    private DeploymentPortDetectorService portDetectorService;
    private DeploymentEventStreamService eventStreamService;
    private EncryptionService encryptionService;
    private DeploymentService deploymentService;

    private User user;
    private Repository repository;
    private Pipeline pipeline;
    private Build successBuild;

    @BeforeEach
    void setUp() {
        portDetectorService = new DeploymentPortDetectorService(dockerService);
        eventStreamService = new DeploymentEventStreamService();
        encryptionService = new EncryptionService("0123456789abcdef0123456789abcdef");
        deploymentService = new DeploymentService(
                deploymentRepository,
                buildRepository,
                repositoryRepository,
                dockerService,
                portDetectorService,
                healthCheckService,
                eventStreamService,
                encryptionService,
                new ObjectMapper()
        );

        user = new User();
        user.setId(10L);

        repository = new Repository();
        repository.setId(20L);
        repository.setUser(user);
        repository.setFullName("kgopi122/ecommerce-app");

        pipeline = new Pipeline();
        pipeline.setId(30L);
        pipeline.setUser(user);
        pipeline.setRepository(repository);
        pipeline.setName("ecommerce-ci");
        pipeline.setDetectedTechnology("SPRING_BOOT");
        pipeline.setDockerfileContent("FROM eclipse-temurin:21-jre\nEXPOSE 8080\n");

        successBuild = new Build();
        successBuild.setId(40L);
        successBuild.setBuildNumber(5);
        successBuild.setUser(user);
        successBuild.setRepository(repository);
        successBuild.setPipeline(pipeline);
        successBuild.setBranch("main");
        successBuild.setStatus(BuildStatus.SUCCESS);
        successBuild.setImageTag("kgopi122-ecommerce-app:build-5");
        successBuild.setCompletedAt(Instant.now());
    }

    @Test
    void preflight_eligibleWhenBuildSuccessAndImageExists() {
        when(buildRepository.findByIdAndUserId(40L, 10L)).thenReturn(Optional.of(successBuild));
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.imageExists("kgopi122-ecommerce-app:build-5")).thenReturn(true);
        when(dockerService.inspectImage("kgopi122-ecommerce-app:build-5"))
                .thenReturn(DockerImageInspectResult.builder()
                        .id("sha256:abc")
                        .exposedPorts(List.of(8080))
                        .size(1024L)
                        .build());
        when(dockerService.isHostPortAvailable(8100)).thenReturn(true);

        DeploymentPreflightResponse resp = deploymentService.preflightDeployment(10L, 40L);

        assertTrue(resp.isEligibleForDeploy());
        assertTrue(resp.isImageExists());
        assertEquals(8080, resp.getDetectedContainerPort());
        assertEquals(8100, resp.getSuggestedHostPort());
        assertNull(resp.getIneligibilityReason());
    }

    @Test
    void preflight_rejectsWhenBuildNotSuccess() {
        successBuild.setStatus(BuildStatus.FAILED);
        when(buildRepository.findByIdAndUserId(40L, 10L)).thenReturn(Optional.of(successBuild));
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.imageExists("kgopi122-ecommerce-app:build-5")).thenReturn(true);
        when(dockerService.inspectImage("kgopi122-ecommerce-app:build-5"))
                .thenReturn(DockerImageInspectResult.builder().exposedPorts(List.of(8080)).build());

        DeploymentPreflightResponse resp = deploymentService.preflightDeployment(10L, 40L);

        assertFalse(resp.isEligibleForDeploy());
        assertTrue(resp.getIneligibilityReason().contains("FAILED"));
    }

    @Test
    void preflight_rejectsWhenImageMissingFromDaemon() {
        when(buildRepository.findByIdAndUserId(40L, 10L)).thenReturn(Optional.of(successBuild));
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.imageExists("kgopi122-ecommerce-app:build-5")).thenReturn(false);

        DeploymentPreflightResponse resp = deploymentService.preflightDeployment(10L, 40L);

        assertFalse(resp.isEligibleForDeploy());
        assertFalse(resp.isImageExists());
        assertTrue(resp.getIneligibilityReason().contains("does not exist"));
    }

    @Test
    void triggerLocalDeployment_rejectsReservedPlatformPort() {
        when(buildRepository.findByIdAndUserId(40L, 10L)).thenReturn(Optional.of(successBuild));
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.imageExists("kgopi122-ecommerce-app:build-5")).thenReturn(true);
        when(dockerService.inspectImage("kgopi122-ecommerce-app:build-5"))
                .thenReturn(DockerImageInspectResult.builder().exposedPorts(List.of(8080)).build());

        CreateDeploymentRequest req = CreateDeploymentRequest.builder()
                .buildId(40L)
                .hostPort(8081)
                .containerPort(8080)
                .build();

        assertThrows(IllegalArgumentException.class, () -> deploymentService.triggerLocalDeployment(10L, req));
    }

    @Test
    void triggerLocalDeployment_rejectsHostPortConflict() {
        when(buildRepository.findByIdAndUserId(40L, 10L)).thenReturn(Optional.of(successBuild));
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.imageExists("kgopi122-ecommerce-app:build-5")).thenReturn(true);
        when(dockerService.inspectImage("kgopi122-ecommerce-app:build-5"))
                .thenReturn(DockerImageInspectResult.builder().exposedPorts(List.of(8080)).build());
        when(dockerService.isHostPortAvailable(8200)).thenReturn(false);

        CreateDeploymentRequest req = CreateDeploymentRequest.builder()
                .buildId(40L)
                .hostPort(8200)
                .containerPort(8080)
                .build();

        assertThrows(ResourceConflictException.class, () -> deploymentService.triggerLocalDeployment(10L, req));
    }

    @Test
    void triggerLocalDeployment_replacesExistingContainerWhenFlagSet() {
        when(buildRepository.findByIdAndUserId(40L, 10L)).thenReturn(Optional.of(successBuild));
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.imageExists("kgopi122-ecommerce-app:build-5")).thenReturn(true);
        when(dockerService.inspectImage("kgopi122-ecommerce-app:build-5"))
                .thenReturn(DockerImageInspectResult.builder().exposedPorts(List.of(8080)).build());
        when(dockerService.isHostPortAvailable(8201)).thenReturn(true);
        when(deploymentRepository.existsByAllocatedPortAndStatusIn(eq(8201), anyCollection())).thenReturn(false);
        when(dockerService.findContainerIdByName("my-app")).thenReturn("old-cid");
        when(deploymentRepository.save(any(Deployment.class))).thenAnswer(inv -> {
            Deployment d = inv.getArgument(0);
            if (d.getId() == null) d.setId(99L);
            return d;
        });

        CreateDeploymentRequest req = CreateDeploymentRequest.builder()
                .buildId(40L)
                .containerName("my-app")
                .hostPort(8201)
                .containerPort(8080)
                .replaceExisting(true)
                .envVariables(Map.of("SPRING_PROFILES_ACTIVE", "local"))
                .build();

        Deployment saved = deploymentService.triggerLocalDeployment(10L, req);

        verify(dockerService).removeContainer("old-cid", true);
        assertEquals("http://localhost:8201", saved.getPreviewUrl());
        assertEquals(8201, saved.getAllocatedPort());
        assertNotNull(saved.getEnvVariablesEncrypted());
        assertFalse(saved.getEnvVariablesEncrypted().contains("local"));
    }

    @Test
    void executeContainerDeployment_transitionsToRunningAndHealthy() {
        Deployment dep = Deployment.builder()
                .id(77L)
                .build(successBuild)
                .user(user)
                .repository(repository)
                .environmentName("local")
                .containerName("ecommerce-b5")
                .previewSubdomain("ecommerce-b5-123")
                .previewUrl("http://localhost:8205")
                .allocatedPort(8205)
                .containerPort(8080)
                .restartPolicy("unless-stopped")
                .healthCheckPath("/actuator/health")
                .imageTag("kgopi122-ecommerce-app:build-5")
                .status(DeploymentStatus.VALIDATING)
                .build();

        when(deploymentRepository.findByIdAndUserId(77L, 10L)).thenReturn(Optional.of(dep));
        when(deploymentRepository.save(any(Deployment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(dockerService.imageExists("kgopi122-ecommerce-app:build-5")).thenReturn(true);
        when(dockerService.createAndStartContainer(any(DockerContainerConfig.class))).thenReturn("container-xyz-123");
        when(healthCheckService.verifyContainerAndEndpoint("container-xyz-123", 8205, "/actuator/health", 6, 2000L))
                .thenReturn(new DeploymentHealthCheckService.HealthCheckResult(true, DeploymentHealthStatus.HEALTHY, "HTTP 200"));
        when(dockerService.inspectContainer("container-xyz-123"))
                .thenReturn(DockerContainerInspectResult.builder().id("container-xyz-123").running(true).stateStatus("running").build());

        deploymentService.executeContainerDeployment(77L, 10L);

        assertEquals(DeploymentStatus.RUNNING, dep.getStatus());
        assertEquals(DeploymentHealthStatus.HEALTHY, dep.getHealthStatus());
        assertEquals("container-xyz-123", dep.getContainerId());
        assertNull(dep.getErrorMessage());

        ArgumentCaptor<DockerContainerConfig> captor = ArgumentCaptor.forClass(DockerContainerConfig.class);
        verify(dockerService).createAndStartContainer(captor.capture());
        assertEquals(8205, captor.getValue().getHostPort());
        assertEquals(8080, captor.getValue().getContainerPort());
    }

    @Test
    void executeContainerDeployment_marksFailedWhenContainerExits() {
        Deployment dep = Deployment.builder()
                .id(78L)
                .build(successBuild)
                .user(user)
                .repository(repository)
                .environmentName("local")
                .containerName("ecommerce-b5")
                .previewSubdomain("ecommerce-b5-456")
                .previewUrl("http://localhost:8206")
                .allocatedPort(8206)
                .containerPort(8080)
                .restartPolicy("no")
                .healthCheckPath("/")
                .imageTag("kgopi122-ecommerce-app:build-5")
                .status(DeploymentStatus.VALIDATING)
                .build();

        when(deploymentRepository.findByIdAndUserId(78L, 10L)).thenReturn(Optional.of(dep));
        when(deploymentRepository.save(any(Deployment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(dockerService.imageExists("kgopi122-ecommerce-app:build-5")).thenReturn(true);
        when(dockerService.createAndStartContainer(any())).thenReturn("c-fail");
        when(healthCheckService.verifyContainerAndEndpoint("c-fail", 8206, "/", 6, 2000L))
                .thenReturn(new DeploymentHealthCheckService.HealthCheckResult(false, DeploymentHealthStatus.UNHEALTHY, "exited 1"));
        when(dockerService.inspectContainer("c-fail"))
                .thenReturn(DockerContainerInspectResult.builder().id("c-fail").running(false).exitCode(1).stateStatus("exited").build());
        when(dockerService.getContainerLogs("c-fail", 50)).thenReturn("Error: port bind failed");

        deploymentService.executeContainerDeployment(78L, 10L);

        assertEquals(DeploymentStatus.FAILED, dep.getStatus());
        assertEquals(DeploymentHealthStatus.UNHEALTHY, dep.getHealthStatus());
        assertTrue(dep.getErrorMessage().contains("Container failed startup/health check"));
    }

    @Test
    void stopRestartAndTerminate_invokeDockerLifecycleAndRespectTenantIsolation() {
        Deployment dep = Deployment.builder()
                .id(88L)
                .build(successBuild)
                .user(user)
                .repository(repository)
                .containerId("cid-88")
                .status(DeploymentStatus.RUNNING)
                .build();

        when(deploymentRepository.findByIdAndUserId(88L, 10L)).thenReturn(Optional.of(dep));
        when(deploymentRepository.findByIdAndUserId(88L, 999L)).thenReturn(Optional.empty());
        when(deploymentRepository.save(any(Deployment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(dockerService.isConnected()).thenReturn(true);

        assertThrows(ResourceNotFoundException.class, () -> deploymentService.stopDeployment(999L, 88L));

        Deployment stopped = deploymentService.stopDeployment(10L, 88L);
        assertEquals(DeploymentStatus.STOPPED, stopped.getStatus());
        verify(dockerService).stopContainer("cid-88");

        Deployment restarted = deploymentService.restartDeployment(10L, 88L);
        assertEquals(DeploymentStatus.RUNNING, restarted.getStatus());
        verify(dockerService).restartContainer("cid-88");

        Deployment terminated = deploymentService.terminateDeployment(10L, 88L);
        assertEquals(DeploymentStatus.TERMINATED, terminated.getStatus());
        verify(dockerService).removeContainer("cid-88", true);
    }

    @Test
    void portDetector_fallsBackToComposeAndTechDefaults() {
        Pipeline nodePipe = new Pipeline();
        nodePipe.setDetectedTechnology("REACT");
        nodePipe.setComposeContent("services:\n  web:\n    ports:\n      - \"4000:3000\"\n");

        assertEquals(3000, portDetectorService.detectContainerPort(nodePipe, null));
    }
}
