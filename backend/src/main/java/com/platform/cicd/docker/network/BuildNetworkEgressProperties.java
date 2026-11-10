package com.platform.cicd.docker.network;

import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Server-side configuration properties defining the egress security policy for build networks.
 *
 * <p>Enforces strict egress rules to prevent untrusted build workloads from connecting to:
 * <ul>
 *   <li>RFC1918 private IPv4 ranges (10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16).</li>
 *   <li>Loopback and link-local addresses (127.0.0.0/8, 169.254.0.0/16).</li>
 *   <li>Cloud metadata endpoints (169.254.169.254, 100.100.100.200, metadata.google.internal).</li>
 *   <li>Docker host gateway and host.docker.internal (172.23.0.1, 192.168.65.254).</li>
 *   <li>IPv6 private, loopback, and link-local ranges (::1, fe80::/10, fc00::/7).</li>
 *   <li>Internal platform services (MySQL 3306, Jenkins 8081, Backend 8080).</li>
 * </ul>
 */
@Configuration
@ConfigurationProperties(prefix = "app.docker.network")
@Getter
@Setter
public class BuildNetworkEgressProperties {

    /**
     * Master switch for build network security policy evaluation.
     */
    private boolean enabled = true;

    /**
     * Pinned name of the isolated Docker bridge network for builders.
     */
    private String networkName = "cicd-build-net";

    /**
     * Whether RFC1918 private IPv4 ranges are blocked from egress.
     */
    private boolean blockRfc1918 = true;

    /**
     * Whether loopback (127.0.0.0/8) and IPv4 link-local (169.254.0.0/16) are blocked.
     */
    private boolean blockLoopbackAndLinkLocal = true;

    /**
     * Whether cloud metadata endpoints (169.254.169.254, metadata.google.internal) are blocked.
     */
    private boolean blockCloudMetadata = true;

    /**
     * Whether Docker host endpoints (host.docker.internal, bridge gateway) are blocked.
     */
    private boolean blockDockerHost = true;

    /**
     * Whether restricted IPv6 ranges (::1, fe80::/10, fc00::/7) are blocked.
     */
    private boolean blockRestrictedIpv6 = true;

    /**
     * Whether internal platform ports (3306 MySQL, 8081 Jenkins, 8080 Backend) are blocked.
     */
    private boolean blockInternalPlatformEndpoints = true;

    /**
     * Fail-closed enforcement switch:
     * When true, user build execution is STRICTLY PROHIBITED unless all egress controls
     * (including kernel-level firewalling) are verified as enforced at runtime.
     * Prevents untrusted user builds from executing in dev environments where host firewalling is pending.
     */
    private boolean enforceRuntimeIsolationRequired = true;

    /**
     * Explicit developer override allowing test execution in dev environments when pending controls are documented.
     * Must be false by default in production.
     */
    private boolean allowIncompleteControlsInDev = false;

    /**
     * Set of standard approved external domain suffixes (e.g. github.com, docker.io).
     */
    private Set<String> allowedEgressDomains = new HashSet<>(List.of(
            "github.com",
            "docker.io",
            "docker.com",
            "registry-1.docker.io",
            "auth.docker.io",
            "production.cloudflare.docker.com",
            "maven.apache.org",
            "repo.maven.apache.org",
            "repo1.maven.org",
            "npmjs.org",
            "registry.npmjs.org",
            "pypi.org",
            "files.pythonhosted.org",
            "crates.io",
            "golang.org",
            "pkg.go.dev"
    ));

    /**
     * Pre-defined blocked CIDR ranges.
     */
    public static final List<String> RFC1918_CIDRS = List.of(
            "10.0.0.0/8",
            "172.16.0.0/12",
            "192.168.0.0/16"
    );

    public static final List<String> LINK_LOCAL_AND_LOOPBACK_CIDRS = List.of(
            "127.0.0.0/8",
            "169.254.0.0/16",
            "0.0.0.0/8"
    );

    public static final List<String> CLOUD_METADATA_IPS = List.of(
            "169.254.169.254", // AWS, GCP, Azure, OpenStack
            "100.100.100.200", // Alibaba Cloud
            "169.254.169.250", // Oracle Cloud metadata
            "169.254.169.251",
            "169.254.169.253"
    );

    public static final Set<String> CLOUD_METADATA_HOSTNAMES = Set.of(
            "metadata.google.internal",
            "metadata",
            "instance-data"
    );

    public static final Set<String> DOCKER_HOST_HOSTNAMES = Set.of(
            "host.docker.internal",
            "gateway.docker.internal",
            "kubernetes.docker.internal"
    );

    public static final Set<Integer> INTERNAL_PLATFORM_PORTS = Set.of(
            3306, // MySQL
            8081, // Jenkins
            8080, // Spring Boot Backend
            9000, // SonarQube / MinIO
            5432, // PostgreSQL
            6379, // Redis
            9092  // Kafka
    );

    public static final List<String> RESTRICTED_IPV6_CIDRS = List.of(
            "::1/128",    // IPv6 Loopback
            "fe80::/10",   // IPv6 Link-Local
            "fc00::/7",    // IPv6 Unique Local Address (ULA / Private)
            "::ffff:0:0/96"// IPv4-mapped IPv6
    );

    @PostConstruct
    public void init() {
        if (enabled) {
            validate();
        }
    }

    /**
     * Validates that egress security rules are not disabled insecurely.
     *
     * @throws SecurityException if an essential block rule is disabled while enabled=true
     */
    public void validate() {
        if (!enabled) {
            return;
        }
        if (!blockRfc1918) {
            throw new SecurityException("Disabling RFC1918 private network blocking is strictly prohibited");
        }
        if (!blockLoopbackAndLinkLocal) {
            throw new SecurityException("Disabling loopback and link-local blocking is strictly prohibited");
        }
        if (!blockCloudMetadata) {
            throw new SecurityException("Disabling cloud metadata endpoint blocking is strictly prohibited");
        }
        if (!blockDockerHost) {
            throw new SecurityException("Disabling Docker host endpoint blocking is strictly prohibited");
        }
        if (!blockRestrictedIpv6) {
            throw new SecurityException("Disabling restricted IPv6 blocking is strictly prohibited");
        }
        if (!blockInternalPlatformEndpoints) {
            throw new SecurityException("Disabling internal platform endpoint blocking is strictly prohibited");
        }
        if (networkName == null || networkName.isBlank()) {
            throw new IllegalArgumentException("Build network name cannot be null or blank");
        }
    }
}

