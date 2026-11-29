package com.platform.cicd.deployment;

import com.platform.cicd.docker.DockerContainerInspectResult;
import com.platform.cicd.docker.DockerService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * Periodically verifies that RUNNING local Docker deployments are still running and healthy,
 * reading plain entity snapshots inside a read-only transaction and updating status separately.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class DeploymentHealthMonitor {

    private final DeploymentRepository deploymentRepository;
    private final DeploymentService deploymentService;
    private final DeploymentHealthCheckService healthCheckService;
    private final DockerService dockerService;

    private record RunningDeploymentProbe(Long id, String containerId, Integer hostPort, String healthCheckPath) {}

    @EventListener(ApplicationReadyEvent.class)
    public void onStartupRecoverInterrupted() {
        try {
            deploymentService.recoverInterruptedDeployments();
        } catch (Exception e) {
            log.warn("Startup recovery of interrupted deployments failed: {}", e.getMessage());
        }
    }

    @Scheduled(fixedDelayString = "${app.deployment.health-poll-interval-ms:30000}")
    public void pollRunningDeployments() {
        if (!dockerService.isConnected()) {
            return;
        }
        List<RunningDeploymentProbe> probes = loadRunningProbes();
        for (RunningDeploymentProbe probe : probes) {
            try {
                if (probe.containerId() == null || probe.containerId().isBlank()) {
                    continue;
                }
                DockerContainerInspectResult inspect = dockerService.inspectContainer(probe.containerId());
                if (inspect == null || !Boolean.TRUE.equals(inspect.getRunning())) {
                    deploymentService.recordScheduledHealthCheck(
                            probe.id(),
                            DeploymentStatus.FAILED,
                            DeploymentHealthStatus.UNHEALTHY,
                            "Container stopped unexpectedly (state=" + (inspect != null ? inspect.getStateStatus() : "missing") + ")"
                    );
                    continue;
                }
                DeploymentHealthCheckService.HealthCheckResult result = healthCheckService.verifyContainerAndEndpoint(
                        probe.containerId(), probe.hostPort(), probe.healthCheckPath(), 1, 0L);
                deploymentService.recordScheduledHealthCheck(
                        probe.id(),
                        DeploymentStatus.RUNNING,
                        result.getHealthStatus(),
                        result.isHealthy() ? null : result.getDetail()
                );
            } catch (Exception e) {
                log.debug("Health check probe skipped for deployment {}: {}", probe.id(), e.getMessage());
            }
        }
    }

    @Transactional(readOnly = true)
    protected List<RunningDeploymentProbe> loadRunningProbes() {
        return deploymentRepository.findByStatus(DeploymentStatus.RUNNING).stream()
                .map(d -> new RunningDeploymentProbe(d.getId(), d.getContainerId(), d.getAllocatedPort(), d.getHealthCheckPath()))
                .toList();
    }
}
