package com.platform.cicd.docker.network;

import lombok.Builder;
import lombok.Getter;
import lombok.ToString;

import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Set;

/**
 * Audit descriptor capturing the exact verification state of the build network egress policy.
 *
 * <p>Distinguishes enforced controls from pending controls, and provides fail-closed evaluation
 * indicating whether untrusted build execution is safely permitted.
 */
@Getter
@Builder
@ToString
public class BuildNetworkPolicyStatus {

    private final String networkName;
    private final String bridgeSubnet;
    private final String bridgeGateway;
    private final boolean iccDisabled;
    private final boolean internal;
    private final Set<BuildNetworkControl> enforcedControls;
    private final Set<BuildNetworkControl> pendingControls;
    private final java.util.Map<BuildNetworkControl, NetworkControlState> controlStates;
    private final boolean enforceRuntimeIsolationRequired;
    private final boolean buildExecutionPermitted;
    private final String state;
    private final String message;
    private final List<String> details;
    private final Instant verifiedAt;

    /**
     * Mandatory controls required for untrusted build execution to be authorized.
     */
    public static final Set<BuildNetworkControl> MANDATORY_CONTROLS = Collections.unmodifiableSet(
            java.util.EnumSet.allOf(BuildNetworkControl.class)
    );

    /**
     * Constructs a verified status where all mandatory controls are actively enforced.
     */
    public static BuildNetworkPolicyStatus verified(
            String networkName,
            String subnet,
            String gateway,
            boolean iccDisabled,
            Set<BuildNetworkControl> enforcedControls,
            java.util.Map<BuildNetworkControl, NetworkControlState> controlStates,
            List<String> details) {

        Set<BuildNetworkControl> enforced = enforcedControls != null ? enforcedControls : Collections.emptySet();
        java.util.Map<BuildNetworkControl, NetworkControlState> states = controlStates != null ? controlStates : Collections.emptyMap();

        boolean hasPending = states.values().stream()
                .anyMatch(s -> s == NetworkControlState.PENDING_OR_UNAVAILABLE);
        boolean allMandatoryEnforced = enforced.containsAll(MANDATORY_CONTROLS);
        boolean anyMandatoryMissingOrPending = MANDATORY_CONTROLS.stream()
                .anyMatch(c -> !enforced.contains(c) || states.get(c) == NetworkControlState.PENDING_OR_UNAVAILABLE);

        boolean permitted = !hasPending && allMandatoryEnforced && !anyMandatoryMissingOrPending;

        return BuildNetworkPolicyStatus.builder()
                .networkName(networkName)
                .bridgeSubnet(subnet)
                .bridgeGateway(gateway)
                .iccDisabled(iccDisabled)
                .internal(false)
                .enforcedControls(enforced)
                .pendingControls(Collections.emptySet())
                .controlStates(states)
                .enforceRuntimeIsolationRequired(true)
                .buildExecutionPermitted(permitted)
                .state(permitted ? "VERIFIED_ENFORCED" : "CONFIGURED_PENDING_RUNTIME_ENFORCEMENT")
                .message(permitted ? "All egress isolation controls are fully verified and enforced at runtime"
                        : "Mandatory egress isolation controls are unverified or pending host-level enforcement")
                .details(details != null ? details : Collections.emptyList())
                .verifiedAt(Instant.now())
                .build();
    }

    /**
     * Constructs a status representing an environment (e.g. Docker Desktop WSL2) where architectural
     * bridge invariants are verified, but host-level kernel filtering controls are pending.
     * Enforces fail-closed semantics: buildExecutionPermitted is strictly false.
     */
    public static BuildNetworkPolicyStatus configuredPendingRuntimeEnforcement(
            String networkName,
            String subnet,
            String gateway,
            boolean iccDisabled,
            Set<BuildNetworkControl> enforcedControls,
            Set<BuildNetworkControl> pendingControls,
            java.util.Map<BuildNetworkControl, NetworkControlState> controlStates,
            List<String> details) {

        return BuildNetworkPolicyStatus.builder()
                .networkName(networkName)
                .bridgeSubnet(subnet)
                .bridgeGateway(gateway)
                .iccDisabled(iccDisabled)
                .internal(false)
                .enforcedControls(enforcedControls != null ? enforcedControls : Collections.emptySet())
                .pendingControls(pendingControls != null ? pendingControls : Collections.emptySet())
                .controlStates(controlStates != null ? controlStates : Collections.emptyMap())
                .enforceRuntimeIsolationRequired(true)
                .buildExecutionPermitted(false) // Strictly false: untrusted builds are blocked when packet filtering is pending
                .state("CONFIGURED_PENDING_RUNTIME_ENFORCEMENT")
                .message("Network policy configured with bridge isolation; untrusted build execution strictly blocked pending host kernel firewall verification")
                .details(details != null ? details : Collections.emptyList())
                .verifiedAt(Instant.now())
                .build();
    }

    /**
     * Constructs a status representing a policy violation (e.g. ICC enabled, host network, missing network).
     */
    public static BuildNetworkPolicyStatus violated(
            String networkName,
            String message,
            List<String> failureReasons) {
        return BuildNetworkPolicyStatus.builder()
                .networkName(networkName)
                .bridgeSubnet(null)
                .bridgeGateway(null)
                .iccDisabled(false)
                .internal(false)
                .enforcedControls(Collections.emptySet())
                .pendingControls(Collections.emptySet())
                .controlStates(Collections.emptyMap())
                .enforceRuntimeIsolationRequired(true)
                .buildExecutionPermitted(false)
                .state("VIOLATED")
                .message("Network egress policy violation: " + message)
                .details(failureReasons != null ? failureReasons : Collections.emptyList())
                .verifiedAt(Instant.now())
                .build();
    }

    /**
     * Constructs an unverified or offline status.
     */
    public static BuildNetworkPolicyStatus unverified(String message) {
        return BuildNetworkPolicyStatus.builder()
                .networkName(null)
                .bridgeSubnet(null)
                .bridgeGateway(null)
                .iccDisabled(false)
                .internal(false)
                .enforcedControls(Collections.emptySet())
                .pendingControls(Collections.emptySet())
                .controlStates(Collections.emptyMap())
                .enforceRuntimeIsolationRequired(true)
                .buildExecutionPermitted(false)
                .state("UNVERIFIED")
                .message(message)
                .details(Collections.emptyList())
                .verifiedAt(Instant.now())
                .build();
    }
}

