package com.platform.cicd.docker.network;

/**
 * Granular verification state for each network egress security control.
 *
 * <p>Distinguishes superficial configuration presence from inspected daemon state,
 * behavioral live testing, verified enforcement, and pending/unavailable controls.
 */
public enum NetworkControlState {

    /**
     * The control is configured in application properties or files, but has not yet been verified against the Docker daemon.
     */
    CONFIGURATION_PRESENT,

    /**
     * The control option was queried and confirmed from Docker daemon API inspection (e.g. inspect.getOptions()).
     */
    CONFIGURATION_INSPECTED,

    /**
     * The control was subjected to live, behavioral network connectivity testing using test containers.
     */
    BEHAVIORAL_TESTED,

    /**
     * The control is fully verified through both daemon inspection and behavioral testing or immutable code boundaries.
     */
    ENFORCEMENT_VERIFIED,

    /**
     * The control requires Linux host kernel capabilities (iptables/nftables FORWARD rules, DNS sinkholing)
     * that are pending Linux production host deployment and unavailable on Docker Desktop WSL2.
     */
    PENDING_OR_UNAVAILABLE
}

