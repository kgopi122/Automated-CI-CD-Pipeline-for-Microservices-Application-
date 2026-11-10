package com.platform.cicd.docker.buildkit;

import lombok.Builder;
import lombok.Getter;
import lombok.ToString;

import java.util.Collections;
import java.util.List;

/**
 * Diagnostic evidence from querying the running BuildKit daemon diagnostic interface (e.g. buildctl debug workers).
 *
 * <p>Security & Verification Warning:
 * Executor mode (e.g. 'oci' or 'containerd') establishes worker availability and execution engine,
 * but DOES NOT by itself prove rootless operation (as privileged root builders also use 'oci').
 * Rootless execution is established only when worker availability is correlated with the daemon process's
 * verified unprivileged user namespace and RootlessKit process ancestry.
 */
@Getter
@Builder
@ToString
public class BuildKitWorkerEvidence {

    private final boolean verified;
    private final boolean workerAvailable;
    private final String workerId;
    private final String executor;
    private final String snapshotter;
    private final List<String> platforms;
    private final boolean correlatedWithUserNamespace;
    private final boolean rootlessWorkerConsistent;
    private final String rawOutput;
    private final List<String> failureReasons;

    public boolean isFullyVerified() {
        return verified
                && workerAvailable
                && correlatedWithUserNamespace
                && rootlessWorkerConsistent
                && workerId != null
                && !workerId.isBlank()
                && (failureReasons == null || failureReasons.isEmpty());
    }

    public static BuildKitWorkerEvidence unverified(String reason) {
        return BuildKitWorkerEvidence.builder()
                .verified(false)
                .workerAvailable(false)
                .correlatedWithUserNamespace(false)
                .rootlessWorkerConsistent(false)
                .platforms(Collections.emptyList())
                .failureReasons(Collections.singletonList(reason))
                .build();
    }

    public static BuildKitWorkerEvidence verified(
            String workerId,
            String executor,
            String snapshotter,
            List<String> platforms,
            boolean correlatedWithUserNamespace,
            String rawOutput) {
        return BuildKitWorkerEvidence.builder()
                .verified(true)
                .workerAvailable(true)
                .workerId(workerId)
                .executor(executor)
                .snapshotter(snapshotter)
                .platforms(platforms != null ? platforms : Collections.emptyList())
                .correlatedWithUserNamespace(correlatedWithUserNamespace)
                .rootlessWorkerConsistent(correlatedWithUserNamespace)
                .rawOutput(rawOutput)
                .failureReasons(Collections.emptyList())
                .build();
    }

    public static BuildKitWorkerEvidence failure(
            String workerId,
            String executor,
            String snapshotter,
            List<String> platforms,
            boolean correlatedWithUserNamespace,
            String rawOutput,
            List<String> failureReasons) {
        return BuildKitWorkerEvidence.builder()
                .verified(false)
                .workerAvailable(workerId != null && !workerId.isBlank())
                .workerId(workerId)
                .executor(executor)
                .snapshotter(snapshotter)
                .platforms(platforms != null ? platforms : Collections.emptyList())
                .correlatedWithUserNamespace(correlatedWithUserNamespace)
                .rootlessWorkerConsistent(false)
                .rawOutput(rawOutput)
                .failureReasons(failureReasons != null ? failureReasons : Collections.emptyList())
                .build();
    }
}
