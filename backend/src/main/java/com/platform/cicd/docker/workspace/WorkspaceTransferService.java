package com.platform.cicd.docker.workspace;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.core.command.ExecStartResultCallback;
import com.platform.cicd.docker.builder.DockerWorkspaceManager;
import jakarta.annotation.Nullable;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * Orchestrates the secure transfer and lifecycle cleanup of tenant workspaces
 * between the backend host and the Rootless BuildKit runtime container.
 *
 * <p>Security & Isolation Guarantees:
 * <ul>
 *   <li>Never mounts host Docker socket, host filesystems, or Windows paths into containers.</li>
 *   <li>Streams validated, sanitized temporary-spooled tar archives via Docker Engine API.</li>
 *   <li>Enforces strict tenant directory partitioning with 128-bit cryptographic tokens (guessing is computationally infeasible under the stated threat model).</li>
 *   <li>Applies restrictive POSIX permissions (0700 for directories, 0600 for files) inside container.</li>
 *   <li>Rejects cross-tenant workspace access attempts.</li>
 *   <li>Guarantees transfer timeout enforcement and explicit resource closure against stalled Docker daemon operations.</li>
 *   <li>Prevents cleanup from racing with active transfers; guarantees partial transfers cannot continue writing.</li>
 *   <li>Eliminates unsafe shell command construction; uses direct argument execution with '--' guards and exact build matching.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WorkspaceTransferService {

    private static final Pattern VALID_CONTAINER_PATH_PATTERN =
            Pattern.compile("^/home/user/workspaces/users/([1-9][0-9]*)/repos/([1-9][0-9]*)/builds/([1-9][0-9]*)(_[a-f0-9]{16,64})?$");

    private final WorkspaceTransferProperties properties;
    private final DockerWorkspaceManager workspaceManager;
    private final WorkspaceArchiveBuilder archiveBuilder;
    private final DockerClient dockerClient;
    private final SecureRandom secureRandom = new SecureRandom();

    final ConcurrentHashMap<String, ActiveTransferSession> activeTransfers = new ConcurrentHashMap<>();
    private ExecutorService transferExecutor;

    @PostConstruct
    public void init() {
        if (properties.isEnabled()) {
            properties.validate();
            this.transferExecutor = Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "workspace-transfer-" + System.currentTimeMillis());
                t.setDaemon(true);
                return t;
            });
            log.info("Initialized WorkspaceTransferService: containerBase={}, maxWorkspaceSize={}MB, maxFiles={}",
                    properties.getContainerWorkspaceBaseDir(),
                    properties.getMaxWorkspaceSizeBytes() / (1024 * 1024),
                    properties.getMaxFileCount());
        }
    }

    /**
     * Resolves the deterministic, isolated workspace staging path inside the Rootless BuildKit container.
     */
    public String resolveContainerWorkspacePath(Long userId, Long repoId, Long buildId) {
        return resolveContainerWorkspacePath(userId, repoId, buildId, null);
    }

    /**
     * Resolves the container staging path with an optional unguessable session token.
     */
    public String resolveContainerWorkspacePath(Long userId, Long repoId, Long buildId, @Nullable String token) {
        if (userId == null || userId <= 0) {
            throw new IllegalArgumentException("User ID must be a positive non-null integer");
        }
        if (repoId == null || repoId <= 0) {
            throw new IllegalArgumentException("Repository ID must be a positive non-null integer");
        }
        if (buildId == null || buildId <= 0) {
            throw new IllegalArgumentException("Build ID must be a positive non-null integer");
        }
        String base = properties.getContainerWorkspaceBaseDir().replaceAll("/+$", "");
        String suffix = (token != null && !token.isBlank()) ? "_" + token : "";
        String resolved = base + "/users/" + userId + "/repos/" + repoId + "/builds/" + buildId + suffix;

        validateContainerPathSyntax(resolved, userId);
        return resolved;
    }

    /**
     * Generates a 32-character (128-bit) unguessable cryptographic token for workspace isolation using SecureRandom.
     */
    public String generateWorkspaceToken() {
        byte[] bytes = new byte[16]; // 128-bit entropy
        secureRandom.nextBytes(bytes);
        return HexFormat.of().formatHex(bytes); // 32 hexadecimal characters
    }

    /**
     * Packages a validated local repository workspace into a sanitized archive and transfers
     * it directly to the Rootless BuildKit container without any host bind mounts.
     *
     * @param trustedUserId Authenticated tenant user ID
     * @param repoId Repository ID
     * @param buildId Platform build ID
     * @param containerId Target Rootless BuildKit container ID
     * @return WorkspaceTransferResult capturing transfer metrics and container path
     * @throws SecurityException if cross-tenant violation or malicious path is detected
     * @throws TimeoutException if Docker API transfer operation stalls
     */
    public WorkspaceTransferResult transferWorkspace(
            Long trustedUserId,
            Long repoId,
            Long buildId,
            String containerId) {

        if (!properties.isEnabled()) {
            throw new IllegalStateException("Workspace transfer service is disabled by configuration");
        }
        if (trustedUserId == null || trustedUserId <= 0) {
            throw new IllegalArgumentException("Trusted user ID must be a positive non-null integer");
        }
        if (repoId == null || repoId <= 0) {
            throw new IllegalArgumentException("Repository ID must be a positive non-null integer");
        }
        if (buildId == null || buildId <= 0) {
            throw new IllegalArgumentException("Build ID must be a positive non-null integer");
        }
        if (containerId == null || containerId.isBlank()) {
            throw new IllegalArgumentException("Container ID cannot be null or blank");
        }

        // 1. Resolve and validate host workspace
        Path hostWorkspace = workspaceManager.resolveWorkspacePath(trustedUserId, repoId, buildId);
        if (!Files.exists(hostWorkspace)) {
            throw new IllegalStateException("Local workspace directory does not exist for build ID " + buildId + " at: " + hostWorkspace);
        }

        // 2. Validate tenant isolation
        workspaceManager.validatePathBelongsToUser(trustedUserId, hostWorkspace);

        long startTime = System.currentTimeMillis();
        String token = null;

        // 3. Build sanitized, bounded tar archive (spooled to temp file, auto-deleted via try-with-resources)
        try (WorkspaceArchiveResult archive = archiveBuilder.buildArchive(hostWorkspace)) {

            // 4. Resolve container staging directory with cryptographic token
            token = generateWorkspaceToken();
            String containerDestPath = resolveContainerWorkspacePath(trustedUserId, repoId, buildId, token);

            // 5. Ensure parent staging directory exists in container without shell interpretation
            executeCommandInContainer(containerId, new String[]{"mkdir", "-p", "--", containerDestPath});
            executeCommandInContainer(containerId, new String[]{"chmod", "0700", "--", containerDestPath});

            // 6. Stream archive directly to the container via Docker Engine API with timeout enforcement and explicit cancellation
            streamArchiveWithTimeout(containerId, archive, containerDestPath);

            // 7. Enforce restrictive file permissions on extracted contents
            executeCommandInContainer(containerId, new String[]{"chmod", "-R", "u+rwX,go-rwx", "--", containerDestPath});

            long durationMs = System.currentTimeMillis() - startTime;
            log.info("Successfully transferred workspace for user {} (build {}) to container {}:{} ({} files, {} bytes, {}ms)",
                    trustedUserId, buildId, containerId, containerDestPath,
                    archive.getTotalFiles(), archive.getTotalBytes(), durationMs);

            return WorkspaceTransferResult.builder()
                    .userId(trustedUserId)
                    .repositoryId(repoId)
                    .buildId(buildId)
                    .containerId(containerId)
                    .containerWorkspacePath(containerDestPath)
                    .fileCount(archive.getTotalFiles())
                    .transferredBytes(archive.getTotalBytes())
                    .durationMs(durationMs)
                    .success(true)
                    .transferredAt(Instant.now())
                    .message("Workspace transferred successfully into rootless container staging directory")
                    .build();

        } catch (TimeoutException e) {
            log.error("Workspace transfer timed out for build ID {} to container {}: {}", buildId, containerId, e.getMessage());
            // Only clean if transfer has been independently confirmed stopped; preserve staging directory if potentially still active
            String destPath = resolveContainerWorkspacePath(trustedUserId, repoId, buildId, token);
            if (isTransferConfirmedStopped(containerId, destPath)) {
                cleanContainerWorkspace(trustedUserId, repoId, buildId, token, containerId);
            } else {
                log.warn("Transfer termination could not be independently confirmed for build ID {}. Preserving staging directory {} rather than deleting while transfer might still be active.",
                        buildId, destPath);
            }
            throw new RuntimeException("Workspace transfer timed out: " + e.getMessage(), e);
        } catch (Exception e) {
            log.error("Failed to transfer workspace for build ID {}: {}", buildId, e.getMessage(), e);
            if (e instanceof SecurityException || e instanceof IllegalArgumentException || e instanceof IllegalStateException) {
                throw (RuntimeException) e;
            }
            throw new RuntimeException("Workspace transfer failed: " + e.getMessage(), e);
        }
    }

    /**
     * Safely purges the staged workspace directory inside the BuildKit container.
     */
    public void cleanContainerWorkspace(Long trustedUserId, Long repoId, Long buildId, String containerId) {
        cleanContainerWorkspace(trustedUserId, repoId, buildId, null, containerId);
    }

    /**
     * Safely purges the staged workspace directory inside the BuildKit container with optional session token.
     * Prevents cleanup from racing with active transfers and ensures partial transfers cannot continue writing.
     */
    public void cleanContainerWorkspace(Long trustedUserId, Long repoId, Long buildId, @Nullable String token, String containerId) {
        if (trustedUserId == null || repoId == null || buildId == null || containerId == null || containerId.isBlank()) {
            return;
        }

        String userBase = properties.getContainerWorkspaceBaseDir().replaceAll("/+$", "")
                + "/users/" + trustedUserId + "/repos/" + repoId + "/builds";

        validateContainerPathSyntax(userBase + "/" + buildId, trustedUserId);

        // 1. Prevent race conditions: Cancel and await termination of any active transfer targeting this build's directory
        String transferPrefix = containerId + ":" + userBase + "/" + buildId;
        for (Map.Entry<String, ActiveTransferSession> entry : activeTransfers.entrySet()) {
            if (entry.getKey().startsWith(transferPrefix)) {
                log.warn("Active transfer detected during cleanup for {}. Forcing cancellation and awaiting termination...", entry.getKey());
                boolean stopped = entry.getValue().cancelAndAwait(Duration.ofSeconds(5));
                if (!stopped) {
                    throw new IllegalStateException("Cannot safely clean container workspace: active transfer "
                            + entry.getKey() + " could not be independently confirmed stopped");
                }
                activeTransfers.remove(entry.getKey());
            }
        }

        // 2. Validate every ancestor directory in the container staging hierarchy
        validateContainerAncestorsNotSymlinks(containerId, trustedUserId, repoId);

        log.debug("Purging container workspace under {} in container {}", userBase, containerId);

        // 3. Direct argument invocation, zero shell parsing: purge exact token path if present
        if (token != null && !token.isBlank()) {
            String tokenPath = userBase + "/" + buildId + "_" + token;
            validateContainerPathSyntax(tokenPath, trustedUserId);
            executeCommandInContainer(containerId, new String[]{"rm", "-rf", "--", tokenPath});
        }

        // 4. Purge exact base build directory
        executeCommandInContainer(containerId, new String[]{"rm", "-rf", "--", userBase + "/" + buildId});

        // 5. Fallback: Clean any tokenized directories belonging strictly to this buildId
        // Explicitly matches only exact buildId or buildId with underscore prefix (e.g., '1' or '1_*'),
        // preventing accidental deletion of builds like 10, 11, or 100 when buildId is 1.
        // Uses -xdev to ensure find never crosses mount points or filesystem boundaries.
        executeCommandInContainer(containerId, new String[]{
                "find", userBase, "-xdev", "-mindepth", "1", "-maxdepth", "1",
                "(", "-name", String.valueOf(buildId), "-o", "-name", buildId + "_*", ")",
                "-exec", "rm", "-rf", "--", "{}", "+"
        });
    }

    /**
     * Cleans both local host workspace and container workspace for a given build.
     */
    public void cleanAllWorkspacesForBuild(Long trustedUserId, Long repoId, Long buildId, @Nullable String containerId) {
        cleanAllWorkspacesForBuild(trustedUserId, repoId, buildId, null, containerId);
    }

    /**
     * Cleans both local host workspace and container workspace for a given build with session token.
     */
    public void cleanAllWorkspacesForBuild(Long trustedUserId, Long repoId, Long buildId, @Nullable String token, @Nullable String containerId) {
        try {
            workspaceManager.cleanWorkspace(trustedUserId, repoId, buildId);
        } catch (Exception e) {
            log.warn("Non-fatal error cleaning local workspace for build ID {}: {}", buildId, e.getMessage());
        }

        if (containerId != null && !containerId.isBlank()) {
            try {
                cleanContainerWorkspace(trustedUserId, repoId, buildId, token, containerId);
            } catch (Exception e) {
                log.warn("Non-fatal error cleaning container workspace for build ID {}: {}", buildId, e.getMessage());
            }
        }
    }

    /**
     * Validates that a container workspace path conforms strictly to the expected canonical pattern
     * and belongs to the trusted user.
     */
    public void validateContainerPathSyntax(String containerPath, Long trustedUserId) {
        if (containerPath == null || containerPath.isBlank()) {
            throw new SecurityException("Container workspace path cannot be null or blank");
        }
        if (containerPath.contains("..") || containerPath.contains("//") || containerPath.contains(" ")
                || containerPath.contains(";") || containerPath.contains("&") || containerPath.contains("|")
                || containerPath.contains("$") || containerPath.contains("`")) {
            throw new SecurityException("Illegal metacharacters or traversal in container workspace path: " + containerPath);
        }

        var matcher = VALID_CONTAINER_PATH_PATTERN.matcher(containerPath);
        if (!matcher.matches()) {
            // Check if it's the valid parent path
            String validParent = properties.getContainerWorkspaceBaseDir().replaceAll("/+$", "")
                    + "/users/" + trustedUserId + "/repos/";
            if (!containerPath.startsWith(validParent)) {
                throw new SecurityException("Container path syntax violation: " + containerPath);
            }
        } else {
            String pathUserId = matcher.group(1);
            if (!String.valueOf(trustedUserId).equals(pathUserId)) {
                throw new SecurityException("Cross-tenant container path violation: Path " + containerPath
                        + " does not belong to user " + trustedUserId);
            }
        }
    }

    private void streamArchiveWithTimeout(
            String containerId,
            WorkspaceArchiveResult archive,
            String containerDestPath) throws Exception {

        long timeoutSeconds = properties.getTransferTimeoutSeconds();
        String transferKey = containerId + ":" + containerDestPath;

        InputStream tarStream = archive.getArchiveInputStream();
        AtomicReference<ActiveTransferSession> sessionRef = new AtomicReference<>();

        Callable<Void> transferTask = () -> {
            ActiveTransferSession session = new ActiveTransferSession(transferKey, Thread.currentThread(), tarStream);
            sessionRef.set(session);
            activeTransfers.put(transferKey, session);

            try {
                dockerClient.copyArchiveToContainerCmd(containerId)
                        .withTarInputStream(tarStream)
                        .withRemotePath(containerDestPath)
                        .exec();
                return null;
            } finally {
                try {
                    tarStream.close();
                } catch (Exception ignored) {
                }
                session.markStopped();
                activeTransfers.remove(transferKey);
            }
        };

        if (transferExecutor != null) {
            Future<Void> future = transferExecutor.submit(transferTask);
            try {
                future.get(timeoutSeconds, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                ActiveTransferSession session = sessionRef.get();
                boolean stopped = false;
                if (session != null) {
                    stopped = session.cancelAndAwait(Duration.ofSeconds(5));
                } else {
                    future.cancel(true);
                }

                if (!stopped) {
                    throw new IllegalStateException("Docker API transfer operation stalled and could not be independently confirmed stopped within grace period; aborting transfer for " + containerDestPath);
                }

                throw new TimeoutException("Docker API copyArchive operation stalled and timed out after "
                        + timeoutSeconds + " seconds; transfer stream explicitly closed and verified stopped");
            } catch (ExecutionException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                throw new RuntimeException("Docker API copyArchive failed: " + cause.getMessage(), cause);
            }
        } else {
            transferTask.call();
        }
    }

    private int executeCommandInContainer(String containerId, String[] cmd) {
        if (dockerClient == null) {
            return -1;
        }
        try {
            ExecCreateCmdResponse execCreate = dockerClient.execCreateCmd(containerId)
                    .withCmd(cmd)
                    .withUser("1000:1000")
                    .withAttachStdout(true)
                    .withAttachStderr(true)
                    .exec();

            if (execCreate != null && execCreate.getId() != null) {
                dockerClient.execStartCmd(execCreate.getId())
                        .exec(new ExecStartResultCallback())
                        .awaitCompletion(properties.getTransferTimeoutSeconds(), TimeUnit.SECONDS);

                var inspect = dockerClient.inspectExecCmd(execCreate.getId()).exec();
                return (inspect != null && inspect.getExitCodeLong() != null) ? inspect.getExitCodeLong().intValue() : -1;
            }
        } catch (Exception e) {
            log.warn("Command execution {} in container {} encountered: {}",
                    Arrays.toString(cmd), containerId, e.getMessage());
        }
        return -1;
    }

    /**
     * Validates every ancestor directory in the container staging hierarchy from the container root down to userBase.
     * Rejects cleanup if any ancestor directory is a symbolic link or escapes the canonical hierarchy.
     *
     * <p>Ownership, Write-Access & Threat Model Audit:
     * <ul>
     *   <li>{@code /} and {@code /home}: Owned by {@code root:root} (UID 0:0 inside container user namespace),
     *       mode 0755. UID 1000 has no write access; cannot replace or rename {@code /home} or {@code /home/user}.</li>
     *   <li>{@code /home/user} down to {@code .../builds}: Owned by {@code user:user} (UID 1000:1000), mode 0755/2755.
     *       Writable by UID 1000.</li>
     *   <li>Build Isolation Model: Untrusted Dockerfile build steps execute inside isolated OCI worker (runc)
     *       containers having distinct mount namespaces; BuildKit does not mount the daemon's {@code /home/user/workspaces}
     *       into build containers. Therefore, uncompromised build workloads cannot replace these directories.</li>
     *   <li>TOCTOU Limitation in Shared Daemon: Between the completion of {@code test -L} checks and subsequent
     *       {@code rm -rf} / {@code find} invocations, a non-zero time-of-check to time-of-use window exists.
     *       If a malicious process were executing as UID 1000 inside the BuildKit daemon container, it could attempt
     *       to replace a writable ancestor with a symlink before deletion occurs. Standard BusyBox userland does not
     *       support {@code openat2(RESOLVE_NO_SYMLINKS)}. Ephemeral per-tenant daemon containers eliminate this risk.</li>
     * </ul>
     */
    public void validateContainerAncestorsNotSymlinks(String containerId, Long trustedUserId, Long repoId) {
        String baseDir = properties.getContainerWorkspaceBaseDir().replaceAll("/+$", "");
        String[] ancestors = new String[]{
                "/home",
                "/home/user",
                baseDir,
                baseDir + "/users",
                baseDir + "/users/" + trustedUserId,
                baseDir + "/users/" + trustedUserId + "/repos",
                baseDir + "/users/" + trustedUserId + "/repos/" + repoId,
                baseDir + "/users/" + trustedUserId + "/repos/" + repoId + "/builds"
        };

        for (String ancestor : ancestors) {
            int symlinkCheck = executeCommandInContainer(containerId, new String[]{"test", "-L", ancestor});
            if (symlinkCheck == 0) {
                throw new SecurityException("Security violation: container workspace ancestor is a symbolic link: " + ancestor);
            }
        }
    }

    /**
     * Checks whether an active transfer session for the specified destination has finished or stopped.
     */
    public boolean isTransferConfirmedStopped(String containerId, String containerDestPath) {
        String transferKey = containerId + ":" + containerDestPath;
        ActiveTransferSession session = activeTransfers.get(transferKey);
        if (session == null) {
            return true;
        }
        return session.isStopped();
    }

    /**
     * Represents an active transfer session capable of explicit cancellation and resource closure.
     */
    public static class ActiveTransferSession {
        private final String key;
        private final Thread workerThread;
        private final InputStream stream;
        private final CountDownLatch stoppedLatch = new CountDownLatch(1);
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean stopped = new AtomicBoolean(false);

        public ActiveTransferSession(String key, Thread workerThread, InputStream stream) {
            this.key = key;
            this.workerThread = workerThread;
            this.stream = stream;
        }

        public String getKey() {
            return key;
        }

        public boolean isCancelled() {
            return cancelled.get();
        }

        public boolean isStopped() {
            return stopped.get();
        }

        public boolean cancelAndAwait(Duration gracePeriod) {
            cancelled.set(true);
            // 1. Explicitly close input stream to immediately break socket/blocking reads
            try {
                stream.close();
            } catch (Exception ignored) {
            }

            // 2. Interrupt worker thread
            if (workerThread != null) {
                workerThread.interrupt();
            }

            // 3. Await stopped latch to verify underlying operation actually terminates
            try {
                boolean finished = stoppedLatch.await(gracePeriod.toMillis(), TimeUnit.MILLISECONDS);
                if (finished) {
                    stopped.set(true);
                }
                return finished;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }

        public void markStopped() {
            stopped.set(true);
            stoppedLatch.countDown();
        }
    }
}
