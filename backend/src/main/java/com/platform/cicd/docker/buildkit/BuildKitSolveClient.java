package com.platform.cicd.docker.buildkit;

import com.platform.cicd.docker.resource.BuildExecutionSession;

import java.time.Duration;

/**
 * Interface contract for the concrete BuildKit Solve client.
 *
 * <p>Connects build-specific execution context, solve references, client session IDs,
 * and genuine cancellation hooks for in-flight Solve requests.
 */
public interface BuildKitSolveClient {

    /**
     * Submits an active Solve operation bound to the given build execution session.
     *
     * @param session the build execution session
     * @param task the solve execution task
     * @return active BuildKitSolveHandle tied to the actual executing request
     */
    BuildKitSolveHandle submitSolve(BuildExecutionSession session, CancellableSolveTask task);

    /**
     * Cancels an active Solve operation by build ID.
     *
     * @param buildId build identifier
     * @param timeout maximum duration to await client termination
     * @return true if the solve client terminated cleanly within the timeout
     */
    boolean cancelSolve(Long buildId, Duration timeout);

    /**
     * Checks if a Solve operation is currently active for the given build ID.
     */
    boolean isSolveActive(Long buildId);

    /**
     * Returns the active Solve handle for the given build ID, if present.
     */
    BuildKitSolveHandle getSolveHandle(Long buildId);

    /**
     * Returns the count of currently active Solve operations.
     */
    int getActiveSolveCount();
}

