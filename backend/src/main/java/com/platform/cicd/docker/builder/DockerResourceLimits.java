package com.platform.cicd.docker.builder;

import lombok.Builder;
import lombok.Getter;
import lombok.ToString;

import java.time.Duration;

/**
 * Immutable descriptor for hardware and execution constraints applied to an isolated build.
 *
 * <p><strong>Important Security Distinction:</strong>
 * This class represents <em>validated configuration metadata</em> admitted into the platform.
 * These limits do not enforce resource isolation on their own; actual runtime isolation
 * must be enforced at the OS/container runtime level (e.g. Linux cgroups v2, project disk quotas,
 * network namespaces, and process timeout supervisors) during build execution.
 */
@Getter
@Builder
@ToString
public class DockerResourceLimits {

    private final double cpuLimit;
    private final long memoryLimitBytes;
    private final long memorySwapLimitBytes;
    private final long diskLimitBytes;
    private final long pidsLimit;
    private final int maxConcurrentBuilds;
    private final Duration timeout;
    private final String networkMode;

    /**
     * Calculates the effective allowed swap bytes (excluding memory).
     *
     * <p>In Docker and Linux cgroup semantics:
     * <ul>
     *   <li>{@code memorySwapLimitBytes} represents total memory + swap.</li>
     *   <li>If {@code memorySwapLimitBytes == memoryLimitBytes}, effective swap is 0 (swap disabled).</li>
     *   <li>If {@code memorySwapLimitBytes == -1}, swap is unlimited (-1).</li>
     *   <li>Otherwise, effective swap = {@code memorySwapLimitBytes - memoryLimitBytes}.</li>
     * </ul>
     */
    public long getEffectiveSwapBytes() {
        if (memorySwapLimitBytes < 0) {
            return -1L;
        }
        return Math.max(0L, memorySwapLimitBytes - memoryLimitBytes);
    }

    /**
     * Checks whether swap memory is strictly disabled (0 bytes allowed).
     */
    public boolean isSwapDisabled() {
        return getEffectiveSwapBytes() == 0L;
    }

    /**
     * Constructs and validates resource limits from configuration properties.
     */
    public static DockerResourceLimits fromProperties(DockerBuilderProperties properties) {
        if (properties == null) {
            throw new IllegalArgumentException("DockerBuilderProperties cannot be null");
        }
        properties.validate();
        return DockerResourceLimits.builder()
                .cpuLimit(properties.getCpuLimit())
                .memoryLimitBytes(properties.getMemoryLimitBytes())
                .memorySwapLimitBytes(properties.getMemorySwapLimitBytes())
                .diskLimitBytes(properties.getDiskLimitBytes())
                .pidsLimit(properties.getPidsLimit())
                .maxConcurrentBuilds(properties.getMaxConcurrentBuilds())
                .timeout(properties.getTimeout())
                .networkMode(properties.getNetworkMode().trim())
                .build();
    }
}

