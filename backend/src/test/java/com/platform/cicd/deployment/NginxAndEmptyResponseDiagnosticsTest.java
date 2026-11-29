package com.platform.cicd.deployment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.docker.DockerContainerInspectResult;
import com.platform.cicd.docker.DockerProperties;
import com.platform.cicd.docker.DockerService;
import com.platform.cicd.pipeline.Pipeline;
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

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class NginxAndEmptyResponseDiagnosticsTest {

    @Mock private DeploymentRepository deploymentRepository;
    @Mock private BuildRepository buildRepository;
    @Mock private RepositoryRepository repositoryRepository;
    @Mock private DockerService dockerService;

    private DeploymentHealthCheckService healthCheckService;
    private DeploymentNetworkResolverService networkResolverService;
    private DeploymentService deploymentService;

    private User user;
    private Repository repo;
    private Pipeline pipeline;
    private Build build;

    @BeforeEach
    void setUp() {
        healthCheckService = new DeploymentHealthCheckService(dockerService);
        networkResolverService = new DeploymentNetworkResolverService(dockerService);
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
        ReflectionTestUtils.setField(deploymentService, "dockerProperties", new DockerProperties());
        ReflectionTestUtils.setField(deploymentService, "networkResolverService", networkResolverService);

        user = new User();
        user.setId(70L);
        repo = new Repository();
        repo.setId(117L);
        repo.setUser(user);
        repo.setFullName("kgopi122/deep-fake-detection-system");
        pipeline = new Pipeline();
        pipeline.setId(10L);
        pipeline.setUser(user);
        pipeline.setRepository(repo);
        pipeline.setName("deep-fake-detection-system-ci");
        pipeline.setDetectedTechnology("NODE_REACT");
        build = new Build();
        build.setId(347L);
        build.setBuildNumber(1);
        build.setUser(user);
        build.setRepository(repo);
        build.setPipeline(pipeline);
        build.setStatus(BuildStatus.SUCCESS);
    }

    private Deployment sampleDeployment(Long id, int port) {
        return Deployment.builder()
                .id(id).build(build).user(user).repository(repo)
                .containerId("cid-" + id).containerName("deep-fake-detection-system-ci-b1")
                .allocatedPort(port).containerPort(80).healthCheckPath("/")
                .status(DeploymentStatus.RUNNING).healthStatus(DeploymentHealthStatus.UNKNOWN)
                .build();
    }

    @Test
    void test1_nginxConfigSyntaxFailureReportedAsConfigError() {
        Deployment dep = sampleDeployment(1L, 8100);
        when(deploymentRepository.findByIdAndUserId(1L, 70L)).thenReturn(Optional.of(dep));
        when(deploymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.inspectContainer("cid-1")).thenReturn(
                DockerContainerInspectResult.builder()
                        .id("cid-1").running(false).restarting(false).exitCode(1).restartCount(0).stateStatus("exited")
                        .build());
        when(dockerService.getContainerLogs("cid-1", 20))
                .thenReturn("nginx: [emerg] unexpected \"}\" in /etc/nginx/conf.d/default.conf:10");

        PreviewStatusResponse resp = deploymentService.verifyPreviewStatus(70L, 1L);

        assertEquals("CONFIG_ERROR", resp.getNginxStatus());
        assertEquals(1, resp.getExitCode());
        assertFalse(resp.isPreviewAvailable());
    }

    @Test
    void test2_nginxProcessCrashLoopReportedWithRestartCount() {
        Deployment dep = sampleDeployment(2L, 8100);
        when(deploymentRepository.findByIdAndUserId(2L, 70L)).thenReturn(Optional.of(dep));
        when(deploymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.inspectContainer("cid-2")).thenReturn(
                DockerContainerInspectResult.builder()
                        .id("cid-2").running(true).restarting(true).exitCode(1).restartCount(10).stateStatus("restarting")
                        .build());
        when(dockerService.getContainerLogs("cid-2", 20))
                .thenReturn("nginx: [emerg] host not found in upstream \"springboot-backend\"");

        PreviewStatusResponse resp = deploymentService.verifyPreviewStatus(70L, 2L);

        assertEquals("CONFIG_ERROR", resp.getNginxStatus());
        assertEquals(10, resp.getRestartCount());
        assertEquals(1, resp.getExitCode());
        assertFalse(resp.isPreviewAvailable());
    }

    @Test
    void test3_nginxListeningOnWrongPortFailsHttpCheck() {
        Deployment dep = sampleDeployment(3L, 59124);
        when(deploymentRepository.findByIdAndUserId(3L, 70L)).thenReturn(Optional.of(dep));
        when(deploymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.inspectContainer("cid-3")).thenReturn(
                DockerContainerInspectResult.builder()
                        .id("cid-3").running(true).restarting(false).stateStatus("running")
                        .portBindings(Map.of("80/tcp", 59124)).build());

        PreviewStatusResponse resp = deploymentService.verifyPreviewStatus(70L, 3L);

        assertFalse(resp.isExternalHttpReachable());
        assertFalse(resp.isPreviewAvailable());
    }

    @Test
    void test4_incorrectDockerPortMappingDetected() {
        Deployment dep = sampleDeployment(4L, 8100);
        when(deploymentRepository.findByIdAndUserId(4L, 70L)).thenReturn(Optional.of(dep));
        when(deploymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.inspectContainer("cid-4")).thenReturn(
                DockerContainerInspectResult.builder()
                        .id("cid-4").running(true).restarting(false).stateStatus("running")
                        .portBindings(Map.of("80/tcp", 9090)).build());

        PreviewStatusResponse resp = deploymentService.verifyPreviewStatus(70L, 4L);

        assertFalse(resp.isHostPortPublished());
        assertFalse(resp.isPreviewAvailable());
        assertNull(resp.getPreviewUrl());
    }

    @Test
    void test5_missingFrontendStaticFilesReturns404Or500Not200() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/", ex -> {
            ex.sendResponseHeaders(500, -1);
            ex.close();
        });
        server.start();
        try {
            Deployment dep = sampleDeployment(5L, port);
            when(deploymentRepository.findByIdAndUserId(5L, 70L)).thenReturn(Optional.of(dep));
            when(deploymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(dockerService.isConnected()).thenReturn(true);
            when(dockerService.inspectContainer("cid-5")).thenReturn(
                    DockerContainerInspectResult.builder()
                            .id("cid-5").running(true).restarting(false).stateStatus("running")
                            .portBindings(Map.of("80/tcp", port)).build());

            PreviewStatusResponse resp = deploymentService.verifyPreviewStatus(70L, 5L);

            assertFalse(resp.isExternalHttpReachable());
            assertFalse(resp.isPreviewAvailable());
            assertEquals(500, resp.getHttpStatusCode());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void test6_backendDnsFailureExtractedFromLogs() {
        String logs = "2026/11/27 15:19:56 [emerg] 1#1: host not found in upstream \"springboot-backend\" in /etc/nginx/conf.d/default.conf:13";
        assertEquals("springboot-backend", DeploymentNetworkResolverService.extractUpstreamHostNotFound(logs));
    }

    @Test
    void test7_frontendOnlyDoesNotBlockOnOptionalBackend() {
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.findNetworkForRunningService(anyString())).thenReturn(null);

        DeploymentNetworkResolverService.NetworkResolution res =
                networkResolverService.resolve(pipeline, "my-spa-frontend:latest");

        assertEquals("FRONTEND_ONLY", res.getArchitectureType());
        assertTrue(res.getMissingUpstreamServices().isEmpty());
    }

    @Test
    void test8_tcpReachableButEmptyHttpResponseMarkedUnhealthy() throws Exception {
        // Simulate Docker Desktop vpnkit accepting TCP and immediately closing without sending HTTP bytes
        try (ServerSocket ss = new ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            int port = ss.getLocalPort();
            Thread acceptor = new Thread(() -> {
                try (Socket client = ss.accept()) {
                    // Close immediately without writing HTTP headers
                } catch (IOException ignored) {
                }
            });
            acceptor.setDaemon(true);
            acceptor.start();

            when(dockerService.inspectContainer("cid-8")).thenReturn(
                    DockerContainerInspectResult.builder()
                            .id("cid-8").running(true).restarting(false).stateStatus("running")
                            .portBindings(Map.of("80/tcp", port)).build());

            DeploymentHealthCheckService.HealthCheckResult res =
                    healthCheckService.verifyContainerAndEndpoint("cid-8", "127.0.0.1", port, "/", 1, 0L);

            assertFalse(res.isHealthy());
            assertFalse(res.isHttpReachable());
            assertTrue(res.getDetail().contains("empty/invalid HTTP response") || res.getDetail().contains("unreachable"));
        }
    }

    @Test
    void test9_and_test10_validHttp200ReturnsPreviewAvailable() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        server.createContext("/", ex -> {
            byte[] body = "<!doctype html><html><body>DeepFake App</body></html>".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        try {
            Deployment dep = sampleDeployment(9L, port);
            when(deploymentRepository.findByIdAndUserId(9L, 70L)).thenReturn(Optional.of(dep));
            when(deploymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
            when(dockerService.isConnected()).thenReturn(true);
            when(dockerService.inspectContainer("cid-9")).thenReturn(
                    DockerContainerInspectResult.builder()
                            .id("cid-9").running(true).restarting(false).restartCount(0).exitCode(0).stateStatus("running")
                            .portBindings(Map.of("80/tcp", port)).build());

            PreviewStatusResponse resp = deploymentService.verifyPreviewStatus(70L, 9L);

            assertTrue(resp.isTcpReachable());
            assertTrue(resp.isExternalHttpReachable());
            assertTrue(resp.isPreviewAvailable());
            assertEquals(200, resp.getHttpStatusCode());
            assertEquals("RUNNING", resp.getNginxStatus());
            assertEquals("http://localhost:" + port, resp.getPreviewUrl());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void test11_restartDeploymentConnectsContainerToResolvedUpstreamNetwork() {
        Deployment dep = sampleDeployment(11L, 8100);
        dep.setImageTag("kgopi122/deep-fake-detection-system-frontend:latest");
        when(deploymentRepository.findByIdAndUserId(11L, 70L)).thenReturn(Optional.of(dep));
        when(deploymentRepository.save(any())).thenAnswer(inv -> inv.getArgument(0));
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.findNetworkForRunningService("springboot-backend"))
                .thenReturn("veritrue_veritrue-network");

        Deployment restarted = deploymentService.restartDeployment(70L, 11L);

        assertEquals(DeploymentStatus.RUNNING, restarted.getStatus());
        verify(dockerService).connectContainerToNetwork("cid-11", "veritrue_veritrue-network");
        verify(dockerService).restartContainer("cid-11");
    }
}
