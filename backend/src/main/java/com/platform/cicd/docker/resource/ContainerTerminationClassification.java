package com.platform.cicd.docker.resource;

/**
 * Rigorous classification of container or build execution termination causes.
 *
 * <p>Prevents conflating arbitrary SIGKILL terminations (exit code 137) with
 * genuine kernel Out-Of-Memory (OOM) events.
 */
public enum ContainerTerminationClassification {

    /**
     * Confirmed kernel Out-Of-Memory termination.
     * Established via Docker {@code OOMKilled == true} or a verified positive delta in
     * cgroup v2 {@code memory.events} {@code oom_kill} counter during this build's execution window.
     */
    CONFIRMED_OOM,

    /**
     * OOM evidence is ambiguous, unreadable, inconsistent, missing baseline, or concurrent
     * build activity prevents conclusive single-tenant OOM attribution.
     */
    OOM_STATUS_UNKNOWN,

    /**
     * Process received SIGKILL (exit code 137) without evidence of memory exhaustion.
     * May be caused by manual container stop/kill, supervisor kill, or external signals.
     */
    UNEXPLAINED_SIGKILL,

    /**
     * Container or worker process terminated cleanly (exit code 0) or through
     * controlled graceful shutdown (SIGTERM).
     */
    CONTROLLED_SHUTDOWN,

    /**
     * Non-zero exit code not attributable to SIGKILL or OOM (e.g. exit 1, 2, 126, 127).
     */
    NON_OOM_FAILURE,

    /**
     * Container or worker processes are still running.
     * Workspace cleanup or slot release is strictly prohibited while in this state.
     */
    STILL_RUNNING,

    /**
     * Daemon was unreachable or container inspection failed; termination status
     * is completely unverified.
     */
    STATUS_UNVERIFIED
}

