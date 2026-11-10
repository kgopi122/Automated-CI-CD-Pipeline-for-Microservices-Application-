package com.platform.cicd.docker.buildkit;

import lombok.Builder;
import lombok.Getter;
import lombok.ToString;

import java.util.Collections;
import java.util.List;

/**
 * Encapsulates reliable runtime evidence demonstrating actual rootless execution.
 *
 * <p>Requirements:
 * <ul>
 *   <li>RootlessKit supervisor or equivalent process is actively supervising the daemon.</li>
 *   <li>BuildKit daemon execution operates inside an unprivileged user namespace (/proc/uid_map outside UID != 0).</li>
 *   <li>BuildKit worker operates in rootless mode verified via BuildKit diagnostic interface (buildctl debug workers).</li>
 *   <li>No Docker socket or host control endpoint is exposed into the container.</li>
 * </ul>
 */
@Getter
@Builder
@ToString
public class RootlessExecutionEvidence {

    private final boolean rootlessKitActive;
    private final boolean unprivilegedUserNamespace;
    private final boolean rootlessWorkerMode;
    private final boolean noHostControlEndpoints;
    private final UserNamespaceEvidence userNamespaceEvidence;
    private final BuildKitWorkerEvidence workerEvidence;
    private final List<String> verifiedDetails;
    private final List<String> failureReasons;

    public boolean isFullyVerified() {
        return rootlessKitActive
                && unprivilegedUserNamespace
                && rootlessWorkerMode
                && noHostControlEndpoints
                && (userNamespaceEvidence == null || userNamespaceEvidence.isFullyVerified())
                && (workerEvidence == null || workerEvidence.isFullyVerified())
                && (failureReasons == null || failureReasons.isEmpty());
    }

    public static RootlessExecutionEvidence verified(
            List<String> details,
            UserNamespaceEvidence userNamespaceEvidence,
            BuildKitWorkerEvidence workerEvidence) {
        return RootlessExecutionEvidence.builder()
                .rootlessKitActive(true)
                .unprivilegedUserNamespace(true)
                .rootlessWorkerMode(true)
                .noHostControlEndpoints(true)
                .userNamespaceEvidence(userNamespaceEvidence)
                .workerEvidence(workerEvidence)
                .verifiedDetails(details != null ? details : Collections.emptyList())
                .failureReasons(Collections.emptyList())
                .build();
    }

    public static RootlessExecutionEvidence unverified(String reason) {
        return RootlessExecutionEvidence.builder()
                .rootlessKitActive(false)
                .unprivilegedUserNamespace(false)
                .rootlessWorkerMode(false)
                .noHostControlEndpoints(false)
                .userNamespaceEvidence(UserNamespaceEvidence.unverified(reason))
                .workerEvidence(BuildKitWorkerEvidence.unverified(reason))
                .verifiedDetails(Collections.emptyList())
                .failureReasons(Collections.singletonList(reason))
                .build();
    }

    public static RootlessExecutionEvidence partial(
            boolean rootlessKitActive,
            boolean unprivilegedUserNamespace,
            boolean rootlessWorkerMode,
            boolean noHostControlEndpoints,
            UserNamespaceEvidence userNamespaceEvidence,
            BuildKitWorkerEvidence workerEvidence,
            List<String> details,
            List<String> failureReasons) {
        return RootlessExecutionEvidence.builder()
                .rootlessKitActive(rootlessKitActive)
                .unprivilegedUserNamespace(unprivilegedUserNamespace)
                .rootlessWorkerMode(rootlessWorkerMode)
                .noHostControlEndpoints(noHostControlEndpoints)
                .userNamespaceEvidence(userNamespaceEvidence)
                .workerEvidence(workerEvidence)
                .verifiedDetails(details != null ? details : Collections.emptyList())
                .failureReasons(failureReasons != null ? failureReasons : Collections.emptyList())
                .build();
    }
}
