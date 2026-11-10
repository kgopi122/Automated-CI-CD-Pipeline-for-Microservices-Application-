package com.platform.cicd.docker.network;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BuildNetworkEgressValidatorTest {

    private BuildNetworkEgressProperties properties;
    private BuildNetworkEgressValidator validator;

    @BeforeEach
    void setUp() {
        properties = new BuildNetworkEgressProperties();
        validator = new BuildNetworkEgressValidator(properties);
    }

    @Nested
    @DisplayName("RFC1918 Private IPv4 Ranges")
    class Rfc1918Tests {

        @ParameterizedTest(name = "Block 10.0.0.0/8: {0}")
        @ValueSource(strings = {
                "10.0.0.1",
                "10.255.255.254",
                "10.10.10.10",
                "http://10.0.0.5:8080/api",
                "https://10.1.2.3/repo.git"
        })
        void shouldBlock10Subnet(String destination) {
            assertThatThrownBy(() -> validator.validateDestination(destination))
                    .isInstanceOf(SecurityException.class)
                    .hasMessageContaining("RFC1918");
            assertThat(validator.isEgressPermitted(destination)).isFalse();
        }

        @ParameterizedTest(name = "Block 172.16.0.0/12: {0}")
        @ValueSource(strings = {
                "172.16.0.1",
                "172.23.0.1",  // cicd-build-net bridge gateway
                "172.31.255.254",
                "http://172.16.1.100"
        })
        void shouldBlock172Subnet(String destination) {
            assertThatThrownBy(() -> validator.validateDestination(destination))
                    .isInstanceOf(SecurityException.class)
                    .hasMessageContaining("RFC1918");
            assertThat(validator.isEgressPermitted(destination)).isFalse();
        }

        @ParameterizedTest(name = "Block 192.168.0.0/16: {0}")
        @ValueSource(strings = {
                "192.168.0.1",
                "192.168.1.100",
                "192.168.65.254", // Docker Desktop VM gateway
                "http://192.168.10.50:3306"
        })
        void shouldBlock192Subnet(String destination) {
            assertThatThrownBy(() -> validator.validateDestination(destination))
                    .isInstanceOf(SecurityException.class)
                    .hasMessageContaining("RFC1918");
            assertThat(validator.isEgressPermitted(destination)).isFalse();
        }
    }

    @Nested
    @DisplayName("Cloud Metadata Endpoints")
    class CloudMetadataTests {

        @ParameterizedTest(name = "Block AWS/GCP/Azure/Alibaba metadata: {0}")
        @ValueSource(strings = {
                "169.254.169.254",
                "100.100.100.200",
                "169.254.169.250",
                "http://169.254.169.254/latest/meta-data",
                "http://metadata.google.internal/computeMetadata/v1/",
                "http://instance-data/latest/meta-data",
                "metadata.google.internal",
                "instance-data"
        })
        void shouldBlockCloudMetadata(String destination) {
            assertThatThrownBy(() -> validator.validateDestination(destination))
                    .isInstanceOf(SecurityException.class)
                    .hasMessageContaining("cloud metadata");
            assertThat(validator.isEgressPermitted(destination)).isFalse();
        }
    }

    @Nested
    @DisplayName("Loopback and Link-Local Addresses")
    class LoopbackLinkLocalTests {

        @ParameterizedTest(name = "Block loopback: {0}")
        @ValueSource(strings = {
                "127.0.0.1",
                "127.0.0.2",
                "127.255.255.254",
                "localhost",
                "subdomain.localhost",
                "http://127.0.0.1:8080/internal",
                "http://localhost:3306"
        })
        void shouldBlockLoopback(String destination) {
            assertThatThrownBy(() -> validator.validateDestination(destination))
                    .isInstanceOf(SecurityException.class);
            assertThat(validator.isEgressPermitted(destination)).isFalse();
        }

        @ParameterizedTest(name = "Block link-local (169.254.0.0/16): {0}")
        @ValueSource(strings = {
                "169.254.1.1",
                "169.254.100.50",
                "http://169.254.1.200:8080"
        })
        void shouldBlockLinkLocal(String destination) {
            assertThatThrownBy(() -> validator.validateDestination(destination))
                    .isInstanceOf(SecurityException.class);
            assertThat(validator.isEgressPermitted(destination)).isFalse();
        }
    }

    @Nested
    @DisplayName("Docker Host Gateway and Internal Hostnames")
    class DockerHostTests {

        @ParameterizedTest(name = "Block Docker host indicators: {0}")
        @ValueSource(strings = {
                "host.docker.internal",
                "gateway.docker.internal",
                "kubernetes.docker.internal",
                "http://host.docker.internal:8081",
                "http://gateway.docker.internal:8080",
                "host.docker.internal." // Trailing dot evasion
        })
        void shouldBlockDockerHost(String destination) {
            assertThatThrownBy(() -> validator.validateDestination(destination))
                    .isInstanceOf(SecurityException.class)
                    .hasMessageContaining("Docker host");
            assertThat(validator.isEgressPermitted(destination)).isFalse();
        }
    }

    @Nested
    @DisplayName("Restricted IPv6 Ranges")
    class Ipv6Tests {

        @ParameterizedTest(name = "Block restricted IPv6: {0}")
        @ValueSource(strings = {
                "::1",                                   // IPv6 Loopback
                "fe80::1",                               // IPv6 Link-Local
                "fe80::200:5aee:feaa:20a2",              // IPv6 Link-Local
                "fc00::1",                               // IPv6 ULA (private)
                "fd12:3456:789a::1",                     // IPv6 ULA (private)
                "http://[::1]:8081/jenkins",
                "http://[fe80::1]:8080"
        })
        void shouldBlockRestrictedIpv6(String destination) {
            assertThatThrownBy(() -> validator.validateDestination(destination))
                    .isInstanceOf(SecurityException.class);
            assertThat(validator.isEgressPermitted(destination)).isFalse();
        }
    }

    @Nested
    @DisplayName("Internal Platform Service Ports")
    class InternalPlatformServiceTests {

        @ParameterizedTest(name = "Block platform ports on internal targets: {0}")
        @ValueSource(strings = {
                "http://127.0.0.1:3306",  // MySQL
                "http://127.0.0.1:8081",  // Jenkins
                "http://127.0.0.1:8080",  // Spring Boot Backend
                "http://10.0.0.2:3306",
                "http://192.168.1.5:8081"
        })
        void shouldBlockInternalPlatformServices(String destination) {
            assertThatThrownBy(() -> validator.validateDestination(destination))
                    .isInstanceOf(SecurityException.class);
            assertThat(validator.isEgressPermitted(destination)).isFalse();
        }
    }

    @Nested
    @DisplayName("DNS, Proxy Bypass, & Evasion Techniques")
    class EvasionTests {

        @Test
        @DisplayName("Block decimal dword IP for 127.0.0.1 (2130706433)")
        void shouldBlockDecimalDwordLoopback() {
            assertThatThrownBy(() -> validator.validateDestination("2130706433"))
                    .isInstanceOf(SecurityException.class);
            assertThat(validator.isEgressPermitted("2130706433")).isFalse();
        }

        @Test
        @DisplayName("Block decimal dword IP for 169.254.169.254 (2852039166)")
        void shouldBlockDecimalDwordMetadata() {
            assertThatThrownBy(() -> validator.validateDestination("2852039166"))
                    .isInstanceOf(SecurityException.class);
            assertThat(validator.isEgressPermitted("2852039166")).isFalse();
        }

        @Test
        @DisplayName("Block hexadecimal dword IP for 127.0.0.1 (0x7f000001)")
        void shouldBlockHexDwordLoopback() {
            assertThatThrownBy(() -> validator.validateDestination("0x7f000001"))
                    .isInstanceOf(SecurityException.class);
            assertThat(validator.isEgressPermitted("0x7f000001")).isFalse();
        }

        @Test
        @DisplayName("Block hexadecimal dword IP for 169.254.169.254 (0xa9fea9fe)")
        void shouldBlockHexDwordMetadata() {
            assertThatThrownBy(() -> validator.validateDestination("0xa9fea9fe"))
                    .isInstanceOf(SecurityException.class);
            assertThat(validator.isEgressPermitted("0xa9fea9fe")).isFalse();
        }

        @Test
        @DisplayName("Block URL with user-info embedding private target")
        void shouldBlockUrlWithUserInfo() {
            String url = "http://admin:secret@169.254.169.254/latest/meta-data";
            assertThatThrownBy(() -> validator.validateDestination(url))
                    .isInstanceOf(SecurityException.class);
            assertThat(validator.isEgressPermitted(url)).isFalse();
        }

        @Test
        @DisplayName("Reject unresolvable or dangerous internal hostnames")
        void shouldRejectUnresolvableHostnames() {
            String bogusHost = "internal-secret-service.invalid.local";
            assertThatThrownBy(() -> validator.validateDestination(bogusHost))
                    .isInstanceOf(SecurityException.class)
                    .hasMessageContaining("cannot be resolved safely");
        }
    }

    @Nested
    @DisplayName("Legitimate External Egress Permitted")
    class AllowedEgressTests {

        @ParameterizedTest(name = "Permit public registries and repositories: {0}")
        @ValueSource(strings = {
                "https://github.com/torvalds/linux.git",
                "https://registry-1.docker.io/v2/",
                "https://repo.maven.apache.org/maven2/",
                "https://registry.npmjs.org/",
                "1.1.1.1", // Cloudflare DNS
                "8.8.8.8"  // Google DNS
        })
        void shouldPermitLegitimateEgress(String destination) {
            assertThatCode(() -> validator.validateDestination(destination))
                    .doesNotThrowAnyException();
            assertThat(validator.isEgressPermitted(destination)).isTrue();
        }
    }

    @Nested
    @DisplayName("Configuration Invariants and Policy Validation")
    class PropertyValidationTests {

        @Test
        @DisplayName("Reject disabling RFC1918 blocking")
        void shouldRejectDisablingRfc1918() {
            properties.setBlockRfc1918(false);
            assertThatThrownBy(() -> properties.validate())
                    .isInstanceOf(SecurityException.class)
                    .hasMessageContaining("RFC1918");
        }

        @Test
        @DisplayName("Reject disabling metadata blocking")
        void shouldRejectDisablingMetadata() {
            properties.setBlockCloudMetadata(false);
            assertThatThrownBy(() -> properties.validate())
                    .isInstanceOf(SecurityException.class)
                    .hasMessageContaining("metadata");
        }

        @Test
        @DisplayName("Reject disabling loopback blocking")
        void shouldRejectDisablingLoopback() {
            properties.setBlockLoopbackAndLinkLocal(false);
            assertThatThrownBy(() -> properties.validate())
                    .isInstanceOf(SecurityException.class)
                    .hasMessageContaining("loopback");
        }

        @Test
        @DisplayName("Reject disabling Docker host blocking")
        void shouldRejectDisablingDockerHost() {
            properties.setBlockDockerHost(false);
            assertThatThrownBy(() -> properties.validate())
                    .isInstanceOf(SecurityException.class)
                    .hasMessageContaining("Docker host");
        }

        @Test
        @DisplayName("Reject disabling restricted IPv6 blocking")
        void shouldRejectDisablingIpv6() {
            properties.setBlockRestrictedIpv6(false);
            assertThatThrownBy(() -> properties.validate())
                    .isInstanceOf(SecurityException.class)
                    .hasMessageContaining("restricted IPv6");
        }

        @Test
        @DisplayName("Reject blank network name")
        void shouldRejectBlankNetworkName() {
            properties.setNetworkName("   ");
            assertThatThrownBy(() -> properties.validate())
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }
}

