package com.platform.cicd.docker.resource;

/**
 * Verification state of a resource enforcement control.
 *
 * <p>Strictly distinguishes between limits that are actively verified at the Linux cgroup level,
 * limits that are only passed as configuration to the Docker API, and limits that are unavailable
 * under the underlying host/driver environment.
 */
public enum ResourceEnforcementState {
    /**
     * Limit is behaviorally verified and confirmed actively enforced at the Linux cgroup v2
     * or process supervisor level.
     */
    ENFORCEMENT_VERIFIED,

    /**
     * Limit is configured on the platform or passed to Docker API, but has not been independently
     * verified at the cgroup level or relies on cooperative runtime compliance.
     */
    CONFIGURED_ONLY,

    /**
     * Limit is not supported by the underlying host operating system, filesystem driver,
     * or Docker Desktop WSL2 configuration (e.g. project disk quotas without pquota).
     */
    UNAVAILABLE
}

