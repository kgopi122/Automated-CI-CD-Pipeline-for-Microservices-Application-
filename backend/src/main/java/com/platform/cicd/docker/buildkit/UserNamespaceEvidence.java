package com.platform.cicd.docker.buildkit;

import lombok.Builder;
import lombok.Getter;
import lombok.ToString;

import java.util.Collections;
import java.util.List;

/**
 * Detailed runtime inspection evidence demonstrating that the BuildKit daemon
 * operates inside an unprivileged user namespace with verified RootlessKit ancestry.
 */
@Getter
@Builder
@ToString
public class UserNamespaceEvidence {

    private final boolean verified;
    private final Integer targetProcessPid;
    private final String targetProcessCommand;
    private final String uidMap;
    private final String gidMap;
    private final Integer rootlessKitPid;
    private final Integer buildKitdPid;
    private final Integer buildKitdParentPid;
    private final boolean ancestryVerified;
    private final boolean unprivilegedMapping;
    private final boolean processHierarchyValid;
    private final List<String> verifiedDetails;
    private final List<String> failureReasons;

    public boolean isFullyVerified() {
        return verified
                && ancestryVerified
                && unprivilegedMapping
                && processHierarchyValid
                && (failureReasons == null || failureReasons.isEmpty());
    }

    public static UserNamespaceEvidence unverified(String reason) {
        return UserNamespaceEvidence.builder()
                .verified(false)
                .ancestryVerified(false)
                .unprivilegedMapping(false)
                .processHierarchyValid(false)
                .verifiedDetails(Collections.emptyList())
                .failureReasons(Collections.singletonList(reason))
                .build();
    }

    public static UserNamespaceEvidence verified(
            Integer targetProcessPid,
            String targetProcessCommand,
            String uidMap,
            String gidMap,
            Integer rootlessKitPid,
            Integer buildKitdPid,
            Integer buildKitdParentPid,
            boolean ancestryVerified,
            List<String> details) {
        return UserNamespaceEvidence.builder()
                .verified(true)
                .targetProcessPid(targetProcessPid)
                .targetProcessCommand(targetProcessCommand)
                .uidMap(uidMap)
                .gidMap(gidMap)
                .rootlessKitPid(rootlessKitPid)
                .buildKitdPid(buildKitdPid)
                .buildKitdParentPid(buildKitdParentPid)
                .ancestryVerified(ancestryVerified)
                .unprivilegedMapping(true)
                .processHierarchyValid(true)
                .verifiedDetails(details != null ? details : Collections.emptyList())
                .failureReasons(Collections.emptyList())
                .build();
    }

    public static UserNamespaceEvidence failure(
            Integer targetProcessPid,
            String targetProcessCommand,
            String uidMap,
            String gidMap,
            Integer rootlessKitPid,
            Integer buildKitdPid,
            Integer buildKitdParentPid,
            boolean ancestryVerified,
            boolean unprivilegedMapping,
            boolean processHierarchyValid,
            List<String> details,
            List<String> failureReasons) {
        return UserNamespaceEvidence.builder()
                .verified(false)
                .targetProcessPid(targetProcessPid)
                .targetProcessCommand(targetProcessCommand)
                .uidMap(uidMap)
                .gidMap(gidMap)
                .rootlessKitPid(rootlessKitPid)
                .buildKitdPid(buildKitdPid)
                .buildKitdParentPid(buildKitdParentPid)
                .ancestryVerified(ancestryVerified)
                .unprivilegedMapping(unprivilegedMapping)
                .processHierarchyValid(processHierarchyValid)
                .verifiedDetails(details != null ? details : Collections.emptyList())
                .failureReasons(failureReasons != null ? failureReasons : Collections.emptyList())
                .build();
    }
}
