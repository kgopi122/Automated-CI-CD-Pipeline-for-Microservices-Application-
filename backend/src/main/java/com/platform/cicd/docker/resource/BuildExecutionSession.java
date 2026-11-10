package com.platform.cicd.docker.resource;

import lombok.Builder;
import lombok.Getter;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Tracks an active build execution session under resource and timeout supervision.
 */
@Getter
@Builder
public class BuildExecutionSession {

    private final Long buildId;
    private final Long userId;
    private final Long repositoryId;
    private final String containerId;
    private final String buildExecutionToken;
    private volatile String solveRef;
    private volatile com.platform.cicd.docker.buildkit.BuildKitSolveHandle solveHandle;
    private final Instant startTime;
    private final Duration timeoutDuration;
    private final Long baselineOomKillCount;

    @Builder.Default
    private volatile Instant endTime = null;

    @Builder.Default
    private final AtomicBoolean cancelled = new AtomicBoolean(false);

    @Builder.Default
    private final AtomicBoolean completed = new AtomicBoolean(false);

    @Builder.Default
    private final AtomicBoolean workerTerminated = new AtomicBoolean(false);

    @Builder.Default
    private final java.util.Set<Integer> registeredProcessIds = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Checks if this execution session has exceeded its wall-clock timeout.
     */
    public boolean isTimedOut() {
        if (completed.get()) {
            return false;
        }
        Duration elapsed = Duration.between(startTime, Instant.now());
        return elapsed.compareTo(timeoutDuration) > 0;
    }

    public boolean markCancelled() {
        return cancelled.compareAndSet(false, true);
    }

    public boolean markCompleted() {
        if (endTime == null) {
            endTime = Instant.now();
        }
        return completed.compareAndSet(false, true);
    }

    public void setSolveRef(String solveRef) {
        this.solveRef = solveRef;
    }

    public void setSolveHandle(com.platform.cicd.docker.buildkit.BuildKitSolveHandle solveHandle) {
        this.solveHandle = solveHandle;
        if (solveHandle != null && solveHandle.getSolveRef() != null) {
            this.solveRef = solveHandle.getSolveRef();
        }
    }

    public com.platform.cicd.docker.buildkit.BuildKitSolveHandle getSolveHandle() {
        return solveHandle;
    }

    public void markEnded() {
        markEnded(Instant.now());
    }

    public void markEnded(Instant end) {
        this.endTime = end != null ? end : Instant.now();
    }

    public void markWorkerTerminated(boolean terminated) {
        workerTerminated.set(terminated);
    }

    public boolean isWorkerTerminated() {
        return workerTerminated.get();
    }

    public void registerProcessId(int pid) {
        registeredProcessIds.add(pid);
    }

    public java.util.Set<Integer> getRegisteredProcessIds() {
        return java.util.Collections.unmodifiableSet(registeredProcessIds);
    }
}

