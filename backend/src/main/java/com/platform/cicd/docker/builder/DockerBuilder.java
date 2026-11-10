package com.platform.cicd.docker.builder;

/**
 * Interface contract for executing isolated Docker container image builds.
 * Concrete implementations must treat repository contents as untrusted,
 * enforce tenant workspace isolation, apply resource constraints, and avoid
 * mounting host Docker sockets or granting privileged capabilities.
 */
public interface DockerBuilder {

    /**
     * Executes an isolated container image build for the validated request.
     *
     * @param request the validated build request
     * @return the execution result including status, generated image reference, and logs
     */
    DockerBuildResult build(DockerBuildRequest request);

    /**
     * Checks if the builder runtime is available and healthy.
     *
     * @return true if builder is ready to process builds
     */
    boolean isAvailable();
}

