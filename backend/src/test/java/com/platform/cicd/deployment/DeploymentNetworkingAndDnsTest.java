package com.platform.cicd.deployment;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.docker.DockerContainerConfig;
import com.platform.cicd.docker.DockerContainerInspectResult;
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
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class DeploymentNetworkingAndDnsTest {

    @Mock private DeploymentRepository deploymentRepository;
    @Mock private BuildRepository buildRepository;
    @Mock private RepositoryRepository repositoryRepository;
    @Mock private DockerService dockerService;
    @Mock private DeploymentHealthCheckService healthCheckService;

    private DeploymentNetworkResolverService resolverService;
    private DeploymentService deploymentService;
    private User user;
    private Repository repo;
    private Pipeline pipeline;
    private Build build;

    private static final String FULL_STACK_COMPOSE = """
            services:
              springboot-backend:
                container_name: springboot-backend
                ports:
                  - "8000:8000"
              frontend:
                container_name: veritrue-frontend
                ports:
                  - "80:80"
                depends_on:
                  - springboot-backend
            networks:
              veritrue-network:
                driver: bridge
            """;

    @BeforeEach
    void setUp() {
        resolverService = new DeploymentNetworkResolverService(dockerService);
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
        ReflectionTestUtils.setField(deploymentService, "networkResolverService", resolverService);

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
        pipeline.setComposeContent(FULL_STACK_COMPOSE);

        build = new Build();
        build.setId(347L);
        build.setBuildNumber(1);
        build.setUser(user);
        build.setRepository(repo);
        build.setPipeline(pipeline);
        build.setStatus(BuildStatus.SUCCESS);
        build.setImageTag("kgopi122/deep-fake-detection-system-frontend:latest");
    }

    @Test
    void test1_frontendOnlyDoesNotRequireSpringBootBackend() {
        Pipeline feOnly = new Pipeline();
        feOnly.setDetectedTechnology("NODE_REACT");
        feOnly.setComposeContent("services:\n  web:\n    ports:\n      - \"80:80\"\n");

        DeploymentNetworkResolverService.NetworkResolution res =
                resolverService.resolve(feOnly, "my-spa-frontend:latest");

        assertEquals("FRONTEND_ONLY", res.getArchitectureType());
        assertTrue(res.getRequiredUpstreamServices().isEmpty());
        assertTrue(res.getMissingUpstreamServices().isEmpty());
    }

    @Test
    void test2_fullStackAttachesFrontendToLiveBackendNetwork() {
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.findNetworkForRunningService("springboot-backend"))
                .thenReturn("veritrue_veritrue-network");

        DeploymentNetworkResolverService.NetworkResolution res =
                resolverService.resolve(pipeline, "kgopi122/deep-fake-detection-system-frontend:latest");

        assertEquals("FULL_STACK", res.getArchitectureType());
        assertEquals("veritrue_veritrue-network", res.getTargetNetwork());
        assertTrue(res.getServiceAliases().contains("frontend"));
        assertTrue(res.getMissingUpstreamServices().isEmpty());
    }

    @Test
    void test3_backendContainerMissingReportedInMissingUpstreams() {
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.findNetworkForRunningService("springboot-backend")).thenReturn(null);

        DeploymentNetworkResolverService.NetworkResolution res =
                resolverService.resolve(pipeline, "kgopi122/deep-fake-detection-system-frontend:latest");

        assertEquals(List.of("springboot-backend"), res.getMissingUpstreamServices());
        assertTrue(res.getDiagnosticMessage().contains("springboot-backend"));
    }

    @Test
    void test4_backendOnDifferentNetworkReusesBackendNetwork() {
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.findNetworkForRunningService("springboot-backend"))
                .thenReturn("custom_backend_net");

        DeploymentNetworkResolverService.NetworkResolution res =
                resolverService.resolve(pipeline, "kgopi122/deep-fake-detection-system-frontend:latest");

        assertEquals("custom_backend_net", res.getTargetNetwork());
    }

    @Test
    void test5_incorrectServiceNameSurfacesDnsErrorOnCrash() {
        String logs = "nginx: [emerg] host not found in upstream \"wrong-backend\" in /etc/nginx/conf.d/default.conf:13";
        assertEquals("wrong-backend", DeploymentNetworkResolverService.extractUpstreamHostNotFound(logs));
    }

    @Test
    void test6_backendStartupDelayRetriedByHealthCheck() {
        DeploymentHealthCheckService hc = new DeploymentHealthCheckService(dockerService);
        when(dockerService.inspectContainer("cid-delay")).thenReturn(
                DockerContainerInspectResult.builder().id("cid-delay").running(false).stateStatus("created").build()
        );
        DeploymentHealthCheckService.HealthCheckResult r =
                hc.verifyContainerAndEndpoint("cid-delay", 8100, "/", 1, 0L);
        assertFalse(r.isHealthy());
    }

    @Test
    void test7_nginxUpstreamSyntaxErrorReportedWithNetworkContext() {
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.findNetworkForRunningService("springboot-backend")).thenReturn("veritrue_veritrue-network");

        Deployment dep = Deployment.builder()
                .id(77L).build(build).user(user).repository(repo)
                .containerName("deep-fake-detection-system-ci-b1")
                .previewSubdomain("df-77").previewUrl("http://localhost:8100")
                .allocatedPort(8100).containerPort(80).restartPolicy("unless-stopped").healthCheckPath("/")
                .imageTag("kgopi122/deep-fake-detection-system-frontend:latest")
                .status(DeploymentStatus.VALIDATING).healthStatus(DeploymentHealthStatus.UNKNOWN)
                .build();

        when(deploymentRepository.findByIdAndUserId(77L, 70L)).thenReturn(Optional.of(dep));
        when(deploymentRepository.save(any(Deployment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(dockerService.imageExists("kgopi122/deep-fake-detection-system-frontend:latest")).thenReturn(true);
        when(dockerService.createAndStartContainer(any())).thenReturn("cid-77");
        when(healthCheckService.verifyContainerAndEndpoint("cid-77", 8100, "/", 6, 2000L))
                .thenReturn(new DeploymentHealthCheckService.HealthCheckResult(false, DeploymentHealthStatus.UNHEALTHY, "restarting"));
        when(dockerService.inspectContainer("cid-77"))
                .thenReturn(DockerContainerInspectResult.builder().id("cid-77").running(true).restarting(true).stateStatus("restarting").build());
        when(dockerService.getContainerLogs("cid-77", 50))
                .thenReturn("nginx: [emerg] host not found in upstream \"springboot-backend\" in /etc/nginx/conf.d/default.conf:13");

        deploymentService.executeContainerDeployment(77L, 70L);

        assertEquals(DeploymentStatus.FAILED, dep.getStatus());
        assertTrue(dep.getErrorMessage().contains("Nginx upstream DNS resolution failed"));
        assertTrue(dep.getErrorMessage().contains("veritrue_veritrue-network"));
    }

    @Test
    void test8_validDockerDnsResolutionAttachesContainerWithNetworkAndAliases() {
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.findNetworkForRunningService("springboot-backend")).thenReturn("veritrue_veritrue-network");

        Deployment dep = Deployment.builder()
                .id(78L).build(build).user(user).repository(repo)
                .containerName("deep-fake-detection-system-ci-b1")
                .previewSubdomain("df-78").previewUrl("http://localhost:8100")
                .allocatedPort(8100).containerPort(80).restartPolicy("unless-stopped").healthCheckPath("/")
                .imageTag("kgopi122/deep-fake-detection-system-frontend:latest")
                .status(DeploymentStatus.VALIDATING).healthStatus(DeploymentHealthStatus.UNKNOWN)
                .build();

        when(deploymentRepository.findByIdAndUserId(78L, 70L)).thenReturn(Optional.of(dep));
        when(deploymentRepository.save(any(Deployment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(dockerService.imageExists("kgopi122/deep-fake-detection-system-frontend:latest")).thenReturn(true);
        when(dockerService.createAndStartContainer(any())).thenReturn("cid-78");
        when(healthCheckService.verifyContainerAndEndpoint("cid-78", 8100, "/", 6, 2000L))
                .thenReturn(new DeploymentHealthCheckService.HealthCheckResult(true, DeploymentHealthStatus.HEALTHY, "HTTP 200"));
        when(dockerService.inspectContainer("cid-78"))
                .thenReturn(DockerContainerInspectResult.builder().id("cid-78").running(true).restarting(false).stateStatus("running").build());

        deploymentService.executeContainerDeployment(78L, 70L);

        assertEquals(DeploymentStatus.RUNNING, dep.getStatus());
        ArgumentCaptor<DockerContainerConfig> captor = ArgumentCaptor.forClass(DockerContainerConfig.class);
        verify(dockerService).createAndStartContainer(captor.capture());
        assertEquals("veritrue_veritrue-network", captor.getValue().getNetworkName());
        assertTrue(captor.getValue().getNetworkAliases().contains("frontend"));
    }

    @Test
    void test9_multiServiceComposeClassifiedCorrectly() {
        Pipeline multi = new Pipeline();
        multi.setRepository(repo);
        multi.setComposeContent("""
                services:
                  veritrue-backend:
                    ports: ["8000:8000"]
                  python-detector:
                    ports: ["8001:8001"]
                  frontend:
                    ports: ["80:80"]
                """);

        DeploymentNetworkResolverService.NetworkResolution res =
                resolverService.resolve(multi, "kgopi122/deep-fake-detection-system-frontend:latest");

        assertEquals("MULTI_SERVICE", res.getArchitectureType());
        assertNotNull(res.getTargetNetwork());
        assertTrue(res.getRequiredUpstreamServices().contains("veritrue-backend"));
    }

    @Test
    void test10_successfulBrowserPreviewUsesVerifiedHostPort() {
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerService.findNetworkForRunningService("springboot-backend")).thenReturn("veritrue_veritrue-network");

        Deployment dep = Deployment.builder()
                .id(79L).build(build).user(user).repository(repo)
                .containerName("deep-fake-detection-system-ci-b1")
                .previewSubdomain("df-79").previewUrl("http://localhost:8100")
                .allocatedPort(8100).containerPort(80).restartPolicy("unless-stopped").healthCheckPath("/")
                .imageTag("kgopi122/deep-fake-detection-system-frontend:latest")
                .status(DeploymentStatus.VALIDATING).healthStatus(DeploymentHealthStatus.UNKNOWN)
                .build();

        when(deploymentRepository.findByIdAndUserId(79L, 70L)).thenReturn(Optional.of(dep));
        when(deploymentRepository.save(any(Deployment.class))).thenAnswer(inv -> inv.getArgument(0));
        when(dockerService.imageExists("kgopi122/deep-fake-detection-system-frontend:latest")).thenReturn(true);
        when(dockerService.createAndStartContainer(any())).thenReturn("cid-79");
        when(healthCheckService.verifyContainerAndEndpoint("cid-79", 8100, "/", 6, 2000L))
                .thenReturn(DeploymentHealthCheckService.HealthCheckResult.builder()
                        .healthy(true).containerRunning(true).portPublished(true).httpReachable(true)
                        .publishedHostPort(8100).healthStatus(DeploymentHealthStatus.HEALTHY).detail("HTTP 200").build());
        when(dockerService.inspectContainer("cid-79"))
                .thenReturn(DockerContainerInspectResult.builder().id("cid-79").running(true).restarting(false).stateStatus("running").build());

        deploymentService.executeContainerDeployment(79L, 70L);

        assertEquals(DeploymentStatus.RUNNING, dep.getStatus());
        assertEquals("http://localhost:8100", dep.getPreviewUrl());
    }
}
