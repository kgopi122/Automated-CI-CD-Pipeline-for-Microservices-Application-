package com.platform.cicd.docker.network;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectNetworkCmd;
import com.github.dockerjava.api.command.ListNetworksCmd;
import com.github.dockerjava.api.model.Network;
import com.platform.cicd.docker.DockerService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

class BuildNetworkManagerTest {

    private BuildNetworkEgressProperties properties;
    private DockerService dockerService;
    private DockerClient dockerClient;
    private BuildNetworkEgressValidator validator;
    private BuildNetworkManager manager;

    @BeforeEach
    void setUp() {
        properties = new BuildNetworkEgressProperties();
        dockerService = mock(DockerService.class);
        dockerClient = mock(DockerClient.class);
        validator = new BuildNetworkEgressValidator(properties);

        when(dockerService.isConnected()).thenReturn(true);

        manager = new BuildNetworkManager(properties, dockerService, dockerClient, validator);
    }

    @Test
    @DisplayName("Evaluate policy: Return violated status when build network does not exist")
    void shouldReportViolatedWhenNetworkMissing() {
        ListNetworksCmd listCmd = mock(ListNetworksCmd.class);
        when(dockerClient.listNetworksCmd()).thenReturn(listCmd);
        when(listCmd.withNameFilter(anyString())).thenReturn(listCmd);
        when(listCmd.exec()).thenReturn(Collections.emptyList());

        BuildNetworkPolicyStatus status = manager.evaluatePolicyStatus();

        assertThat(status.getState()).isEqualTo("VIOLATED");
        assertThat(status.isBuildExecutionPermitted()).isFalse();
        assertThat(status.getMessage()).contains("does not exist");
    }

    @Test
    @DisplayName("Evaluate policy: Return violated status when network driver is not bridge")
    void shouldReportViolatedWhenDriverNotBridge() {
        setupMockNetwork("host", Map.of("com.docker.network.bridge.enable_icc", "false"));

        BuildNetworkPolicyStatus status = manager.evaluatePolicyStatus();

        assertThat(status.getState()).isEqualTo("VIOLATED");
        assertThat(status.isBuildExecutionPermitted()).isFalse();
        assertThat(status.getMessage()).contains("Insecure network driver: host");
    }

    @Test
    @DisplayName("Evaluate policy: Return violated status when inter-container communication is enabled")
    void shouldReportViolatedWhenIccEnabled() {
        setupMockNetwork("bridge", Map.of("com.docker.network.bridge.enable_icc", "true"));

        BuildNetworkPolicyStatus status = manager.evaluatePolicyStatus();

        assertThat(status.getState()).isEqualTo("VIOLATED");
        assertThat(status.isBuildExecutionPermitted()).isFalse();
        assertThat(status.getMessage()).contains("Inter-container communication enabled");
    }

    @Test
    @DisplayName("Evaluate policy: Return configuredPendingRuntimeEnforcement when bridge is isolated but host kernel controls are pending")
    void shouldReportPendingWhenBridgeIsolated() {
        setupMockNetwork("bridge", Map.of("com.docker.network.bridge.enable_icc", "false"));

        BuildNetworkPolicyStatus status = manager.evaluatePolicyStatus();

        assertThat(status.getState()).isEqualTo("CONFIGURED_PENDING_RUNTIME_ENFORCEMENT");
        assertThat(status.isIccDisabled()).isTrue();
        assertThat(status.getEnforcedControls()).contains(
                BuildNetworkControl.ICC_DISABLED,
                BuildNetworkControl.NO_HOST_NETWORKING,
                BuildNetworkControl.ISOLATED_BRIDGE_SUBNET
        );
        assertThat(status.getPendingControls()).contains(
                BuildNetworkControl.KERNEL_EGRESS_FIREWALL,
                BuildNetworkControl.CLOUD_METADATA_SINKHOLE,
                BuildNetworkControl.DNS_EGRESS_SINKHOLE,
                BuildNetworkControl.IPV6_EGRESS_FILTERING
        );
        // By default, enforceRuntimeIsolationRequired=true, so execution is strictly prohibited
        assertThat(status.isBuildExecutionPermitted()).isFalse();
    }

    @Test
    @DisplayName("Fail-closed enforcement: verifyBuildExecutionPermitted throws SecurityException when controls are pending")
    void shouldThrowSecurityExceptionOnPendingControls() {
        setupMockNetwork("bridge", Map.of("com.docker.network.bridge.enable_icc", "false"));

        assertThatThrownBy(() -> manager.verifyBuildExecutionPermitted())
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Build execution rejected by network egress policy")
                .hasMessageContaining("KERNEL_EGRESS_FIREWALL");
    }

    @Test
    @DisplayName("Control states: Distinguish verified, inspected, and pending states")
    void shouldReportGranularControlStates() {
        setupMockNetwork("bridge", Map.of("com.docker.network.bridge.enable_icc", "false"));

        BuildNetworkPolicyStatus status = manager.evaluatePolicyStatus();

        assertThat(status.getControlStates().get(BuildNetworkControl.ICC_DISABLED))
                .isEqualTo(NetworkControlState.ENFORCEMENT_VERIFIED);
        assertThat(status.getControlStates().get(BuildNetworkControl.NO_HOST_NETWORKING))
                .isEqualTo(NetworkControlState.CONFIGURATION_INSPECTED);
        assertThat(status.getControlStates().get(BuildNetworkControl.ISOLATED_BRIDGE_SUBNET))
                .isEqualTo(NetworkControlState.CONFIGURATION_INSPECTED);
        assertThat(status.getControlStates().get(BuildNetworkControl.NO_USER_NETWORK_OVERRIDE))
                .isEqualTo(NetworkControlState.ENFORCEMENT_VERIFIED);
        assertThat(status.getControlStates().get(BuildNetworkControl.STATIC_DESTINATION_VALIDATION))
                .isEqualTo(NetworkControlState.ENFORCEMENT_VERIFIED);
        assertThat(status.getControlStates().get(BuildNetworkControl.KERNEL_EGRESS_FIREWALL))
                .isEqualTo(NetworkControlState.PENDING_OR_UNAVAILABLE);
        assertThat(status.getControlStates().get(BuildNetworkControl.CLOUD_METADATA_SINKHOLE))
                .isEqualTo(NetworkControlState.PENDING_OR_UNAVAILABLE);
        assertThat(status.getControlStates().get(BuildNetworkControl.DNS_EGRESS_SINKHOLE))
                .isEqualTo(NetworkControlState.PENDING_OR_UNAVAILABLE);
        assertThat(status.getControlStates().get(BuildNetworkControl.IPV6_EGRESS_FILTERING))
                .isEqualTo(NetworkControlState.PENDING_OR_UNAVAILABLE);
    }

    @Test
    @DisplayName("Regression: Missing mandatory controls strictly prevent untrusted build execution")
    void shouldPreventBuildExecutionWhenAnyMandatoryControlIsMissingOrPending() {
        // Build status with one mandatory control missing from enforced
        Set<BuildNetworkControl> partialControls = EnumSet.of(
                BuildNetworkControl.ICC_DISABLED,
                BuildNetworkControl.NO_HOST_NETWORKING,
                BuildNetworkControl.ISOLATED_BRIDGE_SUBNET,
                BuildNetworkControl.NO_USER_NETWORK_OVERRIDE,
                BuildNetworkControl.STATIC_DESTINATION_VALIDATION
        );

        Map<BuildNetworkControl, NetworkControlState> states = new HashMap<>();
        for (BuildNetworkControl c : partialControls) {
            states.put(c, NetworkControlState.ENFORCEMENT_VERIFIED);
        }
        // IPV6 and kernel controls omitted / pending
        states.put(BuildNetworkControl.IPV6_EGRESS_FILTERING, NetworkControlState.PENDING_OR_UNAVAILABLE);

        BuildNetworkPolicyStatus status = BuildNetworkPolicyStatus.verified(
                "cicd-build-net",
                "172.23.0.0/16",
                "172.23.0.1",
                true,
                partialControls,
                states,
                List.of("Partial controls test")
        );

        // verified() constructor MUST refuse buildExecutionPermitted when mandatory controls are missing or pending
        assertThat(status.isBuildExecutionPermitted()).isFalse();
        assertThat(status.getState()).isEqualTo("CONFIGURED_PENDING_RUNTIME_ENFORCEMENT");
    }

    @Test
    @DisplayName("Regression: Every unverified mandatory control individually enforces fail-closed rejection")
    void shouldIndividuallyEnforceFailClosedForEveryPendingControl() {
        for (BuildNetworkControl pendingControl : List.of(
                BuildNetworkControl.KERNEL_EGRESS_FIREWALL,
                BuildNetworkControl.CLOUD_METADATA_SINKHOLE,
                BuildNetworkControl.DNS_EGRESS_SINKHOLE,
                BuildNetworkControl.IPV6_EGRESS_FILTERING
        )) {
            Set<BuildNetworkControl> enforced = EnumSet.allOf(BuildNetworkControl.class);
            enforced.remove(pendingControl);

            Map<BuildNetworkControl, NetworkControlState> states = new HashMap<>();
            for (BuildNetworkControl c : enforced) {
                states.put(c, NetworkControlState.ENFORCEMENT_VERIFIED);
            }
            states.put(pendingControl, NetworkControlState.PENDING_OR_UNAVAILABLE);

            BuildNetworkPolicyStatus status = BuildNetworkPolicyStatus.verified(
                    "cicd-build-net",
                    "172.23.0.0/16",
                    "172.23.0.1",
                    true,
                    enforced,
                    states,
                    List.of("Individual pending test for " + pendingControl)
            );

            assertThat(status.isBuildExecutionPermitted())
                    .as("Control %s in PENDING state must prevent build execution", pendingControl)
                    .isFalse();
        }
    }

    @Test
    @DisplayName("Fail-closed security: verifyBuildExecutionPermitted remains strictly false when controls are pending")
    void shouldStrictlyRejectUntrustedBuildsWhenControlsArePending() {
        setupMockNetwork("bridge", Map.of("com.docker.network.bridge.enable_icc", "false"));

        BuildNetworkPolicyStatus status = manager.evaluatePolicyStatus();
        assertThat(status.isBuildExecutionPermitted()).isFalse();

        assertThatThrownBy(() -> manager.verifyBuildExecutionPermitted())
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Build execution rejected by network egress policy");
    }

    @Test
    @DisplayName("Offline daemon: Return unverified status when Docker service is disconnected")
    void shouldReturnUnverifiedWhenDisconnected() {
        when(dockerService.isConnected()).thenReturn(false);

        BuildNetworkPolicyStatus status = manager.evaluatePolicyStatus();
        assertThat(status.getState()).isEqualTo("UNVERIFIED");
        assertThat(status.isBuildExecutionPermitted()).isFalse();
    }

    private void setupMockNetwork(String driver, Map<String, String> options) {
        Network net = mock(Network.class);
        when(net.getId()).thenReturn("net-12345");
        when(net.getName()).thenReturn(properties.getNetworkName());

        ListNetworksCmd listCmd = mock(ListNetworksCmd.class);
        when(dockerClient.listNetworksCmd()).thenReturn(listCmd);
        when(listCmd.withNameFilter(anyString())).thenReturn(listCmd);
        when(listCmd.exec()).thenReturn(List.of(net));

        InspectNetworkCmd inspectCmd = mock(InspectNetworkCmd.class);
        when(dockerClient.inspectNetworkCmd()).thenReturn(inspectCmd);
        when(inspectCmd.withNetworkId(anyString())).thenReturn(inspectCmd);

        Network response = mock(Network.class);
        when(inspectCmd.exec()).thenReturn(response);
        when(response.getDriver()).thenReturn(driver);
        when(response.getOptions()).thenReturn(options);

        Network.Ipam ipam = mock(Network.Ipam.class);
        when(response.getIpam()).thenReturn(ipam);

        Network.Ipam.Config config = mock(Network.Ipam.Config.class);
        when(config.getSubnet()).thenReturn("172.23.0.0/16");
        when(config.getGateway()).thenReturn("172.23.0.1");
        when(ipam.getConfig()).thenReturn(List.of(config));
    }
}
