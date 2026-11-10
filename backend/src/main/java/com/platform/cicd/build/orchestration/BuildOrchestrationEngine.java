package com.platform.cicd.build.orchestration;

/**
 * Top-level orchestration engine coordinating end-to-end build execution.
 *
 * <p>Responsibilities:
 * <ul>
 *   <li>Validates tenant ownership and permissions using trusted security context.</li>
 *   <li>Enforces platform admission gate prior to execution.</li>
 *   <li>Coordinates discrete lifecycle stages (Validation, Workspace Preparation, Execution, Finalization).</li>
 *   <li>Persists stage records and lifecycle updates to the database.</li>
 * </ul>
 */
public interface BuildOrchestrationEngine {

    /**
     * Orchestrates the complete execution lifecycle for a claimed build.
     *
     * @param trustedUserId Authenticated tenant user ID owning the build
     * @param buildId ID of the build to execute
     * @return Execution outcome and status summary
     */
    BuildExecutionResult orchestrateBuild(Long trustedUserId, Long buildId);

    /**
     * Completes execution for an asynchronous build that was previously handed off to a remote engine.
     *
     * <p>Safely resumes an already initialized build, completes Stage 3 (BUILD) with the final outcome,
     * executes Stage 4 (FINALIZATION) exactly once, seals logs, persists terminal status, and releases
     * concurrency permits.
     *
     * @param trustedUserId Authenticated tenant user ID owning the build
     * @param buildId ID of the build
     * @param terminalResult Confirmed terminal outcome
     * @return Finalized execution result
     */
    BuildExecutionResult completeBuildExecution(Long trustedUserId, Long buildId, BuildExecutionResult terminalResult);
}

