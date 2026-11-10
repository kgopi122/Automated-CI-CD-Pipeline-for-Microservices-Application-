package com.platform.cicd.docker.buildkit;

/**
 * Functional interface representing an active BuildKit Solve execution task
 * that supports cancellation and interruption.
 */
@FunctionalInterface
public interface CancellableSolveTask {

    /**
     * Executes the solve task.
     *
     * @throws Exception if execution fails or is interrupted
     */
    void execute() throws Exception;
}

