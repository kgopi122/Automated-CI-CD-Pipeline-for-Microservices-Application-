package com.platform.cicd.docker.buildkit;

import java.time.Duration;

/**
 * Handle representing an active BuildKit Solve request owned by the application.
 *
 * <p>Provides genuine Solve cancellation through the exact client's cancellation mechanism
 * (such as cancelling its gRPC context, terminating its streaming connection, or interrupting its process handle).
 */
public interface BuildKitSolveHandle extends AutoCloseable {

    Long getBuildId();

    String getSolveRef();

    String getClientSessionId();

    /**
     * Cancels the active Solve request through the client's genuine cancellation mechanism.
     *
     * @param timeout Maximum duration to await cancellation confirmation
     * @return true if the solve client terminated cleanly within the timeout
     */
    boolean cancelSolve(Duration timeout);

    /**
     * Returns whether the Solve client has terminated.
     */
    boolean isClientTerminated();

    @Override
    default void close() {
        cancelSolve(Duration.ofSeconds(5));
    }
}

