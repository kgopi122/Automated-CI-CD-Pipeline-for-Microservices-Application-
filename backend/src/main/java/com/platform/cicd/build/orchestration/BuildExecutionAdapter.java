package com.platform.cicd.build.orchestration;

/**
 * Pluggable build execution adapter contract.
 *
 * <p>Isolates the orchestration engine from specific execution technologies
 * (e.g., BuildKit, Jenkins, or dry-run simulation).
 *
 * <p>Security & Execution Constraints:
 * <ul>
 *   <li>Implementations must check the platform admission gate prior to initiating work.</li>
 *   <li>In Step 11.2, no implementation may invoke real external build engines or tenant code.</li>
 *   <li>Cancellation must propagate promptly to the underlying task.</li>
 * </ul>
 */
public interface BuildExecutionAdapter {

    /**
     * Identifies the execution backend technology.
     */
    BuildEngineType getEngineType();

    /**
     * Checks whether the underlying execution engine is configured, available, and healthy.
     */
    boolean isAvailable();

    /**
     * Executes the build within the prepared execution context.
     *
     * @param context Validated execution context including build, repository, commit, and workspace metadata
     * @return Result of the execution attempt
     */
    BuildExecutionResult execute(BuildExecutionContext context);

    /**
     * Requests cancellation of an in-flight build execution.
     *
     * @param executionToken Unique execution token identifying the running session
     * @return true if cancellation was initiated, false otherwise
     */
    boolean cancel(String executionToken);
}

