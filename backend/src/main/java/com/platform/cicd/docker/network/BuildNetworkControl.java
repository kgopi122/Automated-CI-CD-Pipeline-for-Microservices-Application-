package com.platform.cicd.docker.network;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * Enumeration of security controls comprising the Build Network Egress Isolation architecture.
 *
 * <p>Each control represents a distinct network isolation layer, categorized as either:
 * <ul>
 *   <li><strong>ENFORCED:</strong> Guaranteed by backend invariants, configuration validation,
 *       and Docker engine bridge parameters in the current runtime environment.</li>
 *   <li><strong>PENDING:</strong> Requires host Linux kernel packet filtering (iptables/nftables),
 *       DNS sinkholing, or eBPF routing rules which are pending Linux production deployment and
 *       are constrained in Docker Desktop WSL2 environments.</li>
 * </ul>
 */
@Getter
@RequiredArgsConstructor
public enum BuildNetworkControl {

    /**
     * Inter-container bridge communication is strictly disabled on cicd-build-net (enable_icc=false).
     * Prevents peer-to-peer lateral movement between concurrent tenant build containers on the same bridge.
     */
    ICC_DISABLED(
            "Inter-Container Bridge Communication Disabled (icc=false)",
            true,
            "Enforced via Docker bridge network driver option com.docker.network.bridge.enable_icc=false"
    ),

    /**
     * Host networking mode is strictly prohibited for builder containers.
     * Prevents build containers from attaching directly to host network interfaces or loopback.
     */
    NO_HOST_NETWORKING(
            "Host Networking Prohibition",
            true,
            "Enforced by DockerBuilderProperties, BuildKitProperties, and container runtime validation"
    ),

    /**
     * Dedicated bridge subnet configuration (cicd-build-net) segregated from default docker0 bridge.
     * Configures a dedicated subnet allocation only; does NOT provide host or external network isolation on its own.
     */
    ISOLATED_BRIDGE_SUBNET(
            "Dedicated Bridge Subnet Configuration",
            true,
            "Configures dedicated Docker bridge subnet cicd-build-net (172.23.0.0/16); subnet separation alone does not prove host or external network isolation"
    ),

    /**
     * User build requests are strictly prohibited from configuring network modes, port bindings, or custom DNS.
     * Structurally enforced across the complete API-to-Docker execution path: API DTOs, DockerBuildRequest,
     * DockerBuildValidationService, and BuildKitRuntimeManager parameters.
     */
    NO_USER_NETWORK_OVERRIDE(
            "User Network Parameter Tampering Prevention",
            true,
            "Structurally enforced across the complete API-to-Docker execution path (DTO boundaries, DockerBuildValidationService, HostConfig)"
    ),

    /**
     * Pre-build static validation of URLs, repository clones, and dependencies against the egress policy.
     */
    STATIC_DESTINATION_VALIDATION(
            "Pre-Build Static Destination Egress Validation",
            true,
            "Enforced by BuildNetworkEgressValidator anti-SSRF and CIDR policy evaluation"
    ),

    /**
     * Kernel-level egress firewall (iptables/nftables) filtering on FORWARD/OUTPUT chains
     * to drop packets destined for RFC1918 private ranges, loopback, and link-local.
     */
    KERNEL_EGRESS_FIREWALL(
            "Kernel-Level Egress Firewall (RFC1918 / Private Subnet Drop)",
            false,
            "Pending: Requires host Linux iptables/nftables FORWARD chain rules; constrained on Docker Desktop WSL2"
    ),

    /**
     * Gateway/host-level blocking of cloud metadata endpoints (169.254.169.254, 100.100.100.200).
     */
    CLOUD_METADATA_SINKHOLE(
            "Cloud Metadata Endpoint Sinkhole / Drop",
            false,
            "Pending: Requires host route blackhole or iptables drop for 169.254.169.254 / metadata.google.internal"
    ),

    /**
     * Upstream DNS sinkholing preventing resolution of host.docker.internal and internal platform hostnames.
     */
    DNS_EGRESS_SINKHOLE(
            "DNS Egress Sinkholing (host.docker.internal / internal services)",
            false,
            "Pending: Requires dedicated CoreDNS/dnsmasq forwarder for build network"
    ),

    /**
     * IPv6 packet filtering or disabling on the build network interface to prevent IPv6 bypass.
     * Classified as PENDING_OR_UNAVAILABLE because no active IPv6 packet filtering rules or interface-level drops exist on Docker Desktop WSL2.
     */
    IPV6_EGRESS_FILTERING(
            "IPv6 Egress Filtering / Protocol Disabling",
            false,
            "Pending: Requires host ip6tables/nftables drop or interface-level disable_ipv6=1; unverified on Docker Desktop WSL2"
    );

    private final String description;
    private final boolean enforcedLocally;
    private final String enforcementMechanism;
}

