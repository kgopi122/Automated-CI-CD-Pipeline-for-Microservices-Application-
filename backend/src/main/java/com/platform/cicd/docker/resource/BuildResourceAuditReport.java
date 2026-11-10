package com.platform.cicd.docker.resource;

import lombok.Builder;
import lombok.Getter;
import lombok.ToString;

import java.time.Instant;
import java.util.Collections;
import java.util.Map;

/**
 * Immutable report capturing the complete resource enforcement audit
 * of the Rootless BuildKit container and execution environment.
 */
@Getter
@Builder
@ToString
public class BuildResourceAuditReport {

    private final String containerId;
    private final String cgroupVersion;
    private final String cgroupDriver;
    private final boolean cgroupMountReadOnly;
    private final Instant auditedAt;

    private final Map<BuildResourceLimitType, BuildResourceControlStatus> controls;

    private final int activeConcurrencySlots;
    private final int maxConcurrencySlots;

    public BuildResourceControlStatus getControl(BuildResourceLimitType type) {
        return controls != null ? controls.get(type) : null;
    }

    public boolean isAllMandatoryControlsEnforced() {
        if (controls == null || controls.isEmpty()) {
            return false;
        }
        BuildResourceControlStatus cpu = controls.get(BuildResourceLimitType.CPU_BANDWIDTH);
        BuildResourceControlStatus mem = controls.get(BuildResourceLimitType.MEMORY_LIMIT);
        BuildResourceControlStatus pids = controls.get(BuildResourceLimitType.PID_LIMIT);
        BuildResourceControlStatus timeout = controls.get(BuildResourceLimitType.EXECUTION_TIMEOUT);
        BuildResourceControlStatus concurrency = controls.get(BuildResourceLimitType.BUILD_CONCURRENCY);

        return cpu != null && cpu.isVerified()
                && mem != null && mem.isVerified()
                && pids != null && pids.isVerified()
                && timeout != null && timeout.isVerified()
                && concurrency != null && concurrency.isVerified();
    }
}

