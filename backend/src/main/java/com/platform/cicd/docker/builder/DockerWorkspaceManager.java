package com.platform.cicd.docker.builder;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;

/**
 * Manages tenant-isolated filesystem workspaces for Docker builds with strict canonical-path containment.
 *
 * <p>Workspace Structure:
 * <pre>
 *   {workspaceBaseDir}/users/{userId}/repos/{repoId}/builds/{buildId}/
 * </pre>
 *
 * <p>Security Guarantees:
 * <ul>
 *   <li>Workspaces are strictly isolated per user, repository, and build ID.</li>
 *   <li>Enforces canonical-path containment using {@code toRealPath()}, not just lexical prefix matching.</li>
 *   <li>Detects and rejects symbolic links and junctions in workspace directory hierarchies.</li>
 *   <li>Guards file access, directory creation, and recursive cleanup against symlink traversal attacks.</li>
 *   <li>Strictly prevents cross-user workspace access.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DockerWorkspaceManager {

    private final DockerBuilderProperties properties;

    /**
     * Resolves the canonical base directory on the host filesystem.
     * Creates the directory if it does not exist, resolving physical real path.
     */
    public Path getCanonicalBasePath() {
        Path basePath = Paths.get(properties.getWorkspaceBaseDir()).toAbsolutePath().normalize();
        try {
            if (!Files.exists(basePath)) {
                Files.createDirectories(basePath);
            }
            return basePath.toRealPath();
        } catch (IOException e) {
            return basePath;
        }
    }

    /**
     * Resolves the strictly isolated workspace directory for a specific build.
     * Enforces canonical-path containment, cross-user isolation, and symlink prohibition.
     *
     * @param userId Platform user ID
     * @param repoId Repository ID
     * @param buildId Build ID
     * @return Normalized, validated workspace Path
     * @throws SecurityException if directory traversal or symbolic link escape is detected
     */
    public Path resolveWorkspacePath(Long userId, Long repoId, Long buildId) {
        if (userId == null || userId <= 0) {
            throw new IllegalArgumentException("User ID must be a positive non-null integer");
        }
        if (repoId == null || repoId <= 0) {
            throw new IllegalArgumentException("Repository ID must be a positive non-null integer");
        }
        if (buildId == null || buildId <= 0) {
            throw new IllegalArgumentException("Build ID must be a positive non-null integer");
        }

        Path canonicalBase = getCanonicalBasePath();
        Path userDir = canonicalBase.resolve("users").resolve(String.valueOf(userId)).normalize();
        Path userRepoBuildPath = userDir
                .resolve("repos")
                .resolve(String.valueOf(repoId))
                .resolve("builds")
                .resolve(String.valueOf(buildId))
                .normalize();

        // 1. Lexical containment check against base directory
        if (!userRepoBuildPath.startsWith(canonicalBase)) {
            throw new SecurityException("Path traversal violation: workspace path escapes base directory: " + userRepoBuildPath);
        }

        // 2. Lexical cross-user isolation check
        if (!userRepoBuildPath.startsWith(userDir)) {
            throw new SecurityException("Cross-user isolation violation: workspace path escapes user space: " + userRepoBuildPath);
        }

        // 3. Verify canonical containment and reject symlinks/junctions in hierarchy
        verifyCanonicalContainment(canonicalBase, userDir, userRepoBuildPath);

        return userRepoBuildPath;
    }

    /**
     * Creates the isolated workspace directory on the filesystem if it does not already exist.
     * Performs post-creation canonical path verification.
     */
    public Path createWorkspace(Long userId, Long repoId, Long buildId) {
        Path workspace = resolveWorkspacePath(userId, repoId, buildId);
        Path canonicalBase = getCanonicalBasePath();
        Path userDir = canonicalBase.resolve("users").resolve(String.valueOf(userId)).normalize();

        try {
            Files.createDirectories(workspace);

            Path canonicalWorkspace = workspace.toRealPath();
            if (!canonicalWorkspace.startsWith(canonicalBase)) {
                throw new SecurityException("Security violation: created workspace canonical path escapes base: " + canonicalWorkspace);
            }

            Path canonicalUserDir = userDir.toRealPath();
            if (!canonicalWorkspace.startsWith(canonicalUserDir)) {
                throw new SecurityException("Cross-user security violation: created workspace escapes user boundary: " + canonicalWorkspace);
            }

            log.debug("Created isolated workspace directory at {}", canonicalWorkspace);
            return canonicalWorkspace;
        } catch (IOException e) {
            throw new RuntimeException("Failed to create isolated build workspace directory at: " + workspace, e);
        }
    }

    /**
     * Checks if the isolated workspace directory currently exists.
     */
    public boolean workspaceExists(Long userId, Long repoId, Long buildId) {
        Path workspace = resolveWorkspacePath(userId, repoId, buildId);
        return Files.exists(workspace, LinkOption.NOFOLLOW_LINKS);
    }

    /**
     * Recursively and safely purges the build workspace.
     * Protected against symlink traversal attacks:
     * <ul>
     *   <li>If the workspace root itself is a symlink/junction, unlinks without traversing target.</li>
     *   <li>If any directory inside the workspace is a symlink/junction, unlinks without traversing subtree.</li>
     *   <li>Never follows symbolic links to delete files outside the workspace.</li>
     * </ul>
     */
    public void cleanWorkspace(Long userId, Long repoId, Long buildId) {
        if (userId == null || userId <= 0 || repoId == null || repoId <= 0 || buildId == null || buildId <= 0) {
            return;
        }
        Path canonicalBase = getCanonicalBasePath();
        Path userDir = canonicalBase.resolve("users").resolve(String.valueOf(userId)).normalize();
        Path workspace = userDir.resolve("repos").resolve(String.valueOf(repoId)).resolve("builds").resolve(String.valueOf(buildId)).normalize();

        if (!workspace.startsWith(canonicalBase) || !workspace.startsWith(userDir)) {
            throw new SecurityException("Path traversal violation during workspace cleanup: " + workspace);
        }

        if (!Files.exists(workspace, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }

        // If the workspace root itself is a symlink or junction, delete the link only without traversing into target
        if (isSymbolicLinkOrReparse(workspace)) {
            log.warn("Workspace root {} is a symbolic link or junction; unlinking link without traversing target", workspace);
            try {
                Files.deleteIfExists(workspace);
            } catch (IOException e) {
                log.warn("Failed to delete workspace link at {}: {}", workspace, e.getMessage());
            }
            return;
        }

        try {
            Path canonicalWorkspace = workspace.toRealPath();
            if (!canonicalWorkspace.startsWith(canonicalBase)) {
                throw new SecurityException("Security violation: workspace escapes base directory: " + canonicalWorkspace);
            }
            if (Files.exists(userDir, LinkOption.NOFOLLOW_LINKS) && !canonicalWorkspace.startsWith(userDir.toRealPath())) {
                throw new SecurityException("Security violation: workspace escapes user boundary: " + canonicalWorkspace);
            }

            Files.walkFileTree(workspace, new SimpleFileVisitor<>() {
                @Override
                public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                    if (isSymbolicLinkOrReparse(dir)) {
                        // Do not follow symlink/junction directories: delete link itself and skip subtree
                        Files.deleteIfExists(dir);
                        return FileVisitResult.SKIP_SUBTREE;
                    }
                    Path canonicalDir = dir.toRealPath(LinkOption.NOFOLLOW_LINKS);
                    if (!canonicalDir.startsWith(canonicalWorkspace)) {
                        throw new SecurityException("Symlink directory traversal detected during cleanup at: " + dir);
                    }
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                    if (isSymbolicLinkOrReparse(file)) {
                        Files.deleteIfExists(file);
                        return FileVisitResult.CONTINUE;
                    }
                    Path canonicalParent = file.getParent().toRealPath(LinkOption.NOFOLLOW_LINKS);
                    if (!canonicalParent.startsWith(canonicalWorkspace)) {
                        throw new SecurityException("Symlink file escape detected during cleanup at: " + file);
                    }
                    Files.deleteIfExists(file);
                    return FileVisitResult.CONTINUE;
                }

                @Override
                public FileVisitResult postVisitDirectory(Path dir, IOException exc) throws IOException {
                    if (exc != null) {
                        throw exc;
                    }
                    Files.deleteIfExists(dir);
                    return FileVisitResult.CONTINUE;
                }
            });
            log.info("Successfully cleaned and removed workspace for user {}, repo {}, build {}", userId, repoId, buildId);
        } catch (IOException e) {
            log.warn("Non-fatal error during build workspace cleanup for build ID {}: {}", buildId, e.getMessage());
        }
    }

    /**
     * Resolves a file or subdirectory path within the isolated workspace.
     * Enforces lexical containment, validates relative paths, and ensures that
     * if the path or a symbolic link exists, its canonical destination remains inside the workspace.
     */
    public Path resolvePathInWorkspace(Long userId, Long repoId, Long buildId, String relativePath) {
        Path workspace = resolveWorkspacePath(userId, repoId, buildId);
        DockerBuildRequest.validateRelativePath("Workspace relative path", relativePath);

        Path resolved = workspace.resolve(relativePath).normalize();

        // 1. Lexical containment
        if (!resolved.startsWith(workspace)) {
            throw new SecurityException("Path traversal violation: " + relativePath + " escapes workspace " + workspace);
        }

        // 2. Canonical containment and symlink check if path exists
        if (Files.exists(resolved, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Path canonicalWorkspace = workspace.toRealPath();
                if (isSymbolicLinkOrReparse(resolved)) {
                    Path targetCanonical = resolved.toRealPath();
                    if (!targetCanonical.startsWith(canonicalWorkspace)) {
                        throw new SecurityException("Symbolic link escape violation: " + relativePath +
                                " points to outside workspace target: " + targetCanonical);
                    }
                } else {
                    Path canonicalResolved = resolved.toRealPath();
                    if (!canonicalResolved.startsWith(canonicalWorkspace)) {
                        throw new SecurityException("Canonical path escape violation: " + relativePath +
                                " resolves outside workspace: " + canonicalResolved);
                    }
                }
            } catch (IOException e) {
                throw new SecurityException("Failed to verify canonical path for: " + resolved, e);
            }
        }

        return resolved;
    }

    /**
     * Validates that an operation requested by trustedUserId does not attempt to target another user's workspace.
     */
    public void validateWorkspaceIsolation(Long trustedUserId, Long targetUserId) {
        if (trustedUserId == null || targetUserId == null || !trustedUserId.equals(targetUserId)) {
            throw new SecurityException("Cross-user workspace access violation: User [" + trustedUserId +
                    "] cannot access workspace belonging to User [" + targetUserId + "]");
        }
    }

    /**
     * Validates that a path belongs strictly to the authenticated user's workspace hierarchy.
     */
    public void validatePathBelongsToUser(Long trustedUserId, Path targetPath) {
        if (trustedUserId == null || trustedUserId <= 0) {
            throw new IllegalArgumentException("Trusted user ID must be a positive non-null integer");
        }
        if (targetPath == null) {
            throw new IllegalArgumentException("Target path cannot be null");
        }
        Path canonicalBase = getCanonicalBasePath();
        Path expectedUserDir = canonicalBase.resolve("users").resolve(String.valueOf(trustedUserId)).normalize();

        try {
            Path canonicalTarget = targetPath.toRealPath(LinkOption.NOFOLLOW_LINKS);
            Path canonicalUserDir = Files.exists(expectedUserDir) ? expectedUserDir.toRealPath() : expectedUserDir;

            if (!canonicalTarget.startsWith(canonicalUserDir)) {
                throw new SecurityException("Cross-user path violation: Path " + targetPath +
                        " does not belong to user " + trustedUserId);
            }
        } catch (IOException e) {
            if (!targetPath.toAbsolutePath().normalize().startsWith(expectedUserDir)) {
                throw new SecurityException("Cross-user path violation: Path " + targetPath +
                        " does not belong to user " + trustedUserId);
            }
        }
    }

    /**
     * Checks whether a path is a symbolic link, Windows junction, or reparse point.
     */
    public static boolean isSymbolicLinkOrReparse(Path path) {
        if (path == null || !Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return false;
        }
        if (Files.isSymbolicLink(path)) {
            return true;
        }
        try {
            BasicFileAttributes attrs = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            if (attrs.isSymbolicLink() || attrs.isOther()) {
                return true;
            }
        } catch (Exception ignored) {
        }
        try {
            Path real = path.toRealPath();
            Path normalized = path.toAbsolutePath().normalize();
            if (!real.toString().equalsIgnoreCase(normalized.toString())) {
                return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private void verifyCanonicalContainment(Path canonicalBase, Path userDir, Path workspacePath) {
        Path current = workspacePath;
        while (current != null && !current.equals(canonicalBase)) {
            if (Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
                if (isSymbolicLinkOrReparse(current)) {
                    throw new SecurityException("Symbolic link or junction detected in workspace path hierarchy: " + current);
                }
                try {
                    Path canonicalCurrent = current.toRealPath();
                    if (!canonicalCurrent.startsWith(canonicalBase)) {
                        throw new SecurityException("Canonical path escape: " + current + " resolves outside base directory: " + canonicalCurrent);
                    }
                    if (current.startsWith(userDir) && Files.exists(userDir, LinkOption.NOFOLLOW_LINKS)) {
                        Path canonicalUser = userDir.toRealPath();
                        if (!canonicalCurrent.startsWith(canonicalUser)) {
                            throw new SecurityException("Cross-user canonical path violation: " + current + " escapes user space: " + canonicalCurrent);
                        }
                    }
                } catch (IOException e) {
                    throw new SecurityException("Failed to verify canonical path for: " + current, e);
                }
            }
            current = current.getParent();
        }
    }
}
