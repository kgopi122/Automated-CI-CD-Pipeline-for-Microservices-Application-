package com.platform.cicd.docker.resource;

/**
 * Enumeration of hardware and execution resource limits applied to isolated build execution.
 */
public enum BuildResourceLimitType {
    /**
     * CFS CPU bandwidth quota and period (cgroup v2 cpu.max).
     */
    CPU_BANDWIDTH,

    /**
     * Physical memory allocation ceiling (cgroup v2 memory.max).
     */
    MEMORY_LIMIT,

    /**
     * Swap memory ceiling (cgroup v2 memory.swap.max).
     */
    MEMORY_SWAP_LIMIT,

    /**
     * Maximum simultaneous process/thread count (cgroup v2 pids.max).
     */
    PID_LIMIT,

    /**
     * Wall-clock execution timeout supervisor.
     */
    EXECUTION_TIMEOUT,

    /**
     * Ephemeral workspace and container disk usage quota.
     */
    DISK_QUOTA,

    /**
     * Global and tenant concurrent build execution quota.
     */
    BUILD_CONCURRENCY
}

