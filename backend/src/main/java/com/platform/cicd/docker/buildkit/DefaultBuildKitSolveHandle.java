package com.platform.cicd.docker.buildkit;

import lombok.Getter;
import lombok.extern.slf4j.Slf4j;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

/**
 * Standard implementation of {@link BuildKitSolveHandle} representing an active Solve request
 * with an owned client cancellation hook.
 */
@Slf4j
@Getter
public class DefaultBuildKitSolveHandle implements BuildKitSolveHandle {

    private final Long buildId;
    private final String solveRef;
    private final String clientSessionId;
    private final Predicate<Duration> cancelFunction;
    private final AtomicBoolean clientTerminated = new AtomicBoolean(false);

    public DefaultBuildKitSolveHandle(Long buildId,
                                      String solveRef,
                                      String clientSessionId,
                                      Predicate<Duration> cancelFunction) {
        this.buildId = buildId;
        this.solveRef = solveRef;
        this.clientSessionId = clientSessionId;
        this.cancelFunction = cancelFunction;
    }

    public DefaultBuildKitSolveHandle(Long buildId,
                                      String solveRef,
                                      String clientSessionId,
                                      Runnable cancelAction) {
        this(buildId, solveRef, clientSessionId, timeout -> {
            if (cancelAction != null) {
                cancelAction.run();
            }
            return true;
        });
    }

    @Override
    public boolean cancelSolve(Duration timeout) {
        if (clientTerminated.get()) {
            log.debug("BuildKit solve for build ID {} (solveRef: {}) already terminated", buildId, solveRef);
            return true;
        }

        log.info("Cancelling active BuildKit Solve for build ID {} (solveRef: {}, clientSessionId: {}) via client cancellation hook",
                buildId, solveRef, clientSessionId);

        try {
            boolean success = cancelFunction != null ? cancelFunction.test(timeout) : true;
            if (success) {
                clientTerminated.set(true);
                log.info("Solve client for build ID {} successfully terminated", buildId);
                return true;
            } else {
                log.warn("Solve client cancellation timed out or failed for build ID {} (solveRef: {})", buildId, solveRef);
                return false;
            }
        } catch (Exception e) {
            log.error("Exception occurred while cancelling Solve client for build ID {}: {}", buildId, e.getMessage(), e);
            return false;
        }
    }

    public void markTerminated() {
        clientTerminated.set(true);
    }

    @Override
    public boolean isClientTerminated() {
        return clientTerminated.get();
    }
}

