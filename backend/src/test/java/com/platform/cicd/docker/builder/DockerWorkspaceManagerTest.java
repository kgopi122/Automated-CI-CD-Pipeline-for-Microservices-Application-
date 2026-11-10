package com.platform.cicd.docker.builder;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DockerWorkspaceManagerTest {

    @TempDir
    Path tempDir;

    private DockerBuilderProperties properties;
    private DockerWorkspaceManager workspaceManager;

    @BeforeEach
    void setUp() {
        properties = new DockerBuilderProperties();
        properties.setWorkspaceBaseDir(tempDir.toString());
        workspaceManager = new DockerWorkspaceManager(properties);
    }

    @Test
    @DisplayName("Should resolve workspace path adhering to strict tenant/repo/build structure")
    void shouldResolveWorkspacePath() {
        Path workspace = workspaceManager.resolveWorkspacePath(10L, 20L, 30L);

        Path expected = tempDir.resolve("users").resolve("10").resolve("repos").resolve("20").resolve("builds").resolve("30").normalize();
        assertThat(workspace).isEqualTo(expected);
    }

    @Test
    @DisplayName("Should reject invalid IDs during workspace path resolution")
    void shouldRejectInvalidIds() {
        assertThatThrownBy(() -> workspaceManager.resolveWorkspacePath(null, 20L, 30L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("User ID");

        assertThatThrownBy(() -> workspaceManager.resolveWorkspacePath(10L, 0L, 30L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Repository ID");

        assertThatThrownBy(() -> workspaceManager.resolveWorkspacePath(10L, 20L, -5L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Build ID");
    }

    @Test
    @DisplayName("Should create isolated workspace directory on the filesystem")
    void shouldCreateWorkspaceDirectory() {
        Path workspace = workspaceManager.createWorkspace(1L, 2L, 3L);

        assertThat(Files.exists(workspace)).isTrue();
        assertThat(Files.isDirectory(workspace)).isTrue();
        assertThat(workspaceManager.workspaceExists(1L, 2L, 3L)).isTrue();
    }

    @Test
    @DisplayName("Should recursively clean and purge workspace directory and files")
    void shouldCleanWorkspaceRecursively() throws IOException {
        Path workspace = workspaceManager.createWorkspace(5L, 6L, 7L);
        Path subDir = Files.createDirectories(workspace.resolve("subdir"));
        Path sampleFile = Files.writeString(subDir.resolve("Dockerfile"), "FROM alpine\n");

        assertThat(Files.exists(sampleFile)).isTrue();

        workspaceManager.cleanWorkspace(5L, 6L, 7L);

        assertThat(Files.exists(workspace)).isFalse();
        assertThat(workspaceManager.workspaceExists(5L, 6L, 7L)).isFalse();
    }

    @Test
    @DisplayName("Should handle cleanWorkspace gracefully if directory does not exist")
    void shouldHandleCleanGracefullyWhenDirectoryDoesNotExist() {
        assertThatCode(() -> workspaceManager.cleanWorkspace(99L, 99L, 99L))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Should validate cross-user workspace isolation and reject unauthorized access")
    void shouldEnforceWorkspaceIsolationBetweenUsers() {
        // Matching user passes
        assertThatCode(() -> workspaceManager.validateWorkspaceIsolation(100L, 100L))
                .doesNotThrowAnyException();

        // Mismatched user throws SecurityException
        assertThatThrownBy(() -> workspaceManager.validateWorkspaceIsolation(100L, 200L))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Cross-user workspace access violation");

        // Null users throw SecurityException
        assertThatThrownBy(() -> workspaceManager.validateWorkspaceIsolation(100L, null))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    @DisplayName("Should validate path belongs strictly to the authenticated user")
    void shouldValidatePathBelongsToUser() {
        Path user100Workspace = workspaceManager.createWorkspace(100L, 1L, 1L);
        Path user200Workspace = workspaceManager.createWorkspace(200L, 1L, 1L);

        // User 100 accessing own workspace passes
        assertThatCode(() -> workspaceManager.validatePathBelongsToUser(100L, user100Workspace))
                .doesNotThrowAnyException();

        // User 100 attempting to access User 200's workspace throws SecurityException
        assertThatThrownBy(() -> workspaceManager.validatePathBelongsToUser(100L, user200Workspace))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Cross-user path violation");
    }

    @Test
    @DisplayName("Should resolve safe relative paths within workspace")
    void shouldResolvePathInWorkspace() throws IOException {
        Path workspace = workspaceManager.createWorkspace(1L, 10L, 100L);
        Path dockerfile = Files.writeString(workspace.resolve("Dockerfile"), "FROM openjdk:21");

        Path resolved = workspaceManager.resolvePathInWorkspace(1L, 10L, 100L, "Dockerfile");
        assertThat(resolved).isEqualTo(dockerfile);
    }

    @Test
    @DisplayName("Should reject path traversal attempts within workspace")
    void shouldRejectPathTraversalInWorkspace() {
        workspaceManager.createWorkspace(1L, 10L, 100L);

        assertThatThrownBy(() -> workspaceManager.resolvePathInWorkspace(1L, 10L, 100L, "../outside.txt"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("directory traversal");

        assertThatThrownBy(() -> workspaceManager.resolvePathInWorkspace(1L, 10L, 100L, "/etc/passwd"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("absolute paths");
    }

    @Test
    @DisplayName("Should protect external target directory from deletion during cleanup when symlink is present")
    void shouldProtectTargetFromDeletionDuringSymlinkCleanup() throws IOException {
        Path externalProtectedDir = Files.createDirectories(tempDir.resolve("external-protected"));
        Path protectedFile = Files.writeString(externalProtectedDir.resolve("secret.txt"), "DO NOT DELETE");

        Path workspace = workspaceManager.createWorkspace(1L, 2L, 3L);
        Path symlinkInsideWorkspace = workspace.resolve("external_link");

        boolean linkCreated = tryCreateSymlinkOrJunction(symlinkInsideWorkspace, externalProtectedDir);
        try {
            if (linkCreated) {
                // Clean the workspace
                workspaceManager.cleanWorkspace(1L, 2L, 3L);

                // Workspace must be cleaned
                assertThat(Files.exists(workspace)).isFalse();

                // External protected directory and file MUST remain intact
                assertThat(Files.exists(externalProtectedDir)).isTrue();
                assertThat(Files.exists(protectedFile)).isTrue();
                assertThat(Files.readString(protectedFile)).isEqualTo("DO NOT DELETE");
            }
        } finally {
            if (linkCreated) {
                deleteSymlinkOrJunction(symlinkInsideWorkspace);
            }
        }
    }

    @Test
    @DisplayName("Should protect target directory if workspace root itself is replaced with a symlink")
    void shouldProtectTargetWhenWorkspaceRootIsSymlink() throws IOException {
        Path externalTargetDir = Files.createDirectories(tempDir.resolve("critical-host-data"));
        Path criticalFile = Files.writeString(externalTargetDir.resolve("data.db"), "CRITICAL DATA");

        Path workspacePath = workspaceManager.resolveWorkspacePath(10L, 20L, 30L);
        Files.createDirectories(workspacePath.getParent());

        boolean linkCreated = tryCreateSymlinkOrJunction(workspacePath, externalTargetDir);
        try {
            if (linkCreated) {
                // Clean the workspace
                workspaceManager.cleanWorkspace(10L, 20L, 30L);

                // The symlink link itself is removed
                assertThat(Files.exists(workspacePath, java.nio.file.LinkOption.NOFOLLOW_LINKS)).isFalse();

                // The target directory and its data MUST NOT be deleted
                assertThat(Files.exists(externalTargetDir)).isTrue();
                assertThat(Files.exists(criticalFile)).isTrue();
                assertThat(Files.readString(criticalFile)).isEqualTo("CRITICAL DATA");
            }
        } finally {
            if (linkCreated) {
                deleteSymlinkOrJunction(workspacePath);
            }
        }
    }

    @Test
    @DisplayName("Should detect and reject symlink escape attempts in workspace hierarchy")
    void shouldRejectSymlinkInWorkspaceHierarchy() throws IOException {
        Path externalDir = Files.createDirectories(tempDir.resolve("outside-target"));

        // Attempt to create a symlink at the user directory level pointing outside
        Path usersDir = Files.createDirectories(tempDir.resolve("users"));
        Path fakeUserLink = usersDir.resolve("999");

        boolean linkCreated = tryCreateSymlinkOrJunction(fakeUserLink, externalDir);
        try {
            if (linkCreated) {
                assertThatThrownBy(() -> workspaceManager.resolveWorkspacePath(999L, 1L, 1L))
                        .isInstanceOf(SecurityException.class);
            }
        } finally {
            if (linkCreated) {
                deleteSymlinkOrJunction(fakeUserLink);
            }
        }
    }

    private void deleteSymlinkOrJunction(Path link) {
        if (link == null) {
            return;
        }
        try {
            Files.deleteIfExists(link);
        } catch (Exception ignored) {
            if (System.getProperty("os.name").toLowerCase().contains("win")) {
                try {
                    new ProcessBuilder("cmd", "/c", "rmdir", link.toAbsolutePath().toString())
                            .redirectErrorStream(true)
                            .start()
                            .waitFor();
                } catch (Exception e) {
                    // ignored
                }
            }
        }
    }

    private boolean tryCreateSymlinkOrJunction(Path link, Path target) {
        try {
            Files.createSymbolicLink(link, target);
            return true;
        } catch (Exception ignored) {
            if (System.getProperty("os.name").toLowerCase().contains("win")) {
                try {
                    Process process = new ProcessBuilder("cmd", "/c", "mklink", "/J",
                            link.toAbsolutePath().toString(), target.toAbsolutePath().toString())
                            .redirectErrorStream(true)
                            .start();
                    return process.waitFor() == 0;
                } catch (Exception e) {
                    return false;
                }
            }
            return false;
        }
    }
}
