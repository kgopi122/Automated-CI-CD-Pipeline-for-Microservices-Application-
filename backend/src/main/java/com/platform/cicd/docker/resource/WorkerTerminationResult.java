package com.platform.cicd.docker.resource;

import lombok.Builder;
import lombok.Getter;

import java.util.List;

/**
 * Result of attempting to terminate and verify termination of worker processes for a build.
 */
@Getter
@Builder
public class WorkerTerminationResult {

    /**
     * Whether all worker processes are positively verified stopped.
     */
    private final boolean confirmedTerminated;

    /**
     * Termination status classification.
     */
    private final String status;

    /**
     * Detailed diagnostic information.
     */
    private final String details;

    /**
     * PIDs of worker processes that were inspected or killed.
     */
    private final List<Integer> workerPids;

    /**
     * Whether the workspace can be safely cleaned up based on verified worker stoppage.
     */
    public boolean canSafelyCleanWorkspace() {
        return confirmedTerminated;
    }

    /**
     * Whether the concurrency slot can be safely released based on verified worker stoppage.
     */
    public boolean canSafelyReleaseConcurrencySlot() {
        return confirmedTerminated;
    }

    public static WorkerTerminationResult confirmed(String details, List<Integer> pids) {
        return WorkerTerminationResult.builder()
                .confirmedTerminated(true)
                .status("CONFIRMED_TERMINATED")
                .details(details)
                .workerPids(pids != null ? pids : List.of())
                .build();
    }

    public static WorkerTerminationResult unconfirmed(String details, List<Integer> remainingPids) {
        return WorkerTerminationResult.builder()
                .confirmedTerminated(false)
                .status("TERMINATION_UNCONFIRMED")
                .details(details)
                .workerPids(remainingPids != null ? remainingPids : List.of())
                .build();
    }

    public static WorkerTerminationResult notRunning(String details) {
        return WorkerTerminationResult.builder()
                .confirmedTerminated(true)
                .status("NOT_RUNNING")
                .details(details)
                .workerPids(List.of())
                .build();
    }
}

