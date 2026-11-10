package com.platform.cicd.docker.workspace;

import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;
import java.util.Set;

/**
 * Server-side configuration properties governing secure workspace transfer from the backend
 * to the rootless BuildKit runtime container.
 *
 * <p>Enforces architectural invariants:
 * <ul>
 *   <li>Configurable limits on total workspace size, file count, and individual file size.</li>
 *   <li>Transfer duration timeouts preventing denial of service during archive streaming.</li>
 *   <li>Automated scrubbing/exclusion of secrets, credentials, and sensitive configuration.</li>
 *   <li>Strict prohibition of symbolic links, junctions, and special filesystem objects.</li>
 * </ul>
 */
@Configuration
@ConfigurationProperties(prefix = "app.docker.workspace.transfer")
@Getter
@Setter
public class WorkspaceTransferProperties {

    /**
     * Master switch enabling secure workspace transfer.
     */
    private boolean enabled = true;

    /**
     * Maximum total size in bytes allowed for an entire workspace archive (default 500 MB).
     */
    private long maxWorkspaceSizeBytes = 500L * 1024L * 1024L;

    /**
     * Maximum number of files permitted in a single workspace (default 10,000 files).
     */
    private int maxFileCount = 10_000;

    /**
     * Maximum size in bytes allowed for any individual file (default 100 MB).
     */
    private long maxIndividualFileSizeBytes = 100L * 1024L * 1024L;

    /**
     * Maximum duration in seconds allowed for a workspace transfer operation (default 60 seconds).
     */
    private long transferTimeoutSeconds = 60L;

    /**
     * Base directory inside the Rootless BuildKit container where tenant workspaces are staged.
     * Must be located under /home/user to preserve rootless unprivileged ownership (uid 1000:1000).
     */
    private String containerWorkspaceBaseDir = "/home/user/workspaces";

    /**
     * Whether to strictly reject symbolic links and NTFS junctions in the workspace.
     */
    private boolean rejectSymlinks = true;

    /**
     * Whether to strictly reject special files (FIFOs, sockets, device nodes).
     */
    private boolean rejectSpecialFiles = true;

    /**
     * File and directory patterns that must be scrubbed / excluded from the transferred build context.
     */
    private Set<String> secretExclusionPatterns = Set.of(
            ".env",
            ".env.*",
            ".git/credentials",
            ".git/config",
            "id_rsa",
            "id_ed25519",
            "id_ecdsa",
            "id_dsa",
            "*.pem",
            "*.key",
            "known_hosts",
            "authorized_keys",
            ".aws/*",
            ".docker/config.json",
            ".npmrc"
    );

    @PostConstruct
    public void init() {
        if (enabled) {
            validate();
        }
    }

    public Duration getTransferTimeout() {
        return Duration.ofSeconds(transferTimeoutSeconds > 0 ? transferTimeoutSeconds : 60L);
    }

    public void validate() {
        if (maxWorkspaceSizeBytes <= 0 || maxWorkspaceSizeBytes > 10L * 1024L * 1024L * 1024L) {
            throw new IllegalArgumentException("Max workspace size must be between 1 byte and 10 GB. Provided: " + maxWorkspaceSizeBytes);
        }
        if (maxFileCount <= 0 || maxFileCount > 500_000) {
            throw new IllegalArgumentException("Max file count must be between 1 and 500,000. Provided: " + maxFileCount);
        }
        if (maxIndividualFileSizeBytes <= 0 || maxIndividualFileSizeBytes > maxWorkspaceSizeBytes) {
            throw new IllegalArgumentException("Max individual file size must be between 1 byte and maxWorkspaceSizeBytes. Provided: " + maxIndividualFileSizeBytes);
        }
        if (transferTimeoutSeconds < 5 || transferTimeoutSeconds > 1800) {
            throw new IllegalArgumentException("Transfer timeout must be between 5 and 1800 seconds. Provided: " + transferTimeoutSeconds);
        }
        if (containerWorkspaceBaseDir == null || containerWorkspaceBaseDir.isBlank()) {
            throw new IllegalArgumentException("Container workspace base dir cannot be null or blank");
        }
        if (!containerWorkspaceBaseDir.startsWith("/home/user/") && !containerWorkspaceBaseDir.startsWith("/tmp/")) {
            throw new IllegalArgumentException("Container workspace base dir must reside under /home/user/ or /tmp/. Provided: " + containerWorkspaceBaseDir);
        }
    }
}

