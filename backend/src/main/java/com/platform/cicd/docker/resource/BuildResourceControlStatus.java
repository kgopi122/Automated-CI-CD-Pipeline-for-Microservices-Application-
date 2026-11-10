package com.platform.cicd.docker.resource;

import lombok.Builder;
import lombok.Getter;
import lombok.ToString;

/**
 * Detailed status descriptor for an individual resource limit control.
 */
@Getter
@Builder
@ToString
public class BuildResourceControlStatus {

    private final BuildResourceLimitType type;
    private final ResourceEnforcementState state;
    private final String configuredValue;
    private final String cgroupOrSystemValue;
    private final String enforcementMechanism;
    private final String details;

    public boolean isVerified() {
        return state == ResourceEnforcementState.ENFORCEMENT_VERIFIED;
    }
}

