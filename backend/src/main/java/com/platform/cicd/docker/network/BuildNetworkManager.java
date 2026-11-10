package com.platform.cicd.docker.network;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Network;
import com.platform.cicd.docker.DockerService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.*;

/**
 * Manages the lifecycle, inspection, and security verification of the dedicated Docker build network.
 *
 * <p>Enforces fail-closed security invariants:
 * <ul>
 *   <li>Verifies that the dedicated bridge network exists with icc=false.</li>
 *   <li>Audits runtime network options against the egress security policy.</li>
 *   <li>Distinguishes enforced local controls from pending host-level kernel firewall controls.</li>
 *   <li>Prevents untrusted user-controlled build execution unless network isolation is fully verified.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class BuildNetworkManager {

    private final BuildNetworkEgressProperties egressProperties;
    private final DockerService dockerService;
    private final DockerClient dockerClient;
    private final BuildNetworkEgressValidator egressValidator;

    /**
     * Evaluates the current runtime status of the build network egress policy.
     *
     * @return BuildNetworkPolicyStatus representing verified, pending, or violated state
     */
    public BuildNetworkPolicyStatus evaluatePolicyStatus() {
        if (!egressProperties.isEnabled()) {
            return BuildNetworkPolicyStatus.unverified("Build network egress policy evaluation is disabled by configuration");
        }
        if (dockerClient == null || !dockerService.isConnected()) {
            return BuildNetworkPolicyStatus.unverified("Docker daemon is unreachable or disconnected");
        }

        String networkName = egressProperties.getNetworkName();

        try {
            List<com.github.dockerjava.api.model.Network> networks = dockerClient.listNetworksCmd()
                    .withNameFilter(networkName).exec();

            Optional<com.github.dockerjava.api.model.Network> matchedNetwork = networks.stream()
                    .filter(n -> n.getName().equalsIgnoreCase(networkName))
                    .findFirst();

            if (matchedNetwork.isEmpty()) {
                return BuildNetworkPolicyStatus.violated(
                        networkName,
                        "Dedicated build network does not exist in Docker engine",
                        List.of("Network [" + networkName + "] is missing from Docker daemon")
                );
            }

            Network inspect = dockerClient.inspectNetworkCmd()
                    .withNetworkId(matchedNetwork.get().getId()).exec();

            if (inspect == null) {
                return BuildNetworkPolicyStatus.violated(networkName, "Failed to inspect build network", List.of("Inspect returned null"));
            }

            // 1. Verify driver is bridge
            String driver = inspect.getDriver();
            if (!"bridge".equalsIgnoreCase(driver)) {
                return BuildNetworkPolicyStatus.violated(
                        networkName,
                        "Insecure network driver: " + driver + " (must be bridge)",
                        List.of("Network driver is [" + driver + "]; host or overlay drivers are strictly prohibited")
                );
            }

            // 2. Verify ICC is disabled (com.docker.network.bridge.enable_icc == false)
            Map<String, String> options = inspect.getOptions() != null ? inspect.getOptions() : Collections.emptyMap();
            String enableIcc = options.get("com.docker.network.bridge.enable_icc");
            boolean iccDisabled = "false".equalsIgnoreCase(enableIcc);

            List<String> failureReasons = new ArrayList<>();
            if (!iccDisabled) {
                failureReasons.add("Inter-container bridge communication is NOT disabled: com.docker.network.bridge.enable_icc=" + enableIcc);
                return BuildNetworkPolicyStatus.violated(networkName, "Inter-container communication enabled", failureReasons);
            }

            // 3. Extract IPAM subnet & gateway
            String subnet = null;
            String gateway = null;
            if (inspect.getIpam() != null && inspect.getIpam().getConfig() != null && !inspect.getIpam().getConfig().isEmpty()) {
                Network.Ipam.Config ipamConfig = inspect.getIpam().getConfig().get(0);
                subnet = ipamConfig.getSubnet();
                gateway = ipamConfig.getGateway();
            }

            // 4. Categorize enforced vs pending controls with granular states
            Set<BuildNetworkControl> enforced = new HashSet<>();
            Set<BuildNetworkControl> pending = new HashSet<>();
            Map<BuildNetworkControl, NetworkControlState> controlStates = new EnumMap<>(BuildNetworkControl.class);

            // Enforced locally:
            enforced.add(BuildNetworkControl.ICC_DISABLED);
            controlStates.put(BuildNetworkControl.ICC_DISABLED, NetworkControlState.ENFORCEMENT_VERIFIED);

            enforced.add(BuildNetworkControl.NO_HOST_NETWORKING);
            controlStates.put(BuildNetworkControl.NO_HOST_NETWORKING, NetworkControlState.CONFIGURATION_INSPECTED);

            enforced.add(BuildNetworkControl.ISOLATED_BRIDGE_SUBNET);
            controlStates.put(BuildNetworkControl.ISOLATED_BRIDGE_SUBNET, NetworkControlState.CONFIGURATION_INSPECTED);

            enforced.add(BuildNetworkControl.NO_USER_NETWORK_OVERRIDE);
            controlStates.put(BuildNetworkControl.NO_USER_NETWORK_OVERRIDE, NetworkControlState.ENFORCEMENT_VERIFIED);

            enforced.add(BuildNetworkControl.STATIC_DESTINATION_VALIDATION);
            controlStates.put(BuildNetworkControl.STATIC_DESTINATION_VALIDATION, NetworkControlState.ENFORCEMENT_VERIFIED);

            // Controls requiring Linux host kernel firewalling (pending in Docker Desktop WSL2):
            pending.add(BuildNetworkControl.KERNEL_EGRESS_FIREWALL);
            controlStates.put(BuildNetworkControl.KERNEL_EGRESS_FIREWALL, NetworkControlState.PENDING_OR_UNAVAILABLE);

            pending.add(BuildNetworkControl.CLOUD_METADATA_SINKHOLE);
            controlStates.put(BuildNetworkControl.CLOUD_METADATA_SINKHOLE, NetworkControlState.PENDING_OR_UNAVAILABLE);

            pending.add(BuildNetworkControl.DNS_EGRESS_SINKHOLE);
            controlStates.put(BuildNetworkControl.DNS_EGRESS_SINKHOLE, NetworkControlState.PENDING_OR_UNAVAILABLE);

            pending.add(BuildNetworkControl.IPV6_EGRESS_FILTERING);
            controlStates.put(BuildNetworkControl.IPV6_EGRESS_FILTERING, NetworkControlState.PENDING_OR_UNAVAILABLE);

            List<String> details = new ArrayList<>();
            details.add("Dedicated Docker bridge [" + networkName + "] verified: subnet=" + subnet + ", gateway=" + gateway);
            details.add("Inter-container communication strictly disabled (enable_icc=false)");
            details.add("Enforced controls: " + enforced.size() + " active (" + enforced + ")");
            details.add("Pending host kernel controls: " + pending.size() + " (" + pending + ")");

            if (pending.isEmpty()) {
                return BuildNetworkPolicyStatus.verified(networkName, subnet, gateway, true, enforced, controlStates, details);
            } else {
                return BuildNetworkPolicyStatus.configuredPendingRuntimeEnforcement(
                        networkName,
                        subnet,
                        gateway,
                        true,
                        enforced,
                        pending,
                        controlStates,
                        details
                );
            }
        } catch (Exception e) {
            log.error("Error evaluating build network policy for {}: {}", networkName, e.getMessage(), e);
            return BuildNetworkPolicyStatus.violated(networkName, "Exception during network inspection: " + e.getMessage(), List.of(e.getMessage()));
        }
    }

    /**
     * Enforces fail-closed verification: throws SecurityException if untrusted build execution
     * is attempted when required egress isolation controls are not fully enforced.
     */
    public void verifyBuildExecutionPermitted() {
        BuildNetworkPolicyStatus status = evaluatePolicyStatus();
        if (!status.isBuildExecutionPermitted()) {
            throw new SecurityException("Build execution rejected by network egress policy: "
                    + status.getMessage() + ". Pending controls requiring host kernel enforcement: "
                    + status.getPendingControls());
        }
        if (status.getPendingControls() != null && !status.getPendingControls().isEmpty()) {
            throw new SecurityException("Build execution rejected: pending controls exist: " + status.getPendingControls());
        }
        if (status.getControlStates() != null && status.getControlStates().values().stream()
                .anyMatch(s -> s == NetworkControlState.PENDING_OR_UNAVAILABLE)) {
            throw new SecurityException("Build execution rejected: controls in PENDING_OR_UNAVAILABLE state exist");
        }
        if (status.getEnforcedControls() == null || !status.getEnforcedControls().containsAll(BuildNetworkPolicyStatus.MANDATORY_CONTROLS)) {
            Set<BuildNetworkControl> missing = new HashSet<>(BuildNetworkPolicyStatus.MANDATORY_CONTROLS);
            if (status.getEnforcedControls() != null) {
                missing.removeAll(status.getEnforcedControls());
            }
            throw new SecurityException("Build execution rejected: mandatory controls missing from enforced set: " + missing);
        }
    }

    /**
     * Validates an external egress destination URL, hostname, or IP.
     */
    public void validateEgressDestination(String destination) {
        egressValidator.validateDestination(destination);
    }
}
