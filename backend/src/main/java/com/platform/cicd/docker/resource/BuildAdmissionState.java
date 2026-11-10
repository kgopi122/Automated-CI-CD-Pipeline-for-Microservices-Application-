package com.platform.cicd.docker.resource;

/**
 * Explicit lifecycle states for the build admission gate.
 *
 * <p>Prevents admitting new build executions until startup recovery and runtime
 * inspections have completed successfully.
 */
public enum BuildAdmissionState {

    /**
     * Platform has booted but startup recovery (database reservations, in-flight build audit)
     * and runtime health checks have not yet completed.
     */
    RECOVERY_REQUIRED,

    /**
     * Startup recovery, database query, or container runtime inspection failed.
     * Build admission is strictly locked; all new build trigger attempts are rejected.
     */
    LOCKED,

    /**
     * Startup recovery, in-flight build reservations, and container runtime inspection
     * succeeded. Platform is ready to admit and execute builds.
     */
    READY
}

