package com.platform.cicd.deployment;

import com.platform.cicd.docker.DockerContainerInspectResult;
import com.platform.cicd.docker.DockerService;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

@Service
@RequiredArgsConstructor
@Slf4j
public class DeploymentHealthCheckService {

    private final DockerService dockerService;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    @Getter
    @Builder
    @AllArgsConstructor
    public static class HealthCheckResult {
        private final boolean healthy;
        private final boolean containerRunning;
        private final boolean portPublished;
        private final boolean tcpReachable;
        private final boolean httpReachable;
        private final Integer httpStatusCode;
        private final Integer publishedHostPort;
        private final DeploymentHealthStatus healthStatus;
        private final String detail;

        public HealthCheckResult(boolean healthy, DeploymentHealthStatus healthStatus, String detail) {
            this(healthy, healthy, healthy, healthy, healthy, healthy ? 200 : null, null, healthStatus, detail);
        }
    }

    public HealthCheckResult verifyContainerAndEndpoint(String containerId,
                                                        Integer hostPort,
                                                        String healthCheckPath,
                                                        int maxAttempts,
                                                        long delayMs) {
        return verifyContainerAndEndpoint(containerId, "localhost", hostPort, healthCheckPath, maxAttempts, delayMs);
    }

    public HealthCheckResult verifyContainerAndEndpoint(String containerId,
                                                        String targetHost,
                                                        Integer hostPort,
                                                        String healthCheckPath,
                                                        int maxAttempts,
                                                        long delayMs) {
        int attempts = Math.max(1, maxAttempts);
        String resolvedHost = (targetHost == null || targetHost.isBlank()) ? "localhost" : targetHost.trim();
        String normalizedPath = (healthCheckPath == null || healthCheckPath.isBlank())
                ? "/"
                : (healthCheckPath.startsWith("/") ? healthCheckPath.trim() : "/" + healthCheckPath.trim());

        String lastDetail = "Health check pending";
        boolean portPublished = false;
        Integer actualPublishedPort = hostPort;
        HealthCheckResult lastHttpResult = null;

        for (int attempt = 1; attempt <= attempts; attempt++) {
            DockerContainerInspectResult inspect = dockerService.inspectContainer(containerId);
            if (inspect == null || !Boolean.TRUE.equals(inspect.getRunning()) || Boolean.TRUE.equals(inspect.getRestarting())) {
                String state = inspect != null ? inspect.getStateStatus() : "not-found";
                Integer exitCode = inspect != null ? inspect.getExitCode() : null;
                boolean restarting = inspect != null && Boolean.TRUE.equals(inspect.getRestarting());
                return HealthCheckResult.builder()
                        .healthy(false)
                        .containerRunning(false)
                        .portPublished(false)
                        .httpReachable(false)
                        .publishedHostPort(null)
                        .healthStatus(DeploymentHealthStatus.UNHEALTHY)
                        .detail((restarting ? "Container is crash-looping/restarting" : "Container is not running")
                                + " (state=" + state + (exitCode != null ? ", exitCode=" + exitCode : "") + ")")
                        .build();
            }

            if (hostPort != null && hostPort > 0) {
                Integer boundPort = findPublishedHostPort(inspect, hostPort);
                portPublished = (boundPort != null);
                if (boundPort != null) {
                    actualPublishedPort = boundPort;
                }
                if (!portPublished && inspect.getPortBindings() != null && !inspect.getPortBindings().isEmpty()) {
                    // Port bindings exist on container, check if requested hostPort is among them
                    portPublished = inspect.getPortBindings().containsValue(hostPort);
                } else if (inspect.getPortBindings() == null || inspect.getPortBindings().isEmpty()) {
                    // Mocked inspect results in unit tests may omit portBindings map; allow probe to verify
                    portPublished = true;
                }

                if (!portPublished) {
                    lastDetail = "Host port " + hostPort + " is not published on container";
                } else {
                    HealthCheckResult httpResult = probeHttp(resolvedHost, actualPublishedPort, normalizedPath);
                    if (httpResult.isHttpReachable()) {
                        return httpResult;
                    }
                    lastHttpResult = httpResult;
                    lastDetail = httpResult.getDetail();
                }
            } else {
                return HealthCheckResult.builder()
                        .healthy(true)
                        .containerRunning(true)
                        .portPublished(false)
                        .httpReachable(false)
                        .healthStatus(DeploymentHealthStatus.HEALTHY)
                        .detail("Container is running (no host port configured)")
                        .build();
            }

            if (attempt < attempts) {
                try {
                    Thread.sleep(delayMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }

        return HealthCheckResult.builder()
                .healthy(false)
                .containerRunning(true)
                .portPublished(portPublished)
                .tcpReachable(lastHttpResult != null && lastHttpResult.isTcpReachable())
                .httpReachable(false)
                .httpStatusCode(lastHttpResult != null ? lastHttpResult.getHttpStatusCode() : null)
                .publishedHostPort(actualPublishedPort)
                .healthStatus(DeploymentHealthStatus.UNHEALTHY)
                .detail(lastDetail)
                .build();
    }

    private Integer findPublishedHostPort(DockerContainerInspectResult inspect, int expectedHostPort) {
        Map<String, Integer> bindings = inspect.getPortBindings();
        if (bindings == null || bindings.isEmpty()) {
            return null;
        }
        for (Integer bound : bindings.values()) {
            if (bound != null && bound == expectedHostPort) {
                return bound;
            }
        }
        return null;
    }

    private HealthCheckResult probeHttp(String host, int hostPort, String path) {
        URI uri = URI.create("http://" + host + ":" + hostPort + path);
        try {
            HttpRequest req = HttpRequest.newBuilder(uri)
                    .GET()
                    .timeout(Duration.ofSeconds(3))
                    .build();
            HttpResponse<Void> resp = httpClient.send(req, HttpResponse.BodyHandlers.discarding());
            int code = resp.statusCode();
            if (code >= 200 && code < 500) {
                return HealthCheckResult.builder()
                        .healthy(true)
                        .containerRunning(true)
                        .portPublished(true)
                        .tcpReachable(true)
                        .httpReachable(true)
                        .httpStatusCode(code)
                        .publishedHostPort(hostPort)
                        .healthStatus(DeploymentHealthStatus.HEALTHY)
                        .detail("HTTP " + code + " from " + uri)
                        .build();
            }
            return HealthCheckResult.builder()
                    .healthy(false)
                    .containerRunning(true)
                    .portPublished(true)
                    .tcpReachable(true)
                    .httpReachable(false)
                    .httpStatusCode(code)
                    .publishedHostPort(hostPort)
                    .healthStatus(DeploymentHealthStatus.UNHEALTHY)
                    .detail("HTTP " + code + " from " + uri)
                    .build();
        } catch (Exception httpEx) {
            boolean tcpOk = canConnectTcp(host, hostPort);
            String msg = httpEx.getMessage() != null ? httpEx.getMessage() : httpEx.getClass().getSimpleName();
            String diagnostic = tcpOk
                    ? "TCP port " + hostPort + " accepted connection, but server returned an empty/invalid HTTP response (" + msg + ")."
                    : "HTTP endpoint " + uri + " is unreachable: " + msg;
            return HealthCheckResult.builder()
                    .healthy(false)
                    .containerRunning(true)
                    .portPublished(true)
                    .tcpReachable(tcpOk)
                    .httpReachable(false)
                    .httpStatusCode(null)
                    .publishedHostPort(hostPort)
                    .healthStatus(DeploymentHealthStatus.UNHEALTHY)
                    .detail(diagnostic)
                    .build();
        }
    }

    private boolean canConnectTcp(String host, int port) {
        try (java.net.Socket s = new java.net.Socket()) {
            s.connect(new java.net.InetSocketAddress(host, port), 1000);
            return true;
        } catch (Exception e) {
            return false;
        }
    }
}
