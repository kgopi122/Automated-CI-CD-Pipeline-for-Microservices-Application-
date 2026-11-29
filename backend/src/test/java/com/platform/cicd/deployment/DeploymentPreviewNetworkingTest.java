package com.platform.cicd.deployment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.docker.DockerContainerInspectResult;
import com.platform.cicd.docker.DockerProperties;
import com.platform.cicd.docker.DockerService;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.repository.RepositoryRepository;
import com.platform.cicd.security.EncryptionService;
import com.platform.cicd.user.User;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DeploymentPreviewNetworkingTest {

    @Mock private DeploymentRepository deploymentRepository;
    @Mock private BuildRepository buildRepository;
    @Mock private RepositoryRepository repositoryRepository;
    @Mock private DockerService dockerService;

    private DeploymentHealthCheckService realHealthCheckService;
    private DeploymentService deploymentService;
    private DockerProperties dockerProperties;

    private User user;
    private Repository repo;
    private Build build;

    @BeforeEach
    void setUp() {
        realHealthCheckService = new DeploymentHealthCheckService(dockerService);
        dockerProperties = new DockerProperties();
        deploymentService = new DeploymentService(
                deploymentRepository,
                buildRepository,
                repositoryRepository,
                dockerService,
                new DeploymentPortDetectorService(dockerService),
                realHealthCheckService,
                new DeploymentEventStreamService(),
                new EncryptionService("0123456789abcdef0123456789abcdef"),
                new ObjectMapper()
        );
        ReflectionTestUtils.setField(deploymentService, "dockerProperties", dockerProperties);

        user = new User();
        user.setId(70L);
        repo = new Repository();
        repo.setId(117L);
        repo.setUser(user);
        repo.setFullName("kgopi122/deep-fake-detection-system");
        build = new Build();
        build.setId(347L);
        build.setBuildNumber(1);
        build.setUser(user);
        build.setRepository(repo);
        build.setStatus(BuildStatus.SUCCESS);
    }

    @Test
    void resolveReachableDockerHost_supportsLocalAndRemoteDaemons() {
        dockerProperties.setHost(null);
        assertEquals("localhost", deploymentService.resolveReachableDockerHost());

        dockerProperties.setHost("npipe:////./pipe/docker_engine");
        assertEquals("localhost", deploymentService.resolveReachableDockerHost());

        dockerProperties.setHost("tcp://192.168.1.50:2376");
        assertEquals("192.168.1.50", deploymentService.resolveReachableDockerHost());
    }

    @Test
    void verifyPreviewStatus_missingHostPortBindingMarksPreviewUnavailable() {
        Deployment dep = Deployment.builder()
                .id(1L).build(build).user(user).repository(repo)
                .containerId("cid-1").containerName("app-b1")
                .allocatedPort(8100).containerPort(80).healthCheckPath("/")
                .status(DeploymentStatus.RUNNING).healthStatus(DeploymentHealthStatus.HEALTHY)
                .build();

        when(deploymentRepository.findByIdAndUserId(1L, 70L)).thenReturn(Optional.of(dep));
        when(deploymentRepository.save(any(Deployment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.inspectContainer("cid-1")).thenReturn(
                DockerContainerInspectResult.builder()
                        .id("cid-1").running(true).restarting(false).stateStatus("running")
                        .portBindings(Map.of("80/tcp", 9999)) // mismatched published port
                        .build()
        );

        PreviewStatusResponse resp = deploymentService.verifyPreviewStatus(70L, 1L);

        assertFalse(resp.isHostPortPublished());
        assertFalse(resp.isExternalHttpReachable());
        assertFalse(resp.isPreviewAvailable());
        assertNull(resp.getPreviewUrl());
        assertTrue(resp.getDiagnosticMessage().contains("not published"));
    }

    @Test
    void verifyPreviewStatus_containerRunningButHttpNotListeningIsUnreachable() {
        Deployment dep = Deployment.builder()
                .id(2L).build(build).user(user).repository(repo)
                .containerId("cid-2").containerName("app-b2")
                .allocatedPort(59123).containerPort(80).healthCheckPath("/")
                .status(DeploymentStatus.RUNNING).healthStatus(DeploymentHealthStatus.UNKNOWN)
                .build();

        when(deploymentRepository.findByIdAndUserId(2L, 70L)).thenReturn(Optional.of(dep));
        when(deploymentRepository.save(any(Deployment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.inspectContainer("cid-2")).thenReturn(
                DockerContainerInspectResult.builder()
                        .id("cid-2").running(true).restarting(false).stateStatus("running")
                        .portBindings(Map.of("80/tcp", 59123))
                        .build()
        );

        PreviewStatusResponse resp = deploymentService.verifyPreviewStatus(70L, 2L);

        assertTrue(resp.isHostPortPublished());
        assertFalse(resp.isExternalHttpReachable());
        assertFalse(resp.isPreviewAvailable());
        assertEquals(DeploymentHealthStatus.UNHEALTHY, resp.getInternalHealth());
    }

    @Test
    void verifyPreviewStatus_restartingContainerMarksFailedAndSurfacesNginxLogs() {
        Deployment dep = Deployment.builder()
                .id(3L).build(build).user(user).repository(repo)
                .containerId("cid-3").containerName("deep-fake-detection-system-ci-b1")
                .allocatedPort(8100).containerPort(80).healthCheckPath("/")
                .status(DeploymentStatus.RUNNING).healthStatus(DeploymentHealthStatus.HEALTHY)
                .build();

        when(deploymentRepository.findByIdAndUserId(3L, 70L)).thenReturn(Optional.of(dep));
        when(deploymentRepository.save(any(Deployment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.inspectContainer("cid-3")).thenReturn(
                DockerContainerInspectResult.builder()
                        .id("cid-3").running(true).restarting(true).stateStatus("restarting")
                        .build()
        );
        when(dockerService.getContainerLogs("cid-3", 20))
                .thenReturn("nginx: [emerg] host not found in upstream \"springboot-backend\"");

        PreviewStatusResponse resp = deploymentService.verifyPreviewStatus(70L, 3L);

        assertFalse(resp.isPreviewAvailable());
        assertNull(resp.getPreviewUrl());
        assertEquals(DeploymentStatus.FAILED, dep.getStatus());
        assertTrue(resp.getDiagnosticMessage().contains("crash-looping/restarting"));
        assertTrue(resp.getDiagnosticMessage().contains("springboot-backend"));
    }

    @Test
    void verifyPreviewStatus_liveHttpServerReturnsPreviewAvailableAndSpaRoute() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/", exchange -> {
            byte[] body = "<html><body>OK</body></html>".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        try {
            Deployment dep = Deployment.builder()
                    .id(4L).build(build).user(user).repository(repo)
                    .containerId("cid-4").containerName("app-b4")
                    .allocatedPort(port).containerPort(80).healthCheckPath("/")
                    .status(DeploymentStatus.RUNNING).healthStatus(DeploymentHealthStatus.UNKNOWN)
                    .build();

            when(deploymentRepository.findByIdAndUserId(4L, 70L)).thenReturn(Optional.of(dep));
            when(deploymentRepository.save(any(Deployment.class))).thenAnswer(inv -> inv.getArgument(0));
            when(dockerService.isConnected()).thenReturn(true);
            when(dockerService.inspectContainer("cid-4")).thenReturn(
                    DockerContainerInspectResult.builder()
                            .id("cid-4").running(true).restarting(false).stateStatus("running")
                            .portBindings(Map.of("80/tcp", port))
                            .build()
            );

            PreviewStatusResponse resp = deploymentService.verifyPreviewStatus(70L, 4L);

            assertTrue(resp.isHostPortPublished());
            assertTrue(resp.isExternalHttpReachable());
            assertTrue(resp.isPreviewAvailable());
            assertEquals("http://localhost:" + port, resp.getPreviewUrl());
            assertEquals(DeploymentHealthStatus.HEALTHY, resp.getInternalHealth());
        } finally {
            server.stop(0);
        }
    }
}
