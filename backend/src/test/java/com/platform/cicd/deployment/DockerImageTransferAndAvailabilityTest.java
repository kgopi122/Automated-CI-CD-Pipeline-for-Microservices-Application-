package com.platform.cicd.deployment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectImageCmd;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.command.SaveImageCmd;
import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStage;
import com.platform.cicd.build.BuildStageRepository;
import com.platform.cicd.build.BuildStageStatus;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.docker.DockerContainerInspectResult;
import com.platform.cicd.docker.DockerException;
import com.platform.cicd.docker.DockerImageInspectResult;
import com.platform.cicd.docker.DockerImageTransferService;
import com.platform.cicd.docker.DockerProperties;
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

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DockerImageTransferAndAvailabilityTest {

    @Mock private DeploymentRepository deploymentRepository;
    @Mock private BuildRepository buildRepository;
    @Mock private RepositoryRepository repositoryRepository;
    @Mock private DockerService dockerService;
    @Mock private DeploymentHealthCheckService healthCheckService;
    @Mock private DockerImageTransferService imageTransferService;
    @Mock private BuildStageRepository buildStageRepository;

    private DeploymentService deploymentService;
    private User user;
    private Repository repository;
    private Pipeline pipeline;
    private Build build;

    @BeforeEach
    void setUp() {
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
        ReflectionTestUtils.setField(deploymentService, "imageTransferService", imageTransferService);
        ReflectionTestUtils.setField(deploymentService, "buildStageRepository", buildStageRepository);

        user = new User();
        user.setId(1L);

        repository = new Repository();
        repository.setId(2L);
        repository.setUser(user);
        repository.setFullName("kgopi122/deep-fake-detection-system");

        pipeline = new Pipeline();
        pipeline.setId(3L);
        pipeline.setUser(user);
        pipeline.setRepository(repository);
        pipeline.setName("deep-fake-ci");
        pipeline.setDockerImageName("kgopi122/deep-fake-detection-system");
        pipeline.setDockerImageTag("latest");

        build = new Build();
        build.setId(4L);
        build.setBuildNumber(12);
        build.setUser(user);
        build.setRepository(repository);
        build.setPipeline(pipeline);
        build.setBranch("main");
        build.setStatus(BuildStatus.SUCCESS);
        build.setImageTag("kgopi122/deep-fake-detection-system:latest");
        build.setCompletedAt(Instant.now());
    }

    @Test
    void scenario1_imageMissingFromBothDaemons() {
        when(buildRepository.findByIdAndUserId(4L, 1L)).thenReturn(Optional.of(build));
        when(buildStageRepository.findByBuildIdOrderByStageOrderAsc(4L)).thenReturn(List.of(
                BuildStage.builder().stageName("Docker Image Build").status(BuildStageStatus.SUCCESS).build()
        ));
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.imageExists("kgopi122/deep-fake-detection-system:latest")).thenReturn(false);
        when(imageTransferService.isJenkinsDindConfigured()).thenReturn(true);
        when(imageTransferService.imageExistsInJenkinsDind("kgopi122/deep-fake-detection-system:latest")).thenReturn(false);
        when(dockerService.isHostPortAvailable(8100)).thenReturn(true);

        DeploymentPreflightResponse resp = deploymentService.preflightDeployment(1L, 4L);

        assertFalse(resp.isEligibleForDeploy());
        assertEquals("IMAGE_NOT_BUILT", resp.getImageAvailabilityState());
        assertTrue(resp.getIneligibilityReason().contains("does not exist"));
    }

    @Test
    void scenario2_imagePresentOnlyInJenkinsDind() {
        when(buildRepository.findByIdAndUserId(4L, 1L)).thenReturn(Optional.of(build));
        when(buildStageRepository.findByBuildIdOrderByStageOrderAsc(4L)).thenReturn(List.of(
                BuildStage.builder().stageName("Docker Image Build").status(BuildStageStatus.SUCCESS).build()
        ));
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.imageExists("kgopi122/deep-fake-detection-system:latest")).thenReturn(false);
        when(imageTransferService.isJenkinsDindConfigured()).thenReturn(true);
        when(imageTransferService.imageExistsInJenkinsDind("kgopi122/deep-fake-detection-system:latest")).thenReturn(true);
        when(imageTransferService.inspectImageInJenkinsDind("kgopi122/deep-fake-detection-system:latest"))
                .thenReturn(DockerImageInspectResult.builder().id("sha256:dind123").exposedPorts(List.of(8000)).build());
        when(dockerService.isHostPortAvailable(8000)).thenReturn(true);

        DeploymentPreflightResponse resp = deploymentService.preflightDeployment(1L, 4L);

        assertTrue(resp.isEligibleForDeploy());
        assertTrue(resp.isTransferRequired());
        assertEquals("IMAGE_IN_JENDIND_ONLY", resp.getImageAvailabilityState());
        assertEquals(8000, resp.getDetectedContainerPort());
    }

    @Test
    void scenario3_imagePresentOnlyInLocalDocker() {
        when(buildRepository.findByIdAndUserId(4L, 1L)).thenReturn(Optional.of(build));
        when(buildStageRepository.findByBuildIdOrderByStageOrderAsc(4L)).thenReturn(List.of());
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.imageExists("kgopi122/deep-fake-detection-system:latest")).thenReturn(true);
        when(dockerService.inspectImage("kgopi122/deep-fake-detection-system:latest"))
                .thenReturn(DockerImageInspectResult.builder().id("sha256:local123").repoDigests(List.of("sha256:digest1")).exposedPorts(List.of(5000)).build());
        when(dockerService.isHostPortAvailable(5000)).thenReturn(true);

        DeploymentPreflightResponse resp = deploymentService.preflightDeployment(1L, 4L);

        assertTrue(resp.isEligibleForDeploy());
        assertFalse(resp.isTransferRequired());
        assertEquals("IMAGE_AVAILABLE_LOCAL", resp.getImageAvailabilityState());
        assertEquals("sha256:digest1", resp.getImageDigest());
    }

    @Test
    void scenario4_successfulImageTransferViaSaveAndLoad() {
        DockerProperties props = new DockerProperties();
        props.setJenkinsHost("tcp://jenkins-dind:2376");
        props.setJenkinsTlsVerify(true);

        DockerClient dindClient = mock(DockerClient.class);
        InspectImageCmd inspectCmd = mock(InspectImageCmd.class);
        InspectImageResponse inspectResp = mock(InspectImageResponse.class);
        when(inspectResp.getId()).thenReturn("sha256:abc999");
        when(dindClient.inspectImageCmd("app:v1")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspectResp);

        SaveImageCmd saveCmd = mock(SaveImageCmd.class);
        when(dindClient.saveImageCmd("app:v1")).thenReturn(saveCmd);
        when(saveCmd.exec()).thenReturn(new ByteArrayInputStream(new byte[]{1, 2, 3}));

        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.imageExists("app:v1")).thenReturn(true);
        when(dockerService.inspectImage("app:v1"))
                .thenReturn(DockerImageInspectResult.builder().id("sha256:abc999").build());

        DockerImageTransferService transferService = new DockerImageTransferService(dockerService, props, dindClient);
        DockerImageTransferService.TransferResult result = transferService.transferImageToLocal("app:v1");

        assertTrue(result.isTransferred());
        assertTrue(result.isDigestMatched());
        verify(dockerService).loadImageStream(any(InputStream.class));
    }

    @Test
    void scenario5_failedImageTransferThrowsWhenDigestMismatches() {
        DockerProperties props = new DockerProperties();
        props.setJenkinsHost("tcp://jenkins-dind:2376");

        DockerClient dindClient = mock(DockerClient.class);
        InspectImageCmd inspectCmd = mock(InspectImageCmd.class);
        InspectImageResponse inspectResp = mock(InspectImageResponse.class);
        when(inspectResp.getId()).thenReturn("sha256:expected");
        when(dindClient.inspectImageCmd("app:v1")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspectResp);

        SaveImageCmd saveCmd = mock(SaveImageCmd.class);
        when(dindClient.saveImageCmd("app:v1")).thenReturn(saveCmd);
        when(saveCmd.exec()).thenReturn(new ByteArrayInputStream(new byte[]{1}));

        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.imageExists("app:v1")).thenReturn(true);
        when(dockerService.inspectImage("app:v1"))
                .thenReturn(DockerImageInspectResult.builder().id("sha256:different").build());

        DockerImageTransferService transferService = new DockerImageTransferService(dockerService, props, dindClient);
        assertThrows(DockerException.class, () -> transferService.transferImageToLocal("app:v1"));
    }

    @Test
    void scenario6_incorrectImageTagNeverAssumesLatest() {
        build.setImageTag("kgopi122/deep-fake-detection-system:build-12");
        when(buildRepository.findByIdAndUserId(4L, 1L)).thenReturn(Optional.of(build));
        when(buildStageRepository.findByBuildIdOrderByStageOrderAsc(4L)).thenReturn(List.of());
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.imageExists("kgopi122/deep-fake-detection-system:build-12")).thenReturn(false);
        when(dockerService.isHostPortAvailable(8100)).thenReturn(true);

        DeploymentPreflightResponse resp = deploymentService.preflightDeployment(1L, 4L);

        assertEquals("kgopi122/deep-fake-detection-system:build-12", resp.getImageTag());
        assertFalse(resp.isEligibleForDeploy());
        verify(dockerService, never()).imageExists("kgopi122/deep-fake-detection-system:latest");
    }

    @Test
    void scenario7_dockerDaemonUnavailable() {
        when(buildRepository.findByIdAndUserId(4L, 1L)).thenReturn(Optional.of(build));
        when(buildStageRepository.findByBuildIdOrderByStageOrderAsc(4L)).thenReturn(List.of());
        when(dockerService.isConnected()).thenReturn(false);
        when(dockerService.isHostPortAvailable(8100)).thenReturn(true);

        DeploymentPreflightResponse resp = deploymentService.preflightDeployment(1L, 4L);

        assertFalse(resp.isEligibleForDeploy());
        assertEquals("DOCKER_UNAVAILABLE", resp.getImageAvailabilityState());
    }

    @Test
    void scenario8_portConflictRejected() {
        when(buildRepository.findByIdAndUserId(4L, 1L)).thenReturn(Optional.of(build));
        when(buildStageRepository.findByBuildIdOrderByStageOrderAsc(4L)).thenReturn(List.of());
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.imageExists("kgopi122/deep-fake-detection-system:latest")).thenReturn(true);
        when(dockerService.inspectImage("kgopi122/deep-fake-detection-system:latest"))
                .thenReturn(DockerImageInspectResult.builder().exposedPorts(List.of(8000)).build());
        when(dockerService.isHostPortAvailable(8250)).thenReturn(false);

        CreateDeploymentRequest req = CreateDeploymentRequest.builder()
                .buildId(4L)
                .hostPort(8250)
                .containerPort(8000)
                .build();

        assertThrows(ResourceConflictException.class, () -> deploymentService.triggerLocalDeployment(1L, req));
    }

    @Test
    void scenario9_successfulContainerStartupAfterTransfer() {
        Deployment dep = Deployment.builder()
                .id(55L)
                .build(build)
                .user(user)
                .repository(repository)
                .containerName("deepfake-b12")
                .previewSubdomain("deepfake-b12-1")
                .previewUrl("http://localhost:8255")
                .allocatedPort(8255)
                .containerPort(8000)
                .restartPolicy("unless-stopped")
                .healthCheckPath("/")
                .imageTag("kgopi122/deep-fake-detection-system:latest")
                .status(DeploymentStatus.VALIDATING)
                .build();

        when(deploymentRepository.findByIdAndUserId(55L, 1L)).thenReturn(Optional.of(dep));
        when(deploymentRepository.save(any(Deployment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(dockerService.imageExists("kgopi122/deep-fake-detection-system:latest")).thenReturn(false);
        when(imageTransferService.imageExistsInJenkinsDind("kgopi122/deep-fake-detection-system:latest")).thenReturn(true);
        when(imageTransferService.transferImageToLocal("kgopi122/deep-fake-detection-system:latest"))
                .thenReturn(DockerImageTransferService.TransferResult.builder().transferred(true).digestMatched(true).message("Transferred").build());
        when(dockerService.createAndStartContainer(any())).thenReturn("cid-55");
        when(healthCheckService.verifyContainerAndEndpoint("cid-55", 8255, "/", 6, 2000L))
                .thenReturn(new DeploymentHealthCheckService.HealthCheckResult(true, DeploymentHealthStatus.HEALTHY, "HTTP 200"));
        when(dockerService.inspectContainer("cid-55"))
                .thenReturn(DockerContainerInspectResult.builder().id("cid-55").running(true).stateStatus("running").build());

        deploymentService.executeContainerDeployment(55L, 1L);

        assertEquals(DeploymentStatus.RUNNING, dep.getStatus());
        assertEquals(DeploymentHealthStatus.HEALTHY, dep.getHealthStatus());
        verify(imageTransferService).transferImageToLocal("kgopi122/deep-fake-detection-system:latest");
    }

    @Test
    void scenario10_unhealthyContainerMarkedFailed() {
        Deployment dep = Deployment.builder()
                .id(56L)
                .build(build)
                .user(user)
                .repository(repository)
                .containerName("deepfake-b12")
                .previewSubdomain("deepfake-b12-2")
                .previewUrl("http://localhost:8256")
                .allocatedPort(8256)
                .containerPort(8000)
                .restartPolicy("no")
                .healthCheckPath("/health")
                .imageTag("kgopi122/deep-fake-detection-system:latest")
                .status(DeploymentStatus.VALIDATING)
                .build();

        when(deploymentRepository.findByIdAndUserId(56L, 1L)).thenReturn(Optional.of(dep));
        when(deploymentRepository.save(any(Deployment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(dockerService.imageExists("kgopi122/deep-fake-detection-system:latest")).thenReturn(true);
        when(dockerService.createAndStartContainer(any())).thenReturn("cid-56");
        when(healthCheckService.verifyContainerAndEndpoint("cid-56", 8256, "/health", 6, 2000L))
                .thenReturn(new DeploymentHealthCheckService.HealthCheckResult(false, DeploymentHealthStatus.UNHEALTHY, "exit 137"));
        when(dockerService.inspectContainer("cid-56"))
                .thenReturn(DockerContainerInspectResult.builder().id("cid-56").running(false).exitCode(137).stateStatus("exited").build());
        when(dockerService.getContainerLogs("cid-56", 50)).thenReturn("OOMKilled");

        deploymentService.executeContainerDeployment(56L, 1L);

        assertEquals(DeploymentStatus.FAILED, dep.getStatus());
        assertEquals(DeploymentHealthStatus.UNHEALTHY, dep.getHealthStatus());
        assertTrue(dep.getErrorMessage().contains("OOMKilled"));
    }

    @Test
    void scenario11_multiServiceBuildExtractsActualServiceImagesInsteadOfBlindLatest() {
        build.setImageTag(null);
        pipeline.setJenkinsfileContent("""
                pipeline {
                  agent any
                  stages {
                    stage('Docker Build') {
                      steps {
                        bat 'docker build -f veritrue-backend/Dockerfile -t kgopi122/deep-fake-detection-system-veritrue-backend:latest veritrue-backend'
                        bat 'docker build -f frontend/Dockerfile -t kgopi122/deep-fake-detection-system-frontend:latest frontend'
                      }
                    }
                  }
                }
                """);
        when(buildRepository.findByIdAndUserId(4L, 1L)).thenReturn(Optional.of(build));
        when(buildStageRepository.findByBuildIdOrderByStageOrderAsc(4L)).thenReturn(List.of(
                BuildStage.builder().stageName("Docker Build").status(BuildStageStatus.SUCCESS).build()
        ));
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.imageExists("kgopi122/deep-fake-detection-system-veritrue-backend:latest")).thenReturn(true);
        when(dockerService.inspectImage("kgopi122/deep-fake-detection-system-veritrue-backend:latest"))
                .thenReturn(DockerImageInspectResult.builder().id("sha256:3747eb").exposedPorts(List.of(8000)).build());
        when(dockerService.imageExists("kgopi122/deep-fake-detection-system-frontend:latest")).thenReturn(true);
        when(dockerService.inspectImage("kgopi122/deep-fake-detection-system-frontend:latest"))
                .thenReturn(DockerImageInspectResult.builder().id("sha256:c97314").exposedPorts(List.of(80)).build());
        when(dockerService.isHostPortAvailable(8000)).thenReturn(true);

        DeploymentPreflightResponse resp = deploymentService.preflightDeployment(1L, 4L);

        assertTrue(resp.isEligibleForDeploy());
        assertEquals("kgopi122/deep-fake-detection-system-veritrue-backend:latest", resp.getImageTag());
        assertEquals(2, resp.getAvailableImages().size());
        verify(dockerService, never()).imageExists("kgopi122/deep-fake-detection-system:latest");
    }

    @Test
    void scenario12_skippedOrFailedDockerBuildStageBlocksDeployment() {
        build.setImageTag(null);
        when(buildRepository.findByIdAndUserId(4L, 1L)).thenReturn(Optional.of(build));
        when(buildStageRepository.findByBuildIdOrderByStageOrderAsc(4L)).thenReturn(List.of(
                BuildStage.builder().stageName("Docker Build").status(BuildStageStatus.SKIPPED).build()
        ));
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.isHostPortAvailable(8100)).thenReturn(true);

        DeploymentPreflightResponse resp = deploymentService.preflightDeployment(1L, 4L);

        assertFalse(resp.isEligibleForDeploy());
        assertFalse(resp.isDockerBuildStageSucceeded());
        assertEquals("IMAGE_NOT_BUILT", resp.getImageAvailabilityState());
    }
}
