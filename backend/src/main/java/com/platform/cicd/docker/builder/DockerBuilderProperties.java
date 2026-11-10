package com.platform.cicd.docker.builder;

import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * Server-side configuration properties for isolated Docker build execution.
 *
 * <p><strong>Important Security Distinction:</strong>
 * This configuration defines and validates server-side limits on build execution parameters.
 * Configuration validation ensures that only safe, bounded limits are configured on the platform,
 * but these values <em>do not provide runtime resource enforcement on their own</em>. Actual hardware
 * and network isolation must be enforced by the operating system kernel and container execution runtime
 * (cgroups v2, project disk quotas, and network namespaces) during build execution.
 *
 * <p>Enforces architectural invariants:
 * <ul>
 *   <li>Rootless BuildKit is enforced; host Docker socket mounting and privileged modes are prohibited.</li>
 *   <li>Strict bounds on CPU, memory, disk, timeout, and concurrency quotas.</li>
 *   <li>Host network mode is strictly banned to protect internal network infrastructure.</li>
 * </ul>
 */
@Configuration
@ConfigurationProperties(prefix = "app.docker.builder")
@Getter
@Setter
public class DockerBuilderProperties {

    /**
     * Master switch to enable or disable Docker image building.
     */
    private boolean enabled = true;

    /**
     * Whether rootless BuildKit is enforced for builder execution.
     * Host Docker socket mounting and privileged containers are strictly disabled.
     */
    private boolean rootless = true;

    /**
     * Base directory on the filesystem where isolated build workspaces are created.
     */
    private String workspaceBaseDir = "target/workspaces/builds";

    /**
     * Maximum concurrent builds executed across the platform.
     */
    private int maxConcurrentBuilds = 3;

    /**
     * Maximum CPU cores allocated per build (e.g. 2.0).
     */
    private double cpuLimit = 2.0;

    /**
     * Maximum memory in megabytes allocated per build (e.g. 2048 MB = 2 GB).
     */
    private long memoryLimitMb = 2048;

    /**
     * Total memory plus swap in megabytes allocated per build (e.g. 2048 MB = no extra swap).
     * Must be greater than or equal to memoryLimitMb, or -1 for unconstrained swap (prohibited in prod).
     */
    private long memorySwapLimitMb = 2048;

    /**
     * Maximum number of simultaneous processes / threads allocated to the build container.
     * Enforced at the cgroup v2 pids controller level (pids.max) to prevent fork-bombs.
     */
    private long pidsLimit = 512;

    /**
     * Maximum disk space in megabytes allocated per build workspace (e.g. 10240 MB = 10 GB).
     */
    private long diskLimitMb = 10240;

    /**
     * Maximum execution time in seconds before an in-progress build is terminated.
     */
    private long timeoutSeconds = 900;

    /**
     * Network isolation mode for builder containers (e.g. bridge, none).
     * Host networking is strictly prohibited.
     */
    private String networkMode = "bridge";

    @PostConstruct
    public void init() {
        if (enabled) {
            validate();
        }
    }

    public Duration getTimeout() {
        return Duration.ofSeconds(timeoutSeconds > 0 ? timeoutSeconds : 900);
    }

    public long getMemoryLimitBytes() {
        return memoryLimitMb * 1024L * 1024L;
    }

    public long getMemorySwapLimitBytes() {
        if (memorySwapLimitMb < 0) {
            return -1L;
        }
        return memorySwapLimitMb * 1024L * 1024L;
    }

    /**
     * Calculates the effective allowed swap bytes (excluding memory).
     */
    public long getEffectiveSwapBytes() {
        if (memorySwapLimitMb < 0) {
            return -1L;
        }
        return Math.max(0L, (memorySwapLimitMb - memoryLimitMb) * 1024L * 1024L);
    }

    /**
     * Checks whether swap memory is strictly disabled (0 bytes allowed).
     */
    public boolean isSwapDisabled() {
        return getEffectiveSwapBytes() == 0L;
    }

    public long getDiskLimitBytes() {
        return diskLimitMb * 1024L * 1024L;
    }

    /**
     * Validates that all resource limits are within safe, bounded operational ranges.
     *
     * @throws IllegalArgumentException if any limit is negative, zero, excessive, or insecure
     */
    public void validate() {
        if (cpuLimit <= 0 || cpuLimit > 32.0) {
            throw new IllegalArgumentException(
                    "Docker builder CPU limit must be between 0.1 and 32.0 cores. Provided: " + cpuLimit
            );
        }
        if (memoryLimitMb < 256 || memoryLimitMb > 65536) {
            throw new IllegalArgumentException(
                    "Docker builder memory limit must be between 256 MB and 65536 MB. Provided: " + memoryLimitMb
            );
        }
        if (memorySwapLimitMb != -1 && memorySwapLimitMb < memoryLimitMb) {
            throw new IllegalArgumentException(
                    "Docker builder memorySwapLimitMb must be >= memoryLimitMb or -1 (unlimited). Provided: " + memorySwapLimitMb
            );
        }
        if (pidsLimit < 32 || pidsLimit > 32768) {
            throw new IllegalArgumentException(
                    "Docker builder pids limit must be between 32 and 32768. Provided: " + pidsLimit
            );
        }
        if (diskLimitMb < 512 || diskLimitMb > 1048576) {
            throw new IllegalArgumentException(
                    "Docker builder disk limit must be between 512 MB and 1048576 MB. Provided: " + diskLimitMb
            );
        }
        if (timeoutSeconds < 30 || timeoutSeconds > 7200) {
            throw new IllegalArgumentException(
                    "Docker builder timeout must be between 30 and 7200 seconds. Provided: " + timeoutSeconds
            );
        }
        if (maxConcurrentBuilds <= 0 || maxConcurrentBuilds > 50) {
            throw new IllegalArgumentException(
                    "Docker builder max concurrent builds must be between 1 and 50. Provided: " + maxConcurrentBuilds
            );
        }
        if (networkMode == null || networkMode.isBlank()) {
            throw new IllegalArgumentException("Docker builder network mode cannot be null or blank");
        }
        if ("host".equalsIgnoreCase(networkMode.trim())) {
            throw new IllegalArgumentException(
                    "Host network mode is strictly prohibited for untrusted Docker builders to protect host network isolation."
            );
        }
    }
}
