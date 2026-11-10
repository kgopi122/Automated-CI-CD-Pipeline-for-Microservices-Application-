package com.platform.cicd.docker.network;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigInteger;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Validates egress destinations (IP addresses, hostnames, and URIs) against the secure build network egress policy.
 *
 * <p>Enforces strict egress boundaries to prevent SSRF, DNS rebinding, proxy bypass, and lateral network attacks
 * originating from untrusted build workloads or build configuration parameters.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class BuildNetworkEgressValidator {

    private final BuildNetworkEgressProperties properties;

    private static final Pattern NUMERIC_DWORD_PATTERN = Pattern.compile("^\\d{1,10}$");
    private static final Pattern HEX_DWORD_PATTERN = Pattern.compile("^0x[0-9a-fA-F]{1,8}$");

    /**
     * Validates whether a destination is permitted for egress.
     *
     * @param destination destination string (URL, hostname, host:port, or raw IP)
     * @throws SecurityException if destination violates egress policies
     * @throws IllegalArgumentException if destination is null or malformed
     */
    public void validateDestination(String destination) {
        if (!properties.isEnabled()) {
            return;
        }
        if (destination == null || destination.isBlank()) {
            throw new IllegalArgumentException("Destination cannot be null or blank");
        }

        String target = destination.trim();
        String host = extractHost(target);
        int port = extractPort(target);

        if (host == null || host.isBlank()) {
            throw new IllegalArgumentException("Unable to extract host from destination: " + destination);
        }

        host = host.toLowerCase(Locale.ROOT);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }
        if (host.endsWith(".")) {
            host = host.substring(0, host.length() - 1);
        }

        // 1. Hostname checks (Metadata & Docker host indicators)
        if (properties.isBlockCloudMetadata() && isCloudMetadataHostname(host)) {
            throw new SecurityException("Egress blocked: Destination [" + host + "] is a cloud metadata endpoint");
        }

        if (properties.isBlockDockerHost() && isDockerHostHostname(host)) {
            throw new SecurityException("Egress blocked: Destination [" + host + "] targets the Docker host gateway");
        }

        if ("localhost".equalsIgnoreCase(host) || host.endsWith(".localhost")) {
            throw new SecurityException("Egress blocked: Destination [" + host + "] targets localhost loopback");
        }

        // 2. Resolve or parse IP addresses
        InetAddress[] addresses = resolveAddresses(host);

        for (InetAddress addr : addresses) {
            validateAddress(addr, port, host);
        }
    }

    /**
     * Checks if a destination is permitted without throwing an exception.
     *
     * @param destination destination string
     * @return true if permitted, false if blocked
     */
    public boolean isEgressPermitted(String destination) {
        try {
            validateDestination(destination);
            return true;
        } catch (Exception e) {
            log.debug("Egress destination rejected [{}]: {}", destination, e.getMessage());
            return false;
        }
    }

    /**
     * Validates a single resolved InetAddress against all active egress policies.
     */
    public void validateAddress(InetAddress addr, int port, String originalHost) {
        byte[] bytes = addr.getAddress();

        // 1. Cloud metadata endpoints
        if (properties.isBlockCloudMetadata() && isCloudMetadataAddress(addr)) {
            throw new SecurityException("Egress blocked: IP address [" + addr.getHostAddress()
                    + "] is a cloud metadata endpoint");
        }

        // 2. Loopback and link-local addresses
        if (properties.isBlockLoopbackAndLinkLocal()) {
            if (addr.isLoopbackAddress() || isLoopbackAddress(addr)) {
                throw new SecurityException("Egress blocked: IP address [" + addr.getHostAddress()
                        + "] is a loopback address");
            }
            if (addr.isLinkLocalAddress() || isLinkLocalAddress(addr)) {
                throw new SecurityException("Egress blocked: IP address [" + addr.getHostAddress()
                        + "] is an IPv4/IPv6 link-local address");
            }
        }

        // 3. RFC1918 Private IPv4 ranges
        if (properties.isBlockRfc1918() && isRfc1918(addr)) {
            throw new SecurityException("Egress blocked: IP address [" + addr.getHostAddress()
                    + "] belongs to RFC1918 private network space");
        }

        // 4. Restricted IPv6 ranges
        if (properties.isBlockRestrictedIpv6() && isRestrictedIpv6(addr)) {
            throw new SecurityException("Egress blocked: IPv6 address [" + addr.getHostAddress()
                    + "] belongs to restricted IPv6 ranges (Loopback / Link-Local / ULA)");
        }

        // 5. Internal platform service ports
        if (properties.isBlockInternalPlatformEndpoints() && port > 0) {
            if (BuildNetworkEgressProperties.INTERNAL_PLATFORM_PORTS.contains(port)) {
                if (isPrivateOrLocal(addr)) {
                    throw new SecurityException("Egress blocked: Port [" + port
                            + "] on internal target [" + addr.getHostAddress() + "] targets platform infrastructure");
                }
            }
        }
    }

    /**
     * Determines whether an address is within RFC1918 private IPv4 ranges.
     */
    public boolean isRfc1918(InetAddress addr) {
        if (addr.getAddress().length != 4) {
            return false;
        }
        for (String cidr : BuildNetworkEgressProperties.RFC1918_CIDRS) {
            if (matchesCidr(addr, cidr)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Determines whether an address is a cloud metadata endpoint.
     */
    public boolean isCloudMetadataAddress(InetAddress addr) {
        String ip = addr.getHostAddress();
        for (String metaIp : BuildNetworkEgressProperties.CLOUD_METADATA_IPS) {
            if (metaIp.equalsIgnoreCase(ip)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Determines whether an address is an IPv4 or IPv6 loopback address.
     */
    public boolean isLoopbackAddress(InetAddress addr) {
        if (addr.isLoopbackAddress()) {
            return true;
        }
        byte[] bytes = addr.getAddress();
        if (bytes.length == 4) {
            return (bytes[0] & 0xFF) == 127 || (bytes[0] & 0xFF) == 0;
        } else if (bytes.length == 16) {
            return matchesCidr(addr, "::1/128");
        }
        return false;
    }

    /**
     * Determines whether an address is link-local (169.254.0.0/16 or fe80::/10).
     */
    public boolean isLinkLocalAddress(InetAddress addr) {
        if (addr.isLinkLocalAddress()) {
            return true;
        }
        byte[] bytes = addr.getAddress();
        if (bytes.length == 4) {
            return (bytes[0] & 0xFF) == 169 && (bytes[1] & 0xFF) == 254;
        } else if (bytes.length == 16) {
            return matchesCidr(addr, "fe80::/10");
        }
        return false;
    }

    /**
     * Determines whether an address is a restricted IPv6 address (::1, fe80::/10, fc00::/7, IPv4-mapped).
     */
    public boolean isRestrictedIpv6(InetAddress addr) {
        if (addr.getAddress().length != 16) {
            return false;
        }
        for (String cidr : BuildNetworkEgressProperties.RESTRICTED_IPV6_CIDRS) {
            if (matchesCidr(addr, cidr)) {
                return true;
            }
        }
        return false;
    }

    public boolean isCloudMetadataHostname(String hostname) {
        return BuildNetworkEgressProperties.CLOUD_METADATA_HOSTNAMES.contains(hostname);
    }

    public boolean isDockerHostHostname(String hostname) {
        return BuildNetworkEgressProperties.DOCKER_HOST_HOSTNAMES.contains(hostname);
    }

    private boolean isPrivateOrLocal(InetAddress addr) {
        return isRfc1918(addr) || isLoopbackAddress(addr) || isLinkLocalAddress(addr) || isRestrictedIpv6(addr);
    }

    /**
     * Evaluates whether an InetAddress matches a given CIDR block.
     * Uses BigInteger representation for robust, unified IPv4 and IPv6 evaluation.
     */
    public static boolean matchesCidr(InetAddress addr, String cidr) {
        try {
            int slashIdx = cidr.indexOf('/');
            if (slashIdx < 0) {
                InetAddress targetAddr = InetAddress.getByName(cidr);
                return addr.equals(targetAddr);
            }
            String networkStr = cidr.substring(0, slashIdx);
            int prefix = Integer.parseInt(cidr.substring(slashIdx + 1));

            InetAddress netAddr = InetAddress.getByName(networkStr);
            byte[] addrBytes = addr.getAddress();
            byte[] netBytes = netAddr.getAddress();

            if (addrBytes.length != netBytes.length) {
                return false;
            }

            int totalBits = addrBytes.length * 8;
            if (prefix < 0 || prefix > totalBits) {
                return false;
            }

            BigInteger addrInt = new BigInteger(1, addrBytes);
            BigInteger netInt = new BigInteger(1, netBytes);

            if (prefix == 0) {
                return true;
            }

            BigInteger mask = BigInteger.valueOf(-1)
                    .shiftLeft(totalBits - prefix)
                    .and(BigInteger.ONE.shiftLeft(totalBits).subtract(BigInteger.ONE));

            return addrInt.and(mask).equals(netInt.and(mask));
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Resolves the host or parses dword/hex IP evasions.
     */
    private InetAddress[] resolveAddresses(String host) {
        // Strip IPv6 enclosing brackets if present
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
        }

        // Check for numeric decimal dword IP (e.g. 2130706433 -> 127.0.0.1)
        if (NUMERIC_DWORD_PATTERN.matcher(host).matches()) {
            try {
                long val = Long.parseLong(host);
                if (val >= 0 && val <= 4294967295L) {
                    byte[] bytes = new byte[]{
                            (byte) ((val >> 24) & 0xFF),
                            (byte) ((val >> 16) & 0xFF),
                            (byte) ((val >> 8) & 0xFF),
                            (byte) (val & 0xFF)
                    };
                    return new InetAddress[]{InetAddress.getByAddress(bytes)};
                }
            } catch (Exception ignored) {}
        }

        // Check for hexadecimal dword IP (e.g. 0x7f000001 -> 127.0.0.1)
        if (HEX_DWORD_PATTERN.matcher(host).matches()) {
            try {
                long val = Long.parseLong(host.substring(2), 16);
                if (val >= 0 && val <= 4294967295L) {
                    byte[] bytes = new byte[]{
                            (byte) ((val >> 24) & 0xFF),
                            (byte) ((val >> 16) & 0xFF),
                            (byte) ((val >> 8) & 0xFF),
                            (byte) (val & 0xFF)
                    };
                    return new InetAddress[]{InetAddress.getByAddress(bytes)};
                }
            } catch (Exception ignored) {}
        }

        // Check if direct IPv6 literal
        if (host.contains(":")) {
            try {
                return new InetAddress[]{InetAddress.getByName(host)};
            } catch (Exception ignored) {}
        }

        try {
            return InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            // If hostname is unresolvable at audit time, try treating as raw byte literal
            try {
                return new InetAddress[]{InetAddress.getByName(host)};
            } catch (UnknownHostException ex) {
                // Host cannot be resolved; reject as unresolvable / potential SSRF risk
                throw new SecurityException("Egress blocked: Destination host [" + host + "] cannot be resolved safely");
            }
        }
    }

    /**
     * Extracts hostname from a URI or host:port string.
     */
    public static String extractHost(String destination) {
        if (destination == null || destination.isBlank()) {
            return null;
        }
        String s = destination.trim();
        try {
            if (s.contains("://")) {
                URI uri = URI.create(s);
                String h = uri.getHost();
                if (h != null && h.startsWith("[") && h.endsWith("]")) {
                    h = h.substring(1, h.length() - 1);
                }
                return h;
            }
        } catch (Exception ignored) {}

        // Handle host:port or [ipv6]:port
        if (s.startsWith("[")) {
            int closeBracket = s.indexOf(']');
            if (closeBracket > 0) {
                return s.substring(1, closeBracket);
            }
        }

        int colonIdx = s.indexOf(':');
        if (colonIdx > 0 && !s.contains("/")) {
            return s.substring(0, colonIdx);
        }

        int slashIdx = s.indexOf('/');
        if (slashIdx > 0) {
            return s.substring(0, slashIdx);
        }

        return s;
    }

    /**
     * Extracts port from a URI or host:port string. Returns -1 if no port specified.
     */
    public static int extractPort(String destination) {
        if (destination == null || destination.isBlank()) {
            return -1;
        }
        String s = destination.trim();
        try {
            if (s.contains("://")) {
                URI uri = URI.create(s);
                return uri.getPort();
            }
        } catch (Exception ignored) {}

        if (s.startsWith("[")) {
            int closeBracket = s.indexOf(']');
            if (closeBracket > 0 && s.length() > closeBracket + 1 && s.charAt(closeBracket + 1) == ':') {
                try {
                    return Integer.parseInt(s.substring(closeBracket + 2));
                } catch (NumberFormatException ignored) {}
            }
            return -1;
        }

        int colonIdx = s.lastIndexOf(':');
        if (colonIdx > 0 && !s.contains("/")) {
            try {
                return Integer.parseInt(s.substring(colonIdx + 1));
            } catch (NumberFormatException ignored) {}
        }

        return -1;
    }
}

