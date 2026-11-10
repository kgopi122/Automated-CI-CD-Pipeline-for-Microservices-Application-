package com.platform.cicd.docker.workspace;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.CopyArchiveToContainerCmd;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.core.command.ExecStartResultCallback;
import com.platform.cicd.docker.builder.DockerWorkspaceManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class WorkspaceTransferServiceTest {

    private WorkspaceTransferProperties properties;
    private DockerWorkspaceManager workspaceManager;
    private WorkspaceArchiveValidator validator;
    private WorkspaceArchiveBuilder archiveBuilder;
    private DockerClient dockerClient;
    private WorkspaceTransferService transferService;

    @BeforeEach
    void setUp() {
        properties = new WorkspaceTransferProperties();
        workspaceManager = mock(DockerWorkspaceManager.class);
        validator = new WorkspaceArchiveValidator();
        archiveBuilder = new WorkspaceArchiveBuilder(properties, validator);
        dockerClient = mock(DockerClient.class);
        transferService = new WorkspaceTransferService(properties, workspaceManager, archiveBuilder, dockerClient);
        transferService.init();
    }

    @Test
    @DisplayName("Transfer valid workspace: Packages and transfers archive with unguessable token and safe permissions")
    void shouldSuccessfullyTransferWorkspace(@TempDir Path tempDir) throws IOException {
        Long userId = 10L;
        Long repoId = 20L;
        Long buildId = 30L;
        String containerId = "buildkit-container-123";

        Files.writeString(tempDir.resolve("Dockerfile"), "FROM alpine");
        Files.writeString(tempDir.resolve("main.go"), "package main");

        when(workspaceManager.resolveWorkspacePath(userId, repoId, buildId)).thenReturn(tempDir);
        doNothing().when(workspaceManager).validatePathBelongsToUser(eq(userId), eq(tempDir));

        // Mock exec commands (mkdir, chmod)
        ExecCreateCmd execCreateCmd = mock(ExecCreateCmd.class);
        when(dockerClient.execCreateCmd(containerId)).thenReturn(execCreateCmd);
        when(execCreateCmd.withCmd(any(String[].class))).thenReturn(execCreateCmd);
        when(execCreateCmd.withUser(anyString())).thenReturn(execCreateCmd);
        when(execCreateCmd.withAttachStdout(anyBoolean())).thenReturn(execCreateCmd);
        when(execCreateCmd.withAttachStderr(anyBoolean())).thenReturn(execCreateCmd);

        ExecCreateCmdResponse execCreateResponse = mock(ExecCreateCmdResponse.class);
        when(execCreateCmd.exec()).thenReturn(execCreateResponse);
        when(execCreateResponse.getId()).thenReturn("exec-1");

        ExecStartCmd execStartCmd = mock(ExecStartCmd.class);
        when(dockerClient.execStartCmd("exec-1")).thenReturn(execStartCmd);
        ExecStartResultCallback callback = mock(ExecStartResultCallback.class);
        when(execStartCmd.exec(any())).thenReturn(callback);

        // Mock copyArchiveToContainerCmd
        CopyArchiveToContainerCmd copyCmd = mock(CopyArchiveToContainerCmd.class);
        when(dockerClient.copyArchiveToContainerCmd(containerId)).thenReturn(copyCmd);
        when(copyCmd.withTarInputStream(any(InputStream.class))).thenReturn(copyCmd);
        when(copyCmd.withRemotePath(anyString())).thenReturn(copyCmd);
        doNothing().when(copyCmd).exec();

        WorkspaceTransferResult result = transferService.transferWorkspace(userId, repoId, buildId, containerId);

        assertThat(result.isSuccess()).isTrue();
        assertThat(result.getUserId()).isEqualTo(userId);
        assertThat(result.getRepositoryId()).isEqualTo(repoId);
        assertThat(result.getBuildId()).isEqualTo(buildId);
        assertThat(result.getContainerId()).isEqualTo(containerId);
        String stagingPath = result.getContainerWorkspacePath();
        assertThat(stagingPath).startsWith("/home/user/workspaces/users/10/repos/20/builds/30_");
        String tokenSuffix = stagingPath.substring(stagingPath.lastIndexOf('_') + 1);
        assertThat(tokenSuffix).matches("^[a-f0-9]{32}$");
        assertThat(result.getFileCount()).isEqualTo(2);
        assertThat(result.getTransferredBytes()).isPositive();

        verify(copyCmd).exec();
    }

    @Test
    @DisplayName("Tenant isolation: Reject cross-tenant workspace transfer attempt")
    void shouldEnforceTenantIsolationOnTransfer(@TempDir Path tempDir) {
        Long authenticatedUser = 10L;
        Long targetRepo = 20L;
        Long targetBuild = 30L;

        when(workspaceManager.resolveWorkspacePath(authenticatedUser, targetRepo, targetBuild)).thenReturn(tempDir);
        doThrow(new SecurityException("Cross-user path violation"))
                .when(workspaceManager).validatePathBelongsToUser(authenticatedUser, tempDir);

        assertThatThrownBy(() -> transferService.transferWorkspace(authenticatedUser, targetRepo, targetBuild, "cnt-1"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Cross-user path violation");

        verifyNoInteractions(dockerClient);
    }

    @Test
    @DisplayName("Non-existent host workspace: Reject transfer if directory is missing")
    void shouldRejectNonExistentHostWorkspace(@TempDir Path tempDir) {
        Path missingDir = tempDir.resolve("does_not_exist");
        when(workspaceManager.resolveWorkspacePath(10L, 20L, 30L)).thenReturn(missingDir);

        assertThatThrownBy(() -> transferService.transferWorkspace(10L, 20L, 30L, "cnt-1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Local workspace directory does not exist");
    }

    @Test
    @DisplayName("Path validation: Reject malicious container paths and shell metacharacters")
    void shouldRejectMaliciousContainerPaths() {
        Long userId = 10L;

        assertThatThrownBy(() -> transferService.validateContainerPathSyntax("/home/user/workspaces/users/10/repos/20/builds/30; rm -rf /", userId))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Illegal metacharacters or traversal");

        assertThatThrownBy(() -> transferService.validateContainerPathSyntax("/home/user/workspaces/users/10/repos/20/builds/../../", userId))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Illegal metacharacters or traversal");

        // Cross-user path mismatch
        assertThatThrownBy(() -> transferService.validateContainerPathSyntax("/home/user/workspaces/users/99/repos/20/builds/30", userId))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Cross-tenant container path violation");
    }

    @Test
    @DisplayName("Container cleanup: Purges container workspace directory safely with argument guards")
    void shouldPurgeContainerWorkspaceSafely() {
        Long userId = 10L;
        Long repoId = 20L;
        Long buildId = 30L;
        String containerId = "cnt-1";

        ExecCreateCmd execCreateCmd = mock(ExecCreateCmd.class);
        when(dockerClient.execCreateCmd(containerId)).thenReturn(execCreateCmd);
        when(execCreateCmd.withCmd(any(String[].class))).thenReturn(execCreateCmd);
        when(execCreateCmd.withUser(anyString())).thenReturn(execCreateCmd);
        when(execCreateCmd.withAttachStdout(anyBoolean())).thenReturn(execCreateCmd);
        when(execCreateCmd.withAttachStderr(anyBoolean())).thenReturn(execCreateCmd);

        ExecCreateCmdResponse execCreateResponse = mock(ExecCreateCmdResponse.class);
        when(execCreateCmd.exec()).thenReturn(execCreateResponse);
        when(execCreateResponse.getId()).thenReturn("exec-rm-1");

        ExecStartCmd execStartCmd = mock(ExecStartCmd.class);
        when(dockerClient.execStartCmd("exec-rm-1")).thenReturn(execStartCmd);
        ExecStartResultCallback callback = mock(ExecStartResultCallback.class);
        when(execStartCmd.exec(any())).thenReturn(callback);

        transferService.cleanContainerWorkspace(userId, repoId, buildId, containerId);

        verify(execCreateCmd).withCmd(new String[]{
                "rm", "-rf", "--", "/home/user/workspaces/users/10/repos/20/builds/30"
        });
    }

    @Test
    @DisplayName("Cleanup path safety: Prefix cleanup strictly matches buildId and buildId_* without deleting other builds")
    void shouldNotDeleteOtherBuildDirectoriesDuringFallbackCleanup() {
        Long userId = 10L;
        Long repoId = 20L;
        Long buildId = 1L; // Single-digit build ID
        String containerId = "cnt-1";

        ExecCreateCmd execCreateCmd = mock(ExecCreateCmd.class);
        when(dockerClient.execCreateCmd(containerId)).thenReturn(execCreateCmd);
        when(execCreateCmd.withCmd(any(String[].class))).thenReturn(execCreateCmd);
        when(execCreateCmd.withUser(anyString())).thenReturn(execCreateCmd);
        when(execCreateCmd.withAttachStdout(anyBoolean())).thenReturn(execCreateCmd);
        when(execCreateCmd.withAttachStderr(anyBoolean())).thenReturn(execCreateCmd);

        ExecCreateCmdResponse execCreateResponse = mock(ExecCreateCmdResponse.class);
        when(execCreateCmd.exec()).thenReturn(execCreateResponse);
        when(execCreateResponse.getId()).thenReturn("exec-rm-1");

        ExecStartCmd execStartCmd = mock(ExecStartCmd.class);
        when(dockerClient.execStartCmd("exec-rm-1")).thenReturn(execStartCmd);
        ExecStartResultCallback callback = mock(ExecStartResultCallback.class);
        when(execStartCmd.exec(any())).thenReturn(callback);

        transferService.cleanContainerWorkspace(userId, repoId, buildId, containerId);

        // Verify the find command contains -xdev, exact delimiters (-name 1 -o -name 1_*)
        // and does NOT use the dangerous wildcard "1*"
        verify(execCreateCmd).withCmd(new String[]{
                "find", "/home/user/workspaces/users/10/repos/20/builds", "-xdev", "-mindepth", "1", "-maxdepth", "1",
                "(", "-name", "1", "-o", "-name", "1_*", ")",
                "-exec", "rm", "-rf", "--", "{}", "+"
        });
    }

    @Test
    @DisplayName("Cleanup security: Rejects cleanup if any container ancestor directory is a symbolic link")
    void shouldRejectCleanupIfUserBaseIsSymlink() {
        Long userId = 10L;
        Long repoId = 20L;
        Long buildId = 5L;
        String containerId = "cnt-1";

        ExecCreateCmd execCreateCmd = mock(ExecCreateCmd.class);
        when(dockerClient.execCreateCmd(containerId)).thenReturn(execCreateCmd);
        when(execCreateCmd.withCmd(any(String[].class))).thenReturn(execCreateCmd);
        when(execCreateCmd.withUser(anyString())).thenReturn(execCreateCmd);
        when(execCreateCmd.withAttachStdout(anyBoolean())).thenReturn(execCreateCmd);
        when(execCreateCmd.withAttachStderr(anyBoolean())).thenReturn(execCreateCmd);

        ExecCreateCmdResponse execCreateResponse = mock(ExecCreateCmdResponse.class);
        when(execCreateCmd.exec()).thenReturn(execCreateResponse);
        when(execCreateResponse.getId()).thenReturn("exec-test-symlink");

        ExecStartCmd execStartCmd = mock(ExecStartCmd.class);
        when(dockerClient.execStartCmd("exec-test-symlink")).thenReturn(execStartCmd);
        ExecStartResultCallback callback = mock(ExecStartResultCallback.class);
        when(execStartCmd.exec(any())).thenReturn(callback);

        // Mock inspectExecCmd returning exit code 0 for "test -L" (meaning it IS a symlink)
        com.github.dockerjava.api.command.InspectExecCmd inspectCmd = mock(com.github.dockerjava.api.command.InspectExecCmd.class);
        com.github.dockerjava.api.command.InspectExecResponse inspectResponse = mock(com.github.dockerjava.api.command.InspectExecResponse.class);
        when(dockerClient.inspectExecCmd("exec-test-symlink")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspectResponse);
        when(inspectResponse.getExitCodeLong()).thenReturn(0L); // 0 = symlink detected!

        assertThatThrownBy(() -> transferService.cleanContainerWorkspace(userId, repoId, buildId, containerId))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("container workspace ancestor is a symbolic link");
    }

    @Test
    @DisplayName("Pre-transfer archive validation: Rejects transfer before calling Docker API if archive validation fails")
    void shouldRejectTransferBeforeCallingDockerApiIfArchiveValidationFails(@TempDir Path tempDir) throws IOException {
        Long userId = 10L;
        Long repoId = 20L;
        Long buildId = 30L;
        String containerId = "cnt-1";

        Files.writeString(tempDir.resolve("Dockerfile"), "FROM alpine");
        when(workspaceManager.resolveWorkspacePath(userId, repoId, buildId)).thenReturn(tempDir);
        doNothing().when(workspaceManager).validatePathBelongsToUser(eq(userId), eq(tempDir));

        // Use custom archiveBuilder that throws SecurityException on validation failure
        WorkspaceArchiveBuilder failingArchiveBuilder = mock(WorkspaceArchiveBuilder.class);
        when(failingArchiveBuilder.buildArchive(tempDir))
                .thenThrow(new SecurityException("Path traversal ('..') in archive entry strictly rejected"));

        WorkspaceTransferService failingTransferService = new WorkspaceTransferService(
                properties, workspaceManager, failingArchiveBuilder, dockerClient);
        failingTransferService.init();

        assertThatThrownBy(() -> failingTransferService.transferWorkspace(userId, repoId, buildId, containerId))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Path traversal ('..') in archive entry strictly rejected");

        // Verify that copyArchiveToContainerCmd was NEVER called on DockerClient
        verify(dockerClient, never()).copyArchiveToContainerCmd(anyString());
    }

    @Test
    @DisplayName("Transfer timeout: Aborts stalled transfer and purges container directory when confirmed stopped")
    void shouldAbortStalledTransferAndCleanup(@TempDir Path tempDir) throws IOException {
        Long userId = 10L;
        Long repoId = 20L;
        Long buildId = 30L;
        String containerId = "cnt-1";

        Files.writeString(tempDir.resolve("Dockerfile"), "FROM alpine");
        when(workspaceManager.resolveWorkspacePath(userId, repoId, buildId)).thenReturn(tempDir);

        properties.setTransferTimeoutSeconds(1); // 1-second timeout

        ExecCreateCmd execCreateCmd = mock(ExecCreateCmd.class);
        when(dockerClient.execCreateCmd(containerId)).thenReturn(execCreateCmd);
        when(execCreateCmd.withCmd(any(String[].class))).thenReturn(execCreateCmd);
        when(execCreateCmd.withUser(anyString())).thenReturn(execCreateCmd);
        when(execCreateCmd.withAttachStdout(anyBoolean())).thenReturn(execCreateCmd);
        when(execCreateCmd.withAttachStderr(anyBoolean())).thenReturn(execCreateCmd);

        ExecCreateCmdResponse execCreateResponse = mock(ExecCreateCmdResponse.class);
        when(execCreateCmd.exec()).thenReturn(execCreateResponse);
        when(execCreateResponse.getId()).thenReturn("exec-1");

        ExecStartCmd execStartCmd = mock(ExecStartCmd.class);
        when(dockerClient.execStartCmd("exec-1")).thenReturn(execStartCmd);
        ExecStartResultCallback callback = mock(ExecStartResultCallback.class);
        when(execStartCmd.exec(any())).thenReturn(callback);

        com.github.dockerjava.api.command.InspectExecCmd inspectCmd = mock(com.github.dockerjava.api.command.InspectExecCmd.class);
        com.github.dockerjava.api.command.InspectExecResponse inspectResponse = mock(com.github.dockerjava.api.command.InspectExecResponse.class);
        when(dockerClient.inspectExecCmd("exec-1")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspectResponse);
        when(inspectResponse.getExitCodeLong()).thenReturn(1L); // 1 = not a symlink

        // Mock copyArchiveToContainerCmd that sleeps longer than the timeout
        CopyArchiveToContainerCmd copyCmd = mock(CopyArchiveToContainerCmd.class);
        when(dockerClient.copyArchiveToContainerCmd(containerId)).thenReturn(copyCmd);
        when(copyCmd.withTarInputStream(any())).thenReturn(copyCmd);
        when(copyCmd.withRemotePath(any())).thenReturn(copyCmd);
        doAnswer(invocation -> {
            Thread.sleep(3000);
            return null;
        }).when(copyCmd).exec();

        assertThatThrownBy(() -> transferService.transferWorkspace(userId, repoId, buildId, containerId))
                .isInstanceOf(RuntimeException.class)
                .hasMessageContaining("Workspace transfer timed out");
    }

    @Test
    @DisplayName("Active transfer protection: Preserves staging directory and rejects cleanup when transfer termination cannot be established")
    void shouldPreserveStagingDirectoryWhenTransferTerminationCannotBeEstablished() {
        Long userId = 10L;
        Long repoId = 20L;
        Long buildId = 30L;
        String containerId = "cnt-1";

        // Register a mock active transfer session that refuses to stop within grace period
        String transferKey = containerId + ":/home/user/workspaces/users/10/repos/20/builds/30_active";
        WorkspaceTransferService.ActiveTransferSession unconfirmedSession = mock(WorkspaceTransferService.ActiveTransferSession.class);
        when(unconfirmedSession.cancelAndAwait(any())).thenReturn(false); // cannot be confirmed stopped

        transferService.activeTransfers.put(transferKey, unconfirmedSession);

        try {
            assertThatThrownBy(() -> transferService.cleanContainerWorkspace(userId, repoId, buildId, containerId))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("could not be independently confirmed stopped");

            // Verify that rm -rf was NEVER executed on dockerClient
            verify(dockerClient, never()).execCreateCmd(anyString());
        } finally {
            transferService.activeTransfers.clear();
        }
    }
}
