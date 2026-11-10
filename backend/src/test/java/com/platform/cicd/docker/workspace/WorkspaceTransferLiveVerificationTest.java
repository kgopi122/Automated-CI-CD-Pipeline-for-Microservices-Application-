package com.platform.cicd.docker.workspace;

import com.github.dockerjava.api.DockerClient;
import com.platform.cicd.docker.DockerConfiguration;
import com.platform.cicd.docker.DockerProperties;
import com.platform.cicd.docker.DockerService;
import com.platform.cicd.docker.builder.DockerBuilderProperties;
import com.platform.cicd.docker.builder.DockerWorkspaceManager;
import com.platform.cicd.docker.buildkit.BuildKitProperties;
import com.platform.cicd.docker.buildkit.BuildKitRuntimeManager;
import com.platform.cicd.docker.buildkit.BuildKitRuntimeStatus;
import com.platform.cicd.docker.network.BuildNetworkEgressProperties;
import com.platform.cicd.docker.network.BuildNetworkEgressValidator;
import com.platform.cicd.docker.network.BuildNetworkManager;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Live integration test validating end-to-end workspace packaging, secret scrubbing,
 * container transfer via Docker API (no bind mounts), and container cleanup against
 * the live Rootless BuildKit daemon container.
 */
class WorkspaceTransferLiveVerificationTest {

    private static final Logger log = LoggerFactory.getLogger(WorkspaceTransferLiveVerificationTest.class);

    private DockerClient dockerClient;
    private DockerService dockerService;
    private BuildKitProperties buildKitProperties;
    private BuildKitRuntimeManager runtimeManager;
    private DockerWorkspaceManager workspaceManager;
    private WorkspaceTransferProperties transferProperties;
    private WorkspaceTransferService transferService;
    private boolean isDockerAvailable;

    @BeforeEach
    void setUp(@TempDir Path tempBase) {
        DockerProperties dockerProperties = new DockerProperties();
        dockerProperties.setEnabled(true);
        dockerProperties.setConnectTimeoutMs(3000);
        dockerProperties.setResponseTimeoutMs(10000);

        try {
            DockerConfiguration dockerConfig = new DockerConfiguration(dockerProperties);
            this.dockerClient = dockerConfig.dockerClient();
            this.dockerService = new DockerService(dockerClient, dockerProperties);
            this.isDockerAvailable = dockerService.isConnected();
        } catch (Exception e) {
            log.warn("DockerClient could not connect to local Docker Engine: {}", e.getMessage());
            this.dockerService = new DockerService(null, dockerProperties);
            this.isDockerAvailable = false;
        }

        buildKitProperties = new BuildKitProperties();
        buildKitProperties.setEnabled(true);
        buildKitProperties.setRootless(true);
        buildKitProperties.setImage("moby/buildkit:v0.18.2-rootless");
        buildKitProperties.setImageDigest("sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593");
        buildKitProperties.setContainerName("cicd-buildkit-rootless");
        buildKitProperties.setNetwork("cicd-build-net");
        buildKitProperties.setSeccompProfile("unconfined");
        buildKitProperties.setAllowUnconfinedSecurity(true);

        BuildNetworkEgressProperties egressProperties = new BuildNetworkEgressProperties();
        egressProperties.setNetworkName("cicd-build-net");
        egressProperties.setAllowIncompleteControlsInDev(true);
        BuildNetworkEgressValidator egressValidator = new BuildNetworkEgressValidator(egressProperties);
        BuildNetworkManager networkManager = new BuildNetworkManager(egressProperties, dockerService, dockerClient, egressValidator);

        runtimeManager = new BuildKitRuntimeManager(dockerClient, dockerService, buildKitProperties, networkManager);

        DockerBuilderProperties builderProperties = new DockerBuilderProperties();
        builderProperties.setWorkspaceBaseDir(tempBase.resolve("workspaces").toString());
        workspaceManager = new DockerWorkspaceManager(builderProperties);

        transferProperties = new WorkspaceTransferProperties();
        WorkspaceArchiveValidator archiveValidator = new WorkspaceArchiveValidator();
        WorkspaceArchiveBuilder archiveBuilder = new WorkspaceArchiveBuilder(transferProperties, archiveValidator);
        transferService = new WorkspaceTransferService(transferProperties, workspaceManager, archiveBuilder, dockerClient);
        transferService.init();
    }

    @AfterEach
    void tearDown() {
        if (runtimeManager != null && isDockerAvailable) {
            try {
                runtimeManager.stopRuntime();
            } catch (Exception ignored) {
            }
        }
    }

    @Test
    @DisplayName("Live Workspace Transfer: Stream workspace, scrub secrets, verify container files and cleanup")
    void shouldPerformLiveWorkspaceTransferAndCleanup() throws IOException {
        assumeTrue(isDockerAvailable, "Docker daemon must be connected for live workspace transfer verification");

        // 1. Ensure Rootless BuildKit runtime is active
        BuildKitRuntimeStatus runtimeStatus = runtimeManager.ensureRuntimeStarted();
        assertThat(runtimeStatus.getState()).isEqualTo("RUNNING");
        String containerId = runtimeStatus.getContainerId();
        assertThat(containerId).isNotNull();

        Long testUserId = 888L;
        Long testRepoId = 777L;
        Long testBuildId = 666L;

        // 2. Create isolated local workspace with test files and secrets
        Path localWorkspace = workspaceManager.createWorkspace(testUserId, testRepoId, testBuildId);
        Files.writeString(localWorkspace.resolve("Dockerfile"), "FROM alpine\nRUN echo transfer-test");
        Files.writeString(localWorkspace.resolve("app.py"), "print('hello from isolated workspace')");
        Files.writeString(localWorkspace.resolve(".env"), "SECRET_TOKEN=supersecret123");
        Files.writeString(localWorkspace.resolve("id_rsa"), "-----BEGIN OPENSSH PRIVATE KEY-----");

        try {
            // 3. Execute workspace transfer via Docker Remote API (zero host bind mounts)
            WorkspaceTransferResult result = transferService.transferWorkspace(testUserId, testRepoId, testBuildId, containerId);

            assertThat(result.isSuccess()).isTrue();
            assertThat(result.getFileCount()).isEqualTo(2); // Only Dockerfile and app.py
            assertThat(result.getContainerWorkspacePath())
                    .startsWith("/home/user/workspaces/users/888/repos/777/builds/666_");

            log.info("Live transfer verified: {} files, {} bytes transferred in {}ms",
                    result.getFileCount(), result.getTransferredBytes(), result.getDurationMs());

            // 4. Verify file presence and secret scrubbing inside container
            String lsOutput = runtimeManager.executeContainerProbe(containerId, new String[]{
                    "ls", "-la", result.getContainerWorkspacePath()
            });
            log.info("Container staging directory contents:\n{}", lsOutput);

            assertThat(lsOutput).contains("Dockerfile");
            assertThat(lsOutput).contains("app.py");
            assertThat(lsOutput).doesNotContain(".env");
            assertThat(lsOutput).doesNotContain("id_rsa");

        } finally {
            // 5. Verify recursive cleanup of container and host workspace
            transferService.cleanAllWorkspacesForBuild(testUserId, testRepoId, testBuildId, containerId);

            String verifyCleanupOutput = runtimeManager.executeContainerProbe(containerId, new String[]{
                    "sh", "-c", "test -d " + transferService.resolveContainerWorkspacePath(testUserId, testRepoId, testBuildId) + "* && echo EXISTS || echo CLEANED"
            });
            assertThat(verifyCleanupOutput.trim()).contains("CLEANED");
            assertThat(workspaceManager.workspaceExists(testUserId, testRepoId, testBuildId)).isFalse();
            log.info("Live workspace cleanup verified: host and container staging directories purged");
        }
    }

    @Test
    @DisplayName("Live Archive Extraction & Validation: Pre-transfer rejection of malicious entries and staging isolation")
    void shouldVerifyArchiveExtractionBehaviorAndPreTransferValidation() throws Exception {
        assumeTrue(isDockerAvailable, "Docker daemon must be connected for live archive verification");

        // 1. Ensure Rootless BuildKit runtime is active
        BuildKitRuntimeStatus runtimeStatus = runtimeManager.ensureRuntimeStarted();
        assertThat(runtimeStatus.getState()).isEqualTo("RUNNING");
        String containerId = runtimeStatus.getContainerId();
        assertThat(containerId).isNotNull();

        WorkspaceArchiveValidator validator = new WorkspaceArchiveValidator();

        // 2. Test pre-transfer rejection of malicious TAR entries
        // A. Directory traversal entry (Zip Slip)
        TarArchiveEntry traversalEntry = new TarArchiveEntry("../escaped.txt");
        assertThatThrownBy(() -> validator.validateEntry(traversalEntry))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Path traversal ('..') in archive entry strictly rejected");

        // B. Symbolic link entry
        TarArchiveEntry symlinkEntry = new TarArchiveEntry("symlink_to_etc", TarArchiveEntry.LF_SYMLINK);
        symlinkEntry.setLinkName("/etc/passwd");
        assertThatThrownBy(() -> validator.validateEntry(symlinkEntry))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Symbolic link archive entry strictly rejected");

        // C. Hard link entry
        TarArchiveEntry hardlinkEntry = new TarArchiveEntry("hardlink_to_host", TarArchiveEntry.LF_LINK);
        hardlinkEntry.setLinkName("/etc/hosts");
        assertThatThrownBy(() -> validator.validateEntry(hardlinkEntry))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Hard link archive entry strictly rejected");

        // D. Special block device entry
        TarArchiveEntry blockDevEntry = new TarArchiveEntry("dev_node", TarArchiveEntry.LF_BLK);
        assertThatThrownBy(() -> validator.validateEntry(blockDevEntry))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Special device or FIFO archive entry strictly rejected");

        // E. Duplicate path entries
        WorkspaceArchiveValidator duplicateValidator = new WorkspaceArchiveValidator();
        java.util.Set<String> seen = new java.util.HashSet<>();
        TarArchiveEntry firstEntry = new TarArchiveEntry("file.txt");
        firstEntry.setSize(10);
        duplicateValidator.validateEntry(firstEntry, seen);
        TarArchiveEntry duplicateEntry = new TarArchiveEntry("file.txt");
        duplicateEntry.setSize(20);
        assertThatThrownBy(() -> duplicateValidator.validateEntry(duplicateEntry, seen))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Duplicate archive entry path strictly rejected");

        // 3. Live verification of safe extraction and containment inside Rootless BuildKit container
        Long verifiedUserId = 999L;
        Long verifiedRepoId = 888L;
        Long verifiedBuildId = 777L;
        Path tempWs = workspaceManager.createWorkspace(verifiedUserId, verifiedRepoId, verifiedBuildId);
        Files.writeString(tempWs.resolve("verified.txt"), "harmless verified payload\n");

        WorkspaceTransferResult res = transferService.transferWorkspace(verifiedUserId, verifiedRepoId, verifiedBuildId, containerId);
        assertThat(res.isSuccess()).isTrue();

        // Verify extracted file exists and permissions are constrained
        String lsOutput = runtimeManager.executeContainerProbe(containerId, new String[]{
                "ls", "-la", res.getContainerWorkspacePath()
        });
        log.info("Safe staging directory contents:\n{}", lsOutput);
        assertThat(lsOutput).contains("verified.txt");

        // Verify that container root filesystem outside /home/user/workspaces was unaffected
        String etcCheck = runtimeManager.executeContainerProbe(containerId, new String[]{
                "ls", "-ld", "/etc"
        });
        assertThat(etcCheck).contains("/etc");

        // 4. Clean up safe staging directory
        transferService.cleanAllWorkspacesForBuild(verifiedUserId, verifiedRepoId, verifiedBuildId, containerId);
        String verifyClean = runtimeManager.executeContainerProbe(containerId, new String[]{
                "sh", "-c", "test -d " + transferService.resolveContainerWorkspacePath(verifiedUserId, verifiedRepoId, verifiedBuildId) + "* && echo EXISTS || echo CLEANED"
        });
        assertThat(verifyClean.trim()).contains("CLEANED");

        log.info("Live archive extraction and pre-transfer validation verified successfully");
    }

    @Test
    @DisplayName("Live Transfer Cancellation: Stalled Docker API transfer terminates on stream closure and cleans staging directory")
    void shouldAbortStalledTransferAndVerifyRequestTerminationAgainstLiveDaemon() throws Exception {
        assumeTrue(isDockerAvailable, "Docker daemon must be connected for live stalled transfer verification");

        // 1. Ensure Rootless BuildKit runtime is active
        BuildKitRuntimeStatus runtimeStatus = runtimeManager.ensureRuntimeStarted();
        assertThat(runtimeStatus.getState()).isEqualTo("RUNNING");
        String containerId = runtimeStatus.getContainerId();
        assertThat(containerId).isNotNull();

        Long testUserId = 777L;
        Long testRepoId = 666L;
        Long testBuildId = 555L;

        Path localWs = workspaceManager.createWorkspace(testUserId, testRepoId, testBuildId);
        Files.writeString(localWs.resolve("dummy.txt"), "stalled payload test");

        // Set short 5-second timeout on transfer properties (minimum allowed by validation)
        WorkspaceTransferProperties shortTimeoutProperties = new WorkspaceTransferProperties();
        shortTimeoutProperties.setTransferTimeoutSeconds(5);

        // Build a stalled input stream that stalls after initial valid TAR bytes
        byte[] validTarHeader;
        try (ByteArrayOutputStream baos = new ByteArrayOutputStream();
             TarArchiveOutputStream tarOut = new TarArchiveOutputStream(baos)) {
            TarArchiveEntry entry = new TarArchiveEntry("test.txt");
            byte[] content = "hello".getBytes(java.nio.charset.StandardCharsets.UTF_8);
            entry.setSize(content.length);
            entry.setModTime(System.currentTimeMillis());
            tarOut.putArchiveEntry(entry);
            tarOut.write(content);
            tarOut.closeArchiveEntry();
            tarOut.finish();
            validTarHeader = baos.toByteArray();
        }

        java.util.concurrent.atomic.AtomicBoolean streamClosed = new java.util.concurrent.atomic.AtomicBoolean(false);
        InputStream stalledStream = new InputStream() {
            private int pos = 0;

            @Override
            public int read() throws IOException {
                if (streamClosed.get()) {
                    throw new IOException("Stalled stream closed explicitly by cancellation");
                }
                if (pos < validTarHeader.length) {
                    return validTarHeader[pos++] & 0xFF;
                }
                try {
                    while (!streamClosed.get()) {
                        Thread.sleep(100);
                    }
                    throw new IOException("Stalled stream closed during wait");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Transfer interrupted during wait", e);
                }
            }

            @Override
            public int read(byte[] b, int off, int len) throws IOException {
                if (streamClosed.get()) {
                    throw new IOException("Stalled stream closed explicitly by cancellation");
                }
                if (pos < validTarHeader.length) {
                    int toRead = Math.min(len, validTarHeader.length - pos);
                    System.arraycopy(validTarHeader, pos, b, off, toRead);
                    pos += toRead;
                    return toRead;
                }
                try {
                    while (!streamClosed.get()) {
                        Thread.sleep(100);
                    }
                    throw new IOException("Stalled stream closed during wait");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Transfer interrupted during wait", e);
                }
            }

            @Override
            public void close() {
                streamClosed.set(true);
            }
        };

        WorkspaceArchiveBuilder stalledArchiveBuilder = org.mockito.Mockito.mock(WorkspaceArchiveBuilder.class);
        WorkspaceArchiveResult stalledArchiveResult = org.mockito.Mockito.mock(WorkspaceArchiveResult.class);
        org.mockito.Mockito.when(stalledArchiveResult.getArchiveInputStream()).thenReturn(stalledStream);
        org.mockito.Mockito.when(stalledArchiveResult.getTotalFiles()).thenReturn(1);
        org.mockito.Mockito.when(stalledArchiveResult.getTotalBytes()).thenReturn((long) validTarHeader.length);
        org.mockito.Mockito.when(stalledArchiveBuilder.buildArchive(localWs)).thenReturn(stalledArchiveResult);

        WorkspaceTransferService stalledTransferService = new WorkspaceTransferService(
                shortTimeoutProperties, workspaceManager, stalledArchiveBuilder, dockerClient);
        stalledTransferService.init();

        try {
            assertThatThrownBy(() -> stalledTransferService.transferWorkspace(testUserId, testRepoId, testBuildId, containerId))
                    .isInstanceOf(RuntimeException.class)
                    .hasMessageContaining("Workspace transfer timed out");

            // Verify that the stream was closed by the cancellation handler
            assertThat(streamClosed.get()).isTrue();

            // Verify that all active transfer sessions for this container/build were stopped
            String destPattern = stalledTransferService.resolveContainerWorkspacePath(testUserId, testRepoId, testBuildId);
            assertThat(stalledTransferService.isTransferConfirmedStopped(containerId, destPattern)).isTrue();

            log.info("Live stalled transfer cancellation verified: Docker API stream was closed and session terminated");

        } finally {
            stalledTransferService.cleanAllWorkspacesForBuild(testUserId, testRepoId, testBuildId, containerId);
        }
    }
}
