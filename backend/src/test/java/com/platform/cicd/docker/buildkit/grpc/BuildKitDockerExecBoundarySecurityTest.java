package com.platform.cicd.docker.buildkit.grpc;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectImageCmd;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.core.command.ExecStartResultCallback;
import com.platform.cicd.docker.buildkit.BuildKitProperties;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * Step 10.7.1.4.6 Security Audit: Docker Exec Boundary and BuildKit Proxy Upstream Verification.
 *
 * <p>Validates:
 * 1. Container Identity: Pinned container ID, rejection of stopped/replaced/recreated containers, rootless user verification.
 * 2. Cryptographic Provenance: Approved image tags and verified SHA256 repoDigests.
 * 3. Runtime Security: Privileged mode rejection, host network/userns rejection, host Docker socket mount rejection.
 * 4. Docker Exec Restrictions: Pinned static vectors only, rejection of arbitrary commands, shell wrappers, extra args, and env overrides.
 * 5. Target Isolation: Operations cannot target unverified or foreign container IDs.
 * 6. Resilience & Safety: Docker unavailability, exec timeout, cancellation, bounded output size limits, and log redaction.
 */
class BuildKitDockerExecBoundarySecurityTest {

    private DockerClient dockerClient;
    private BuildKitProperties properties;
    private BuildKitAuthenticatedGrpcProxy proxy;

    private InspectContainerCmd inspectContainerCmd;
    private InspectContainerResponse inspectContainerResponse;
    private InspectContainerResponse.ContainerState containerState;
    private ContainerConfig containerConfig;
    private HostConfig hostConfig;

    private InspectImageCmd inspectImageCmd;
    private InspectImageResponse inspectImageResponse;

    private static final String CONTAINER_NAME = "cicd-buildkit-rootless";
    private static final String VALID_CONTAINER_ID = "c0ffee1234567890abcdef1234567890abcdef1234567890abcdef1234567890";
    private static final String APPROVED_IMAGE = "moby/buildkit:v0.18.2-rootless";
    private static final String APPROVED_DIGEST = "sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593";

    @BeforeEach
    void setUp() {
        dockerClient = mock(DockerClient.class);
        properties = new BuildKitProperties();
        properties.setContainerName(CONTAINER_NAME);
        properties.setImage(APPROVED_IMAGE);
        properties.setImageDigest(APPROVED_DIGEST);
        properties.setAllowUnconfinedSecurity(false);

        inspectContainerCmd = mock(InspectContainerCmd.class);
        inspectContainerResponse = mock(InspectContainerResponse.class);
        containerState = mock(InspectContainerResponse.ContainerState.class);
        containerConfig = mock(ContainerConfig.class);
        hostConfig = mock(HostConfig.class);

        when(dockerClient.inspectContainerCmd(anyString())).thenReturn(inspectContainerCmd);
        when(inspectContainerCmd.exec()).thenReturn(inspectContainerResponse);

        when(inspectContainerResponse.getId()).thenReturn(VALID_CONTAINER_ID);
        when(inspectContainerResponse.getState()).thenReturn(containerState);
        when(containerState.getRunning()).thenReturn(true);
        when(containerState.getStatus()).thenReturn("running");

        when(inspectContainerResponse.getConfig()).thenReturn(containerConfig);
        when(containerConfig.getUser()).thenReturn("1000:1000");
        when(containerConfig.getImage()).thenReturn(APPROVED_IMAGE);

        when(inspectContainerResponse.getHostConfig()).thenReturn(hostConfig);
        when(hostConfig.getPrivileged()).thenReturn(false);
        when(hostConfig.getNetworkMode()).thenReturn("cicd-build-net");
        when(hostConfig.getUsernsMode()).thenReturn("");
        when(hostConfig.getBinds()).thenReturn(new Bind[0]);
        when(hostConfig.getSecurityOpts()).thenReturn(List.of());

        inspectImageCmd = mock(InspectImageCmd.class);
        inspectImageResponse = mock(InspectImageResponse.class);
        when(dockerClient.inspectImageCmd(anyString())).thenReturn(inspectImageCmd);
        when(inspectImageCmd.exec()).thenReturn(inspectImageResponse);
        when(inspectImageResponse.getRepoDigests()).thenReturn(List.of("moby/buildkit@" + APPROVED_DIGEST));

        proxy = new BuildKitAuthenticatedGrpcProxy(
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                dockerClient,
                properties
        );
    }

    // =========================================================================
    // 1. Container Identity & Pinned ID Tests
    // =========================================================================

    @Test
    @DisplayName("Container Identity: Resolves and pins valid BuildKit container ID successfully")
    void shouldResolveAndPinValidContainerId() {
        String resolvedId = proxy.verifyAndResolveContainer();
        assertThat(resolvedId).isEqualTo(VALID_CONTAINER_ID);
        assertThat(proxy.getPinnedContainerId()).isEqualTo(VALID_CONTAINER_ID);
    }

    @Test
    @DisplayName("Container Identity: Explicitly pinned container ID mismatch is rejected with SecurityException")
    void shouldRejectUnexpectedContainerId() {
        proxy.pinContainerId("expected-pinned-container-id-99999");

        assertThatThrownBy(() -> proxy.verifyAndResolveContainer())
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Unexpected container ID or container replacement detected")
                .hasMessageContaining("expected-pinned-container-id-99999");
    }

    @Test
    @DisplayName("Container Identity: Container replacement / recreation is detected and rejected")
    void shouldRejectRecreatedOrReplacedContainer() {
        // First inspection pins the ID
        String firstId = proxy.verifyAndResolveContainer();
        assertThat(firstId).isEqualTo(VALID_CONTAINER_ID);

        // Container is recreated behind the scenes with a different ID
        when(inspectContainerResponse.getId()).thenReturn("recreated-container-id-000000000000000000000000");

        assertThatThrownBy(() -> proxy.verifyAndResolveContainer())
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Unexpected container ID or container replacement detected");
    }

    @Test
    @DisplayName("Container Identity: Stopped container is rejected with UNAVAILABLE")
    void shouldRejectStoppedContainer() {
        when(containerState.getRunning()).thenReturn(false);
        when(containerState.getStatus()).thenReturn("exited");

        assertThatThrownBy(() -> proxy.verifyAndResolveContainer())
                .isInstanceOf(StatusRuntimeException.class)
                .hasMessageContaining("UNAVAILABLE")
                .hasMessageContaining("stopped or unhealthy (state: exited)");
    }

    @Test
    @DisplayName("Container Identity: Root user (UID 0) is strictly rejected")
    void shouldRejectRootUser() {
        when(containerConfig.getUser()).thenReturn("root");
        assertThatThrownBy(() -> proxy.verifyAndResolveContainer())
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("must run as unprivileged rootless user");

        when(containerConfig.getUser()).thenReturn("0");
        assertThatThrownBy(() -> proxy.verifyAndResolveContainer())
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("must run as unprivileged rootless user");

        when(containerConfig.getUser()).thenReturn("0:0");
        assertThatThrownBy(() -> proxy.verifyAndResolveContainer())
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("must run as unprivileged rootless user");
    }

    // =========================================================================
    // 2. Cryptographic Provenance & Image Verification Tests
    // =========================================================================

    @Test
    @DisplayName("Provenance: Container image digest mismatch is strictly rejected")
    void shouldRejectImageDigestMismatch() {
        when(inspectImageResponse.getRepoDigests()).thenReturn(List.of(
                "moby/buildkit@sha256:0000000000000000000000000000000000000000000000000000000000000000"
        ));

        assertThatThrownBy(() -> proxy.verifyAndResolveContainer())
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("image digest mismatch");
    }

    @Test
    @DisplayName("Provenance: Unapproved or missing container image is rejected")
    void shouldRejectUnapprovedImage() {
        when(containerConfig.getImage()).thenReturn("malicious-repo/unapproved:latest");

        assertThatThrownBy(() -> proxy.verifyAndResolveContainer())
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("unapproved image");
    }

    // =========================================================================
    // 3. Runtime Security Configuration Tests
    // =========================================================================

    @Test
    @DisplayName("Security: Privileged mode execution is strictly rejected")
    void shouldRejectPrivilegedContainer() {
        when(hostConfig.getPrivileged()).thenReturn(true);

        assertThatThrownBy(() -> proxy.verifyAndResolveContainer())
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("running in privileged mode");
    }

    @Test
    @DisplayName("Security: Host network mode is strictly rejected")
    void shouldRejectHostNetworkMode() {
        when(hostConfig.getNetworkMode()).thenReturn("host");

        assertThatThrownBy(() -> proxy.verifyAndResolveContainer())
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("running with host network mode");
    }

    @Test
    @DisplayName("Security: Host user namespace mode is strictly rejected")
    void shouldRejectHostUserNamespaceMode() {
        when(hostConfig.getUsernsMode()).thenReturn("host");

        assertThatThrownBy(() -> proxy.verifyAndResolveContainer())
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("host user namespace mode");
    }

    @Test
    @DisplayName("Security: Mounted host Docker socket is strictly rejected")
    void shouldRejectHostDockerSocketMount() {
        Bind socketBind = mock(Bind.class);
        when(socketBind.getPath()).thenReturn("/var/run/docker.sock");
        when(hostConfig.getBinds()).thenReturn(new Bind[]{socketBind});

        assertThatThrownBy(() -> proxy.verifyAndResolveContainer())
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Host Docker socket is mounted");
    }

    @Test
    @DisplayName("Security: Unconfined security profiles are rejected when allowUnconfinedSecurity=false")
    void shouldRejectUnconfinedSecurityProfile() {
        when(hostConfig.getSecurityOpts()).thenReturn(List.of("seccomp=unconfined"));

        assertThatThrownBy(() -> proxy.verifyAndResolveContainer())
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("unconfined security profile: seccomp=unconfined");
    }

    // =========================================================================
    // 4. Docker Exec Restrictions Tests
    // =========================================================================

    @Test
    @DisplayName("Docker Exec: Arbitrary commands and shell wrappers are strictly rejected")
    void shouldRejectArbitraryCommandExecution() {
        assertThatThrownBy(() -> proxy.executeScopedDaemonProbe(VALID_CONTAINER_ID, new String[]{"cat", "/etc/shadow"}))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Rejected unapproved command execution");

        assertThatThrownBy(() -> proxy.executeScopedDaemonProbe(VALID_CONTAINER_ID, new String[]{"sh", "-c", "whoami"}))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Rejected unapproved command execution");

        assertThatThrownBy(() -> proxy.executeScopedDaemonProbe(VALID_CONTAINER_ID, new String[]{"/bin/sh", "-c", "id"}))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Rejected unapproved command execution");
    }

    @Test
    @DisplayName("Docker Exec: Extra arguments appended to approved vectors are rejected")
    void shouldRejectExtraArguments() {
        String[] tamperedCmd = new String[]{
                "buildctl", "debug", "info", "--format", "{{json .}}", "--malicious-extra-arg"
        };

        assertThatThrownBy(() -> proxy.executeScopedDaemonProbe(VALID_CONTAINER_ID, tamperedCmd))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Rejected unapproved command execution");
    }

    @Test
    @DisplayName("Docker Exec: Environment overrides are strictly rejected")
    void shouldRejectEnvironmentOverrides() {
        Map<String, String> envOverrides = Map.of("DOCKER_HOST", "tcp://evil.attacker.com:2375");

        assertThatThrownBy(() -> proxy.executeScopedDaemonProbe(VALID_CONTAINER_ID, BuildKitAuthenticatedGrpcProxy.PINNED_CMD_INFO, envOverrides))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Environment overrides are prohibited");
    }

    @Test
    @DisplayName("Docker Exec: Exec operation cannot target unverified or foreign container ID")
    void shouldRejectExecTargetingDifferentContainer() {
        assertThatThrownBy(() -> proxy.executeScopedDaemonProbe("unauthorized-foreign-container-id", BuildKitAuthenticatedGrpcProxy.PINNED_CMD_INFO))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Exec operation cannot target unverified container ID");
    }

    // =========================================================================
    // 5. Resilience, Limits & Log Redaction Tests
    // =========================================================================

    @Test
    @DisplayName("Resilience: Docker daemon unavailable is handled as UNAVAILABLE")
    void shouldHandleDockerDaemonUnavailable() {
        when(inspectContainerCmd.exec()).thenThrow(new RuntimeException("Connection refused (named pipe unreachable)"));

        assertThatThrownBy(() -> proxy.verifyAndResolveContainer())
                .isInstanceOf(StatusRuntimeException.class)
                .hasMessageContaining("UNAVAILABLE")
                .hasMessageContaining("Failed to inspect BuildKit container");
    }

    @Test
    @DisplayName("Resilience: Docker exec timeout returns DEADLINE_EXCEEDED")
    void shouldHandleExecTimeout() throws Exception {
        properties.setTimeoutSeconds(1);

        ExecCreateCmd execCreateCmd = mock(ExecCreateCmd.class);
        ExecCreateCmdResponse execCreateResp = mock(ExecCreateCmdResponse.class);
        when(dockerClient.execCreateCmd(anyString())).thenReturn(execCreateCmd);
        when(execCreateCmd.withCmd(any(String[].class))).thenReturn(execCreateCmd);
        when(execCreateCmd.withAttachStdout(true)).thenReturn(execCreateCmd);
        when(execCreateCmd.withAttachStderr(true)).thenReturn(execCreateCmd);
        when(execCreateCmd.withUser(anyString())).thenReturn(execCreateCmd);
        when(execCreateCmd.exec()).thenReturn(execCreateResp);
        when(execCreateResp.getId()).thenReturn("exec-timeout-id-123");

        ExecStartCmd execStartCmd = mock(ExecStartCmd.class);
        when(dockerClient.execStartCmd(anyString())).thenReturn(execStartCmd);

        assertThatThrownBy(() -> proxy.executeScopedDaemonProbe(VALID_CONTAINER_ID, BuildKitAuthenticatedGrpcProxy.PINNED_CMD_INFO))
                .isInstanceOf(StatusRuntimeException.class)
                .hasMessageContaining("DEADLINE_EXCEEDED")
                .hasMessageContaining("timed out");
    }

    @Test
    @DisplayName("Resilience: Output size limits prevent unbounded memory consumption")
    void shouldEnforceOutputSizeLimit() {
        BuildKitAuthenticatedGrpcProxy.BoundedByteArrayOutputStream stream =
                new BuildKitAuthenticatedGrpcProxy.BoundedByteArrayOutputStream(100);

        byte[] smallData = new byte[50];
        stream.write(smallData, 0, 50);
        assertThat(stream.size()).isEqualTo(50);

        byte[] oversizedData = new byte[60];
        assertThatThrownBy(() -> stream.write(oversizedData, 0, 60))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Output exceeded limit of 100 bytes");
    }

    @Test
    @DisplayName("Security: Credentials and auth tokens are not leaked in toString()")
    void shouldNotLeakCredentialsInToString() {
        String stringRep = proxy.toString();
        assertThat(stringRep).doesNotContain("0123456789abcdef");
        assertThat(stringRep).contains("authConfigured=true");
        assertThat(stringRep).contains("host=127.0.0.1");
    }
}
