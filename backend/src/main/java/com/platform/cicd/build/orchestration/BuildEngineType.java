package com.platform.cicd.build.orchestration;

/**
 * Supported execution backends for build jobs.
 *
 * <p>Engine selection is controlled strictly by the server/platform configuration.
 * Client or tenant requests cannot dictate privileged execution engine types.
 */
public enum BuildEngineType {
    /**
     * Dry-run / standby execution adapter used when security controls or gates prevent live execution.
     */
    DRY_RUN,

    /**
     * Rootless BuildKit daemon executing Solve RPCs under supervised OCI container boundaries.
     */
    BUILDKIT,

    /**
     * External Jenkins CI server executing delegated pipeline jobs.
     */
    JENKINS
}

