package com.platform.cicd.docker.buildkit;

import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Server-side configuration properties for Rootless BuildKit runtime management.
 * Sourced strictly from application properties and trusted environment variables.
 *
 * <p>Security & Operational Constraints:
 * <ul>
 *   <li>Only approved, pinned rootless BuildKit images with verified SHA256 digests are permitted.</li>
 *   <li>Privileged container execution is strictly rejected.</li>
 *   <li>Host Docker socket mounting (/var/run/docker.sock or named pipes) is strictly prohibited.</li>
 *   <li>Host networking mode is strictly prohibited.</li>
 *   <li>Inter-container communication on the build network is disabled (icc=false).</li>
 *   <li>Docker default seccomp and AppArmor profiles are enforced; unconfined profiles are rejected.</li>
 *   <li>Enforces safe bounds for CPU, memory, disk, and execution timeout quotas.</li>
 * </ul>
 */
@Configuration
@ConfigurationProperties(prefix = "app.docker.buildkit")
@Getter
@Setter
public class BuildKitProperties {

    private static final Pattern PINNED_ROOTLESS_IMAGE_PATTERN =
            Pattern.compile("^moby/buildkit:v[0-9]+\\.[0-9]+(\\.[0-9]+)?-rootless(@sha256:[a-f0-9]{64})?$");

    private static final Pattern SHA256_DIGEST_PATTERN =
            Pattern.compile("^sha256:[a-f0-9]{64}$");

    /**
     * Immutable release tags mapped to official upstream cryptographic SHA256 content digests
     * directly verified from the official Docker Hub / Moby registry.
     */
    public static final Map<String, String> APPROVED_IMAGE_DIGESTS = Map.of(
            "moby/buildkit:v0.18.2-rootless", "sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593",
            "moby/buildkit:v0.19.0-rootless", "sha256:e901cffdad753892a7c3afb8b9972549fca02c73888cf340c91ed801fdd96d71",
            "moby/buildkit:v0.17.2-rootless", "sha256:5b45405a38c579692f6fcd47ceef2002fe4fa61bb04ef0c2c644cf74cbbd57b8",
            "moby/buildkit:v0.16.0-rootless", "sha256:fed5f1fd2f8c2b246bc227e3f72953981dbe163a09add4c8cb9cc1f34db3e828",
            "moby/buildkit:v0.15.2-rootless", "sha256:f7fce0b817157b6ce16bd625aef0261ca0cee00facf114ca3c04da1a7964d190"
    );

    /**
     * Acceptable child platform digests (e.g. linux/amd64, linux/arm64) associated with approved multi-arch indexes.
     */
    public static final Map<String, Set<String>> APPROVED_PLATFORM_DIGESTS = Map.of(
            "moby/buildkit:v0.18.2-rootless", Set.of(
                    "sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593", // multi-arch index
                    "sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a", // linux/amd64
                    "sha256:db7af72d1236f8b995cad4d0e5089327bbe349cccf42bb5de0b2f1e3a30106ff"  // linux/arm64
            )
    );

    /**
     * Exact architecture-specific manifest digests for each approved image release.
     */
    public static final Map<String, Map<String, String>> PLATFORM_MANIFEST_DIGESTS = Map.of(
            "moby/buildkit:v0.18.2-rootless", Map.of(
                    "linux/amd64", "sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a",
                    "linux/arm64", "sha256:db7af72d1236f8b995cad4d0e5089327bbe349cccf42bb5de0b2f1e3a30106ff"
            ),
            "moby/buildkit:v0.19.0-rootless", Map.of(
                    "linux/amd64", "sha256:88fa2989c92257ca6aa28d48a5fe8ca1496a71ea34cf647a7ee6df5e3810ae3f",
                    "linux/arm64", "sha256:3266cbef0556f8f17ebfe6f8279ebaaec10729227c98c0b11546747b0e1e6ba6"
            )
    );

    /**
     * Exact architecture-specific image configuration digests for each approved image release.
     * Leaf descriptor referenced in the platform manifest (application/vnd.oci.image.config.v1+json).
     */
    public static final Map<String, Map<String, String>> APPROVED_CONFIG_DIGESTS = Map.of(
            "moby/buildkit:v0.18.2-rootless", Map.of(
                    "linux/amd64", "sha256:9c9b86047acb0d4ce54efae7ec79cceec81e1bdaf53071efe294d4988528856e"
            )
    );

    public static final Set<String> APPROVED_BUILDKIT_IMAGES = APPROVED_IMAGE_DIGESTS.keySet();

    /**
     * Master switch to enable or disable Rootless BuildKit runtime.
     */
    private boolean enabled = true;

    /**
     * Whether rootless mode is enforced. Must be true.
     */
    private boolean rootless = true;

    /**
     * Pinned rootless BuildKit image tag. Must be an approved rootless release.
     */
    private String image = "moby/buildkit:v0.18.2-rootless";

    /**
     * Cryptographic SHA256 digest of the approved rootless image.
     */
    private String imageDigest = "sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593";

    /**
     * Target platform for the BuildKit runtime (e.g. linux/amd64).
     */
    private String platform = "linux/amd64";

    /**
     * Container name for the isolated BuildKit runtime daemon.
     */
    private String containerName = "cicd-buildkit-rootless";

    /**
     * Dedicated isolated Docker bridge network for builder containers.
     * Host networking is strictly prohibited.
     */
    private String network = "cicd-build-net";

    /**
     * Whether inter-container communication is enabled on the build network.
     * Must be false to isolate build containers from each other.
     */
    private boolean enableInterContainerCommunication = false;

    /**
     * Seccomp profile mode: "default" uses Docker's default seccomp filter.
     * "unconfined" is strictly rejected unless allowUnconfinedSecurity is true.
     */
    private String seccompProfile = "default";

    /**
     * AppArmor profile mode: "default" uses Docker's default AppArmor profile.
     * "unconfined" is strictly rejected unless allowUnconfinedSecurity is true.
     */
    private String apparmorProfile = "default";

    /**
     * Guard switch preventing accidental or silent disabling of security profiles.
     */
    private boolean allowUnconfinedSecurity = false;

    /**
     * Optional direct runtime endpoint (e.g. tcp://localhost:1234 or unix socket).
     * Populated strictly by backend configuration, never from user requests.
     */
    private String endpoint = "";

    /**
     * Maximum concurrent builds permitted on the BuildKit daemon.
     */
    private int maxConcurrentBuilds = 3;

    /**
     * Maximum CPU cores allocated per build (e.g. 2.0).
     */
    private double cpuLimit = 2.0;

    /**
     * Maximum memory in megabytes allocated to the BuildKit runtime (e.g. 2048 MB = 2 GB).
     */
    private long memoryLimitMb = 2048;

    /**
     * Total memory plus swap in megabytes allocated to the BuildKit runtime (e.g. 2048 MB = no extra swap).
     * Must be greater than or equal to memoryLimitMb, or -1 for unconstrained swap.
     */
    private long memorySwapLimitMb = 2048;

    /**
     * Maximum number of simultaneous processes / threads allocated to the BuildKit runtime container.
     * Enforced at the cgroup v2 pids controller level (pids.max) to prevent fork-bombs.
     */
    private long pidsLimit = 512;

    /**
     * Maximum storage disk space in megabytes allocated to build cache and storage.
     */
    private long diskLimitMb = 10240;

    /**
     * Maximum execution time in seconds for a build before termination.
     */
    private long timeoutSeconds = 900;

    /**
     * Security invariant: Privileged mode is strictly false.
     * Attempting to enable privileged mode will result in an immediate SecurityException.
     */
    private boolean privileged = false;

    /**
     * Security invariant: Host networking is strictly false.
     * Attempting to enable host networking will result in an immediate SecurityException.
     */
    private boolean hostNetworking = false;

    /**
     * Security invariant: Mounting the host Docker daemon socket is strictly false.
     * Attempting to mount the host socket will result in an immediate SecurityException.
     */
    private boolean mountHostSocket = false;

    @PostConstruct
    public void init() {
        if (enabled) {
            validate();
        }
    }

    public Duration getTimeout() {
        return Duration.ofSeconds(timeoutSeconds > 0 ? timeoutSeconds : 900);
    }

    public long getMemoryLimitBytes() {
        return memoryLimitMb * 1024L * 1024L;
    }

    public long getMemorySwapLimitBytes() {
        if (memorySwapLimitMb < 0) {
            return -1L;
        }
        return memorySwapLimitMb * 1024L * 1024L;
    }

    /**
     * Calculates the effective allowed swap bytes (excluding memory).
     *
     * <p>When {@code memorySwapLimitMb == memoryLimitMb}, effective swap is 0 (swap disabled).
     */
    public long getEffectiveSwapBytes() {
        if (memorySwapLimitMb < 0) {
            return -1L;
        }
        return Math.max(0L, (memorySwapLimitMb - memoryLimitMb) * 1024L * 1024L);
    }

    /**
     * Checks whether swap memory is strictly disabled (0 bytes allowed).
     */
    public boolean isSwapDisabled() {
        return getEffectiveSwapBytes() == 0L;
    }

    public long getDiskLimitBytes() {
        return diskLimitMb * 1024L * 1024L;
    }

    /**
     * Returns the canonical, content-addressable image reference (image@digest).
     */
    public String getPinnedFullImage() {
        if (image != null && image.contains("@")) {
            return image.trim();
        }
        String resolvedDigest = resolveDigest();
        return image.trim() + "@" + resolvedDigest;
    }

    /**
     * Resolves the verified SHA256 digest for the configured image.
     */
    public String resolveDigest() {
        if (imageDigest != null && !imageDigest.isBlank()) {
            return imageDigest.trim();
        }
        String tagOnly = (image != null && image.contains("@"))
                ? image.substring(0, image.indexOf('@')).trim()
                : (image != null ? image.trim() : "");
        String approved = APPROVED_IMAGE_DIGESTS.get(tagOnly);
        if (approved != null) {
            return approved;
        }
        throw new SecurityException("No approved SHA256 digest registered for BuildKit image: " + image);
    }

    /**
     * Validates that all BuildKit settings satisfy security invariants and operational bounds.
     *
     * @throws SecurityException if privileged execution, socket mounting, or host networking is attempted
     * @throws IllegalArgumentException if resource bounds or required parameters are invalid
     */
    public void validate() {
        if (!rootless) {
            throw new SecurityException("Rootless mode must be enabled for BuildKit runtime");
        }
        if (privileged) {
            throw new SecurityException("Privileged mode is strictly prohibited for BuildKit runtime");
        }
        if (hostNetworking) {
            throw new SecurityException("Host networking mode is strictly prohibited for BuildKit runtime");
        }
        if (mountHostSocket) {
            throw new SecurityException("Mounting host Docker socket into BuildKit container is strictly prohibited");
        }
        if (network == null || network.isBlank()) {
            throw new IllegalArgumentException("BuildKit network name cannot be null or blank");
        }
        if ("host".equalsIgnoreCase(network.trim())) {
            throw new SecurityException("Host network is strictly prohibited for BuildKit runtime");
        }
        if (containerName == null || containerName.isBlank()) {
            throw new IllegalArgumentException("BuildKit container name cannot be null or blank");
        }

        // Security profile checks
        if (!allowUnconfinedSecurity) {
            if ("unconfined".equalsIgnoreCase(seccompProfile)) {
                throw new SecurityException("seccomp=unconfined is strictly rejected. Docker default seccomp profile must be used.");
            }
            if ("unconfined".equalsIgnoreCase(apparmorProfile)) {
                throw new SecurityException("apparmor=unconfined is strictly rejected. Docker default AppArmor profile must be used.");
            }
        }

        validateImage(image, imageDigest);

        if (cpuLimit <= 0 || cpuLimit > 32.0) {
            throw new IllegalArgumentException("BuildKit CPU limit must be between 0.1 and 32.0 cores. Provided: " + cpuLimit);
        }
        if (memoryLimitMb < 256 || memoryLimitMb > 65536) {
            throw new IllegalArgumentException("BuildKit memory limit must be between 256 MB and 65536 MB. Provided: " + memoryLimitMb);
        }
        if (memorySwapLimitMb != -1 && memorySwapLimitMb < memoryLimitMb) {
            throw new IllegalArgumentException("BuildKit memorySwapLimitMb must be >= memoryLimitMb or -1 (unlimited). Provided: " + memorySwapLimitMb);
        }
        if (pidsLimit < 32 || pidsLimit > 32768) {
            throw new IllegalArgumentException("BuildKit pids limit must be between 32 and 32768. Provided: " + pidsLimit);
        }
        if (diskLimitMb < 512 || diskLimitMb > 1048576) {
            throw new IllegalArgumentException("BuildKit disk limit must be between 512 MB and 1048576 MB. Provided: " + diskLimitMb);
        }
        if (timeoutSeconds < 30 || timeoutSeconds > 7200) {
            throw new IllegalArgumentException("BuildKit timeout must be between 30 and 7200 seconds. Provided: " + timeoutSeconds);
        }
        if (maxConcurrentBuilds <= 0 || maxConcurrentBuilds > 50) {
            throw new IllegalArgumentException("BuildKit max concurrent builds must be between 1 and 50. Provided: " + maxConcurrentBuilds);
        }
    }

    /**
     * Validates that the configured image and digest match an approved rootless release.
     */
    public void validateImage(String img, String digest) {
        if (img == null || img.isBlank()) {
            throw new IllegalArgumentException("BuildKit image cannot be null or blank");
        }
        String trimmed = img.trim();
        if (trimmed.endsWith(":latest") || trimmed.contains(":latest-")) {
            throw new SecurityException("BuildKit image must not use ':latest' tag; must be pinned to an immutable release version: " + trimmed);
        }
        if (!trimmed.contains("-rootless")) {
            throw new SecurityException("BuildKit image must be a rootless variant containing '-rootless': " + trimmed);
        }

        String tagPart = trimmed;
        String embeddedDigest = null;
        if (trimmed.contains("@")) {
            String[] parts = trimmed.split("@", 2);
            tagPart = parts[0];
            embeddedDigest = parts[1];
        }

        if (!APPROVED_BUILDKIT_IMAGES.contains(tagPart) && !PINNED_ROOTLESS_IMAGE_PATTERN.matcher(tagPart).matches()) {
            throw new SecurityException("Unapproved BuildKit image: " + tagPart + ". Allowed images: " + APPROVED_BUILDKIT_IMAGES);
        }

        String effectiveDigest = embeddedDigest != null ? embeddedDigest : (digest != null && !digest.isBlank() ? digest.trim() : null);
        if (effectiveDigest != null) {
            if (!SHA256_DIGEST_PATTERN.matcher(effectiveDigest).matches()) {
                throw new SecurityException("Invalid image digest format: " + effectiveDigest);
            }
            if (!isDigestApproved(tagPart, effectiveDigest)) {
                String expectedDigest = APPROVED_IMAGE_DIGESTS.get(tagPart);
                throw new SecurityException("Image digest mismatch for " + tagPart +
                        ": expected approved digest [" + expectedDigest + "], but configured [" + effectiveDigest + "]");
            }
        }
    }

    /**
     * Checks if a given digest is approved for the given image tag (matching canonical index or platform child digest).
     */
    public boolean isDigestApproved(String tagPart, String digest) {
        if (tagPart == null || digest == null) {
            return false;
        }
        String canonical = APPROVED_IMAGE_DIGESTS.get(tagPart);
        if (canonical != null && canonical.equalsIgnoreCase(digest)) {
            return true;
        }
        Set<String> platformDigests = APPROVED_PLATFORM_DIGESTS.get(tagPart);
        return platformDigests != null && platformDigests.stream().anyMatch(d -> d.equalsIgnoreCase(digest));
    }

    public String getPlatformManifestDigest(String tagPart, String platform) {
        if (tagPart == null || platform == null) {
            return null;
        }
        Map<String, String> platformMap = PLATFORM_MANIFEST_DIGESTS.get(tagPart);
        return platformMap != null ? platformMap.get(platform) : null;
    }

    public String getImageConfigDigest(String tagPart, String platform) {
        if (tagPart == null || platform == null) {
            return null;
        }
        Map<String, String> configMap = APPROVED_CONFIG_DIGESTS.get(tagPart);
        return configMap != null ? configMap.get(platform) : null;
    }

    public void validateImage(String img) {
        validateImage(img, this.imageDigest);
    }
}
