package com.platform.cicd.docker.buildkit;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectImageCmd;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.command.TopContainerCmd;
import com.github.dockerjava.api.command.TopContainerResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Bind;
import com.github.dockerjava.api.model.Capability;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Volume;
import com.platform.cicd.docker.DockerService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class BuildKitRuntimeManagerTest {

    @Mock
    private DockerClient dockerClient;

    @Mock
    private DockerService dockerService;

    @Mock
    private InspectContainerResponse inspectResponse;

    @Mock
    private HostConfig hostConfig;

    @Mock
    private ContainerConfig containerConfig;

    @Mock
    private InspectImageCmd inspectImageCmd;

    @Mock
    private InspectImageResponse inspectImageResponse;

    @Mock
    private TopContainerCmd topContainerCmd;

    @Mock
    private TopContainerResponse topContainerResponse;

    private BuildKitProperties properties;
    private BuildKitRuntimeManager runtimeManager;

    @BeforeEach
    void setUp() {
        properties = new BuildKitProperties();
        properties.setEnabled(true);
        properties.setRootless(true);
        properties.setImage("moby/buildkit:v0.18.2-rootless");
        properties.setImageDigest("sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593");
        properties.setContainerName("cicd-buildkit-rootless");
        properties.setNetwork("cicd-build-net");

        runtimeManager = new BuildKitRuntimeManager(dockerClient, dockerService, properties);
    }

    @Test
    @DisplayName("Should report disabled status and perform no operations when runtime is disabled")
    void shouldReportDisabledWhenConfiguredDisabled() {
        properties.setEnabled(false);

        assertThat(runtimeManager.isAvailable()).isFalse();

        BuildKitRuntimeStatus status = runtimeManager.getStatus();
        assertThat(status.getState()).isEqualTo("DISABLED");
        assertThat(status.isAvailable()).isFalse();
        assertThat(status.getImageProvenance()).isEqualTo(BuildKitImageProvenance.UNVERIFIED);
        assertThat(status.isRootlessExecutionVerified()).isFalse();

        BuildKitRuntimeStatus started = runtimeManager.ensureRuntimeStarted();
        assertThat(started.getState()).isEqualTo("DISABLED");

        runtimeManager.stopRuntime();
        verify(dockerClient, never()).listContainersCmd();
    }

    @Test
    @DisplayName("Should report OFFLINE when Docker daemon is not connected")
    void shouldReportOfflineWhenDockerDaemonNotConnected() {
        when(dockerService.isConnected()).thenReturn(false);

        assertThat(runtimeManager.isAvailable()).isFalse();

        BuildKitRuntimeStatus status = runtimeManager.getStatus();
        assertThat(status.getState()).isEqualTo("OFFLINE");
        assertThat(status.getMessage()).contains("unreachable");
        assertThat(status.getImageProvenance()).isEqualTo(BuildKitImageProvenance.UNVERIFIED);
        assertThat(status.isRootlessExecutionVerified()).isFalse();
    }

    @Test
    @DisplayName("Should report OFFLINE when DockerClient bean is null")
    void shouldReportOfflineWhenDockerClientIsNull() {
        BuildKitRuntimeManager nullClientManager = new BuildKitRuntimeManager(null, dockerService, properties);

        assertThat(nullClientManager.isAvailable()).isFalse();
        assertThat(nullClientManager.getStatus().getState()).isEqualTo("OFFLINE");
        assertThat(nullClientManager.getStatus().getImageProvenance()).isEqualTo(BuildKitImageProvenance.UNVERIFIED);
    }

    // -------------------------------------------------------------
    // Image Provenance Tests
    // -------------------------------------------------------------

    @Test
    @DisplayName("Should return UNVERIFIED provenance when Docker daemon is not connected")
    void shouldReturnUnverifiedProvenanceWhenDockerNotConnected() {
        when(dockerService.isConnected()).thenReturn(false);

        BuildKitImageProvenance provenance = runtimeManager.verifyImageProvenance("moby/buildkit:v0.18.2-rootless");
        assertThat(provenance).isEqualTo(BuildKitImageProvenance.UNVERIFIED);
    }

    @Test
    @DisplayName("Should return VERIFIED provenance when local repoDigests match approved digest")
    void shouldReturnVerifiedProvenanceWhenRepoDigestsMatch() {
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerClient.inspectImageCmd(anyString())).thenReturn(inspectImageCmd);
        when(inspectImageCmd.exec()).thenReturn(inspectImageResponse);
        when(inspectImageResponse.getId()).thenReturn("sha256:1234567890abcdef");
        when(inspectImageResponse.getRepoDigests()).thenReturn(List.of(
                "moby/buildkit@sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593"
        ));

        BuildKitImageProvenance provenance = runtimeManager.verifyImageProvenance("moby/buildkit:v0.18.2-rootless");
        assertThat(provenance).isEqualTo(BuildKitImageProvenance.VERIFIED);
    }

    @Test
    @DisplayName("Should return VERIFIED provenance when local repoDigests match approved platform child digest")
    void shouldReturnVerifiedProvenanceWhenRepoDigestsMatchPlatformChildDigest() {
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerClient.inspectImageCmd(anyString())).thenReturn(inspectImageCmd);
        when(inspectImageCmd.exec()).thenReturn(inspectImageResponse);
        when(inspectImageResponse.getId()).thenReturn("sha256:abcdef1234567890");
        when(inspectImageResponse.getRepoDigests()).thenReturn(List.of(
                "moby/buildkit@sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a"
        ));

        BuildKitImageProvenance provenance = runtimeManager.verifyImageProvenance("moby/buildkit:v0.18.2-rootless");
        assertThat(provenance).isEqualTo(BuildKitImageProvenance.VERIFIED);
    }

    @Test
    @DisplayName("Should return UNVERIFIED provenance when image is not present in local Docker repository")
    void shouldReturnUnverifiedProvenanceWhenImageNotFound() {
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerClient.inspectImageCmd(anyString())).thenReturn(inspectImageCmd);
        when(inspectImageCmd.exec()).thenThrow(new NotFoundException("Image not found"));

        BuildKitImageProvenance provenance = runtimeManager.verifyImageProvenance("moby/buildkit:v0.18.2-rootless");
        assertThat(provenance).isEqualTo(BuildKitImageProvenance.UNVERIFIED);
    }

    @Test
    @DisplayName("Should return MISMATCH provenance when local repoDigests do not match approved digest")
    void shouldReturnMismatchProvenanceWhenDigestsDiffer() {
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerClient.inspectImageCmd(anyString())).thenReturn(inspectImageCmd);
        when(inspectImageCmd.exec()).thenReturn(inspectImageResponse);
        when(inspectImageResponse.getId()).thenReturn("sha256:spoofed");
        when(inspectImageResponse.getRepoDigests()).thenReturn(List.of(
                "moby/buildkit@sha256:0000000000000000000000000000000000000000000000000000000000000000"
        ));

        BuildKitImageProvenance provenance = runtimeManager.verifyImageProvenance("moby/buildkit:v0.18.2-rootless");
        assertThat(provenance).isEqualTo(BuildKitImageProvenance.MISMATCH);
    }

    @Test
    @DisplayName("Should return MISMATCH provenance when image tag is unapproved")
    void shouldReturnMismatchWhenImageTagUnapproved() {
        when(dockerService.isConnected()).thenReturn(true);

        BuildKitImageProvenance provenance = runtimeManager.verifyImageProvenance("untrusted/buildkit:v0.18.2-rootless");
        assertThat(provenance).isEqualTo(BuildKitImageProvenance.MISMATCH);
    }

    // -------------------------------------------------------------
    // Rootless Execution Verification Tests
    // -------------------------------------------------------------

    @Test
    @DisplayName("Should verify rootless execution when all runtime evidence is present")
    void shouldVerifyRootlessExecutionWithFullEvidence() {
        when(inspectResponse.getConfig()).thenReturn(containerConfig);
        when(inspectResponse.getHostConfig()).thenReturn(hostConfig);
        when(containerConfig.getImage()).thenReturn("moby/buildkit:v0.18.2-rootless");
        when(containerConfig.getUser()).thenReturn("1000:1000");
        when(containerConfig.getEntrypoint()).thenReturn(new String[]{"rootlesskit", "buildkitd"});
        when(containerConfig.getCmd()).thenReturn(new String[0]);
        when(containerConfig.getEnv()).thenReturn(new String[]{"ROOTLESSKIT_STATE_DIR=/run/user/1000/rootlesskit-buildkitd"});

        when(hostConfig.getPrivileged()).thenReturn(false);
        when(hostConfig.getUsernsMode()).thenReturn("");
        when(hostConfig.getBinds()).thenReturn(new Bind[0]);
        when(hostConfig.getCapAdd()).thenReturn(new Capability[0]);
        when(inspectResponse.getMounts()).thenReturn(Collections.emptyList());

        RootlessExecutionEvidence evidence = runtimeManager.verifyRootlessExecution("container-1", inspectResponse);

        assertThat(evidence.isFullyVerified()).isTrue();
        assertThat(evidence.isRootlessKitActive()).isTrue();
        assertThat(evidence.isUnprivilegedUserNamespace()).isTrue();
        assertThat(evidence.isRootlessWorkerMode()).isTrue();
        assertThat(evidence.isNoHostControlEndpoints()).isTrue();
        assertThat(evidence.getFailureReasons()).isEmpty();
    }

    @Test
    @DisplayName("Should fail rootless verification when RootlessKit supervisor evidence is missing")
    void shouldFailWhenRootlessKitSupervisorMissing() {
        when(inspectResponse.getConfig()).thenReturn(containerConfig);
        when(inspectResponse.getHostConfig()).thenReturn(hostConfig);
        when(containerConfig.getImage()).thenReturn("moby/buildkit:v0.18.2-rootless");
        when(containerConfig.getUser()).thenReturn("1000:1000");
        when(containerConfig.getEntrypoint()).thenReturn(new String[]{"/bin/sh"});
        when(containerConfig.getCmd()).thenReturn(new String[0]);
        when(containerConfig.getEnv()).thenReturn(new String[0]);

        when(hostConfig.getPrivileged()).thenReturn(false);
        when(hostConfig.getUsernsMode()).thenReturn("");
        when(hostConfig.getBinds()).thenReturn(new Bind[0]);
        when(hostConfig.getCapAdd()).thenReturn(new Capability[0]);
        when(inspectResponse.getMounts()).thenReturn(Collections.emptyList());

        RootlessExecutionEvidence evidence = runtimeManager.verifyRootlessExecution("container-1", inspectResponse);

        assertThat(evidence.isFullyVerified()).isFalse();
        assertThat(evidence.isRootlessKitActive()).isFalse();
        assertThat(evidence.getFailureReasons()).anyMatch(r -> r.contains("RootlessKit supervisor"));
    }

    @Test
    @DisplayName("Should fail rootless verification when user is root (UID 0)")
    void shouldFailWhenUserIsRoot() {
        when(inspectResponse.getConfig()).thenReturn(containerConfig);
        when(inspectResponse.getHostConfig()).thenReturn(hostConfig);
        when(containerConfig.getImage()).thenReturn("moby/buildkit:v0.18.2-rootless");
        when(containerConfig.getUser()).thenReturn("0");
        when(containerConfig.getEntrypoint()).thenReturn(new String[]{"rootlesskit"});
        when(containerConfig.getCmd()).thenReturn(new String[0]);
        when(containerConfig.getEnv()).thenReturn(new String[0]);

        when(hostConfig.getPrivileged()).thenReturn(false);
        when(hostConfig.getUsernsMode()).thenReturn("");
        when(hostConfig.getBinds()).thenReturn(new Bind[0]);
        when(hostConfig.getCapAdd()).thenReturn(new Capability[0]);
        when(inspectResponse.getMounts()).thenReturn(Collections.emptyList());

        RootlessExecutionEvidence evidence = runtimeManager.verifyRootlessExecution("container-1", inspectResponse);

        assertThat(evidence.isFullyVerified()).isFalse();
        assertThat(evidence.isUnprivilegedUserNamespace()).isFalse();
        assertThat(evidence.getFailureReasons()).anyMatch(r -> r.contains("root user"));
    }

    @Test
    @DisplayName("Should fail rootless verification when container is privileged")
    void shouldFailWhenPrivileged() {
        when(inspectResponse.getConfig()).thenReturn(containerConfig);
        when(inspectResponse.getHostConfig()).thenReturn(hostConfig);
        when(containerConfig.getImage()).thenReturn("moby/buildkit:v0.18.2-rootless");
        when(containerConfig.getUser()).thenReturn("1000:1000");
        when(containerConfig.getEntrypoint()).thenReturn(new String[]{"rootlesskit"});
        when(containerConfig.getCmd()).thenReturn(new String[0]);
        when(containerConfig.getEnv()).thenReturn(new String[0]);

        when(hostConfig.getPrivileged()).thenReturn(true);
        when(hostConfig.getUsernsMode()).thenReturn("");
        when(hostConfig.getBinds()).thenReturn(new Bind[0]);
        when(hostConfig.getCapAdd()).thenReturn(new Capability[0]);
        when(inspectResponse.getMounts()).thenReturn(Collections.emptyList());

        RootlessExecutionEvidence evidence = runtimeManager.verifyRootlessExecution("container-1", inspectResponse);

        assertThat(evidence.isFullyVerified()).isFalse();
        assertThat(evidence.isUnprivilegedUserNamespace()).isFalse();
        assertThat(evidence.getFailureReasons()).anyMatch(r -> r.contains("privileged mode"));
    }

    @Test
    @DisplayName("Should fail rootless verification when usernsMode is host")
    void shouldFailWhenHostUsernsMode() {
        when(inspectResponse.getConfig()).thenReturn(containerConfig);
        when(inspectResponse.getHostConfig()).thenReturn(hostConfig);
        when(containerConfig.getImage()).thenReturn("moby/buildkit:v0.18.2-rootless");
        when(containerConfig.getUser()).thenReturn("1000:1000");
        when(containerConfig.getEntrypoint()).thenReturn(new String[]{"rootlesskit"});
        when(containerConfig.getCmd()).thenReturn(new String[0]);
        when(containerConfig.getEnv()).thenReturn(new String[0]);

        when(hostConfig.getPrivileged()).thenReturn(false);
        when(hostConfig.getUsernsMode()).thenReturn("host");
        when(hostConfig.getBinds()).thenReturn(new Bind[0]);
        when(hostConfig.getCapAdd()).thenReturn(new Capability[0]);
        when(inspectResponse.getMounts()).thenReturn(Collections.emptyList());

        RootlessExecutionEvidence evidence = runtimeManager.verifyRootlessExecution("container-1", inspectResponse);

        assertThat(evidence.isFullyVerified()).isFalse();
        assertThat(evidence.isUnprivilegedUserNamespace()).isFalse();
        assertThat(evidence.getFailureReasons()).anyMatch(r -> r.contains("host user namespace mode"));
    }

    @Test
    @DisplayName("Should fail rootless verification when dangerous capability SYS_ADMIN is present")
    void shouldFailWhenSysAdminCapabilityPresent() {
        when(inspectResponse.getConfig()).thenReturn(containerConfig);
        when(inspectResponse.getHostConfig()).thenReturn(hostConfig);
        when(containerConfig.getImage()).thenReturn("moby/buildkit:v0.18.2-rootless");
        when(containerConfig.getUser()).thenReturn("1000:1000");
        when(containerConfig.getEntrypoint()).thenReturn(new String[]{"rootlesskit"});
        when(containerConfig.getCmd()).thenReturn(new String[0]);
        when(containerConfig.getEnv()).thenReturn(new String[0]);

        when(hostConfig.getPrivileged()).thenReturn(false);
        when(hostConfig.getUsernsMode()).thenReturn("");
        when(hostConfig.getBinds()).thenReturn(new Bind[0]);
        when(hostConfig.getCapAdd()).thenReturn(new Capability[]{Capability.SYS_ADMIN});
        when(inspectResponse.getMounts()).thenReturn(Collections.emptyList());

        RootlessExecutionEvidence evidence = runtimeManager.verifyRootlessExecution("container-1", inspectResponse);

        assertThat(evidence.isFullyVerified()).isFalse();
        assertThat(evidence.getFailureReasons()).anyMatch(r -> r.contains("dangerous kernel capability"));
    }

    @Test
    @DisplayName("Should fail rootless verification when host Docker socket is exposed via bind mount")
    void shouldFailWhenHostSocketBound() {
        when(inspectResponse.getConfig()).thenReturn(containerConfig);
        when(inspectResponse.getHostConfig()).thenReturn(hostConfig);
        when(containerConfig.getImage()).thenReturn("moby/buildkit:v0.18.2-rootless");
        when(containerConfig.getUser()).thenReturn("1000:1000");
        when(containerConfig.getEntrypoint()).thenReturn(new String[]{"rootlesskit"});
        when(containerConfig.getCmd()).thenReturn(new String[0]);
        when(containerConfig.getEnv()).thenReturn(new String[0]);

        Bind socketBind = new Bind("/var/run/docker.sock", new Volume("/var/run/docker.sock"));
        when(hostConfig.getBinds()).thenReturn(new Bind[]{socketBind});
        when(hostConfig.getPrivileged()).thenReturn(false);
        when(hostConfig.getUsernsMode()).thenReturn("");
        when(hostConfig.getCapAdd()).thenReturn(new Capability[0]);
        when(inspectResponse.getMounts()).thenReturn(Collections.emptyList());

        RootlessExecutionEvidence evidence = runtimeManager.verifyRootlessExecution("container-1", inspectResponse);

        assertThat(evidence.isFullyVerified()).isFalse();
        assertThat(evidence.isNoHostControlEndpoints()).isFalse();
        assertThat(evidence.getFailureReasons()).anyMatch(r -> r.contains("Host Docker socket mounted via bind"));
    }

    @Test
    @DisplayName("Should fail rootless verification when DOCKER_HOST points to host socket")
    void shouldFailWhenDockerHostEnvPointsToHostSocket() {
        when(inspectResponse.getConfig()).thenReturn(containerConfig);
        when(inspectResponse.getHostConfig()).thenReturn(hostConfig);
        when(containerConfig.getImage()).thenReturn("moby/buildkit:v0.18.2-rootless");
        when(containerConfig.getUser()).thenReturn("1000:1000");
        when(containerConfig.getEntrypoint()).thenReturn(new String[]{"rootlesskit"});
        when(containerConfig.getCmd()).thenReturn(new String[0]);
        when(containerConfig.getEnv()).thenReturn(new String[]{"DOCKER_HOST=unix:///var/run/docker.sock"});

        when(hostConfig.getBinds()).thenReturn(new Bind[0]);
        when(hostConfig.getPrivileged()).thenReturn(false);
        when(hostConfig.getUsernsMode()).thenReturn("");
        when(hostConfig.getCapAdd()).thenReturn(new Capability[0]);
        when(inspectResponse.getMounts()).thenReturn(Collections.emptyList());

        RootlessExecutionEvidence evidence = runtimeManager.verifyRootlessExecution("container-1", inspectResponse);

        assertThat(evidence.isFullyVerified()).isFalse();
        assertThat(evidence.isNoHostControlEndpoints()).isFalse();
        assertThat(evidence.getFailureReasons()).anyMatch(r -> r.contains("DOCKER_HOST environment exposes host Docker endpoint"));
    }

    // -------------------------------------------------------------
    // Fail-Closed Runtime Activation Tests
    // -------------------------------------------------------------

    @Test
    @DisplayName("ensureRuntimeStarted should reject activation when image provenance is UNVERIFIED")
    void shouldRejectActivationWhenProvenanceUnverified() {
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerClient.inspectImageCmd(anyString())).thenReturn(inspectImageCmd);
        when(inspectImageCmd.exec()).thenThrow(new NotFoundException("Image not found"));

        assertThatThrownBy(() -> runtimeManager.ensureRuntimeStarted())
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("BuildKit image provenance is UNVERIFIED");
    }

    @Test
    @DisplayName("ensureRuntimeStarted should reject activation when image provenance is MISMATCH")
    void shouldRejectActivationWhenProvenanceMismatch() {
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerClient.inspectImageCmd(anyString())).thenReturn(inspectImageCmd);
        when(inspectImageCmd.exec()).thenReturn(inspectImageResponse);
        when(inspectImageResponse.getId()).thenReturn("sha256:tampered");
        when(inspectImageResponse.getRepoDigests()).thenReturn(List.of(
                "moby/buildkit@sha256:1111111111111111111111111111111111111111111111111111111111111111"
        ));

        assertThatThrownBy(() -> runtimeManager.ensureRuntimeStarted())
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("BuildKit image provenance mismatch");
    }

    // -------------------------------------------------------------
    // Container Security Invariant Tests
    // -------------------------------------------------------------

    @Test
    @DisplayName("Should reject container running in privileged mode with SecurityException")
    void shouldRejectPrivilegedContainer() {
        when(inspectResponse.getHostConfig()).thenReturn(hostConfig);
        when(hostConfig.getPrivileged()).thenReturn(true);

        assertThatThrownBy(() -> runtimeManager.verifyContainerSecurity(inspectResponse))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("privileged mode");
    }

    @Test
    @DisplayName("Should reject container running with host networking with SecurityException")
    void shouldRejectHostNetworkContainer() {
        when(inspectResponse.getHostConfig()).thenReturn(hostConfig);
        when(hostConfig.getPrivileged()).thenReturn(false);
        when(hostConfig.getNetworkMode()).thenReturn("host");

        assertThatThrownBy(() -> runtimeManager.verifyContainerSecurity(inspectResponse))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("host network mode");
    }

    @Test
    @DisplayName("Should reject container with host Docker socket bind mount (/var/run/docker.sock)")
    void shouldRejectHostSocketBindMount() {
        when(inspectResponse.getHostConfig()).thenReturn(hostConfig);
        when(hostConfig.getPrivileged()).thenReturn(false);
        when(hostConfig.getNetworkMode()).thenReturn("cicd-build-net");

        Bind socketBind = new Bind("/var/run/docker.sock", new Volume("/var/run/docker.sock"));
        when(hostConfig.getBinds()).thenReturn(new Bind[]{socketBind});

        assertThatThrownBy(() -> runtimeManager.verifyContainerSecurity(inspectResponse))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Host Docker socket is mounted");
    }

    @Test
    @DisplayName("Should reject container with Windows Docker named pipe mount")
    void shouldRejectWindowsNamedPipeMount() {
        when(inspectResponse.getHostConfig()).thenReturn(hostConfig);
        when(hostConfig.getPrivileged()).thenReturn(false);
        when(hostConfig.getNetworkMode()).thenReturn("cicd-build-net");

        Bind pipeBind = new Bind("//./pipe/docker_engine", new Volume("/var/run/docker.sock"));
        when(hostConfig.getBinds()).thenReturn(new Bind[]{pipeBind});

        assertThatThrownBy(() -> runtimeManager.verifyContainerSecurity(inspectResponse))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Host Docker socket is mounted");
    }

    @Test
    @DisplayName("Should reject container running with unconfined seccomp or AppArmor profile")
    void shouldRejectUnconfinedSecurityProfile() {
        when(inspectResponse.getHostConfig()).thenReturn(hostConfig);
        when(hostConfig.getPrivileged()).thenReturn(false);
        when(hostConfig.getNetworkMode()).thenReturn("cicd-build-net");
        when(hostConfig.getBinds()).thenReturn(new Bind[0]);
        when(inspectResponse.getMounts()).thenReturn(Collections.emptyList());
        when(hostConfig.getSecurityOpts()).thenReturn(List.of("seccomp=unconfined"));

        assertThatThrownBy(() -> runtimeManager.verifyContainerSecurity(inspectResponse))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("unconfined security profile");
    }

    @Test
    @DisplayName("Should reject container running with host user namespace mode")
    void shouldRejectHostUserNamespaceMode() {
        when(inspectResponse.getHostConfig()).thenReturn(hostConfig);
        when(hostConfig.getPrivileged()).thenReturn(false);
        when(hostConfig.getNetworkMode()).thenReturn("cicd-build-net");
        when(hostConfig.getBinds()).thenReturn(new Bind[0]);
        when(inspectResponse.getMounts()).thenReturn(Collections.emptyList());
        when(hostConfig.getSecurityOpts()).thenReturn(Collections.emptyList());

        when(inspectResponse.getConfig()).thenReturn(containerConfig);
        when(containerConfig.getImage()).thenReturn("moby/buildkit:v0.18.2-rootless");
        when(containerConfig.getUser()).thenReturn("1000:1000");
        when(hostConfig.getUsernsMode()).thenReturn("host");

        assertThatThrownBy(() -> runtimeManager.verifyContainerSecurity(inspectResponse))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("host user namespace mode");
    }

    @Test
    @DisplayName("Should reject container running as root user (UID 0)")
    void shouldRejectRootUser() {
        when(inspectResponse.getHostConfig()).thenReturn(hostConfig);
        when(hostConfig.getPrivileged()).thenReturn(false);
        when(hostConfig.getNetworkMode()).thenReturn("cicd-build-net");
        when(hostConfig.getBinds()).thenReturn(new Bind[0]);
        when(inspectResponse.getMounts()).thenReturn(Collections.emptyList());
        when(hostConfig.getSecurityOpts()).thenReturn(Collections.emptyList());

        when(inspectResponse.getConfig()).thenReturn(containerConfig);
        when(containerConfig.getImage()).thenReturn("moby/buildkit:v0.18.2-rootless");
        when(containerConfig.getUser()).thenReturn("0");

        assertThatThrownBy(() -> runtimeManager.verifyContainerSecurity(inspectResponse))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("configured to run as root user");
    }

    @Test
    @DisplayName("Should reject container running unapproved image")
    void shouldRejectUnapprovedImage() {
        when(inspectResponse.getHostConfig()).thenReturn(hostConfig);
        when(hostConfig.getPrivileged()).thenReturn(false);
        when(hostConfig.getNetworkMode()).thenReturn("cicd-build-net");
        when(hostConfig.getBinds()).thenReturn(new Bind[0]);
        when(inspectResponse.getMounts()).thenReturn(Collections.emptyList());
        when(hostConfig.getSecurityOpts()).thenReturn(Collections.emptyList());

        when(inspectResponse.getConfig()).thenReturn(containerConfig);
        when(containerConfig.getImage()).thenReturn("untrusted/buildkit:latest");

        assertThatThrownBy(() -> runtimeManager.verifyContainerSecurity(inspectResponse))
                .isInstanceOf(SecurityException.class);
    }

    @Test
    @DisplayName("Should pass security verification for compliant rootless container")
    void shouldPassVerificationForCompliantContainer() {
        when(inspectResponse.getHostConfig()).thenReturn(hostConfig);
        when(hostConfig.getPrivileged()).thenReturn(false);
        when(hostConfig.getNetworkMode()).thenReturn("cicd-build-net");
        when(hostConfig.getBinds()).thenReturn(new Bind[0]);
        when(inspectResponse.getMounts()).thenReturn(Collections.emptyList());
        when(hostConfig.getSecurityOpts()).thenReturn(Collections.emptyList());
        when(hostConfig.getUsernsMode()).thenReturn("");

        when(inspectResponse.getConfig()).thenReturn(containerConfig);
        when(containerConfig.getImage()).thenReturn("moby/buildkit:v0.18.2-rootless");
        when(containerConfig.getUser()).thenReturn("1000:1000");

        assertThatCode(() -> runtimeManager.verifyContainerSecurity(inspectResponse))
                .doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Should extract version from rootless image tag correctly")
    void shouldExtractVersionFromImageTag() {
        assertThat(BuildKitRuntimeManager.extractVersionFromImage("moby/buildkit:v0.18.2-rootless")).isEqualTo("v0.18.2");
        assertThat(BuildKitRuntimeManager.extractVersionFromImage("moby/buildkit:v0.19.0-rootless")).isEqualTo("v0.19.0");
        assertThat(BuildKitRuntimeManager.extractVersionFromImage("moby/buildkit:unknown")).isEqualTo("unknown");
        assertThat(BuildKitRuntimeManager.extractVersionFromImage(null)).isEqualTo("unknown");
    }

    // -------------------------------------------------------------
    // Step 10.3.3 Tests: Deep User Namespace, Worker, & Provenance
    // -------------------------------------------------------------

    @Test
    @DisplayName("Should generate detailed provenance report distinguishing index and platform manifest digests")
    void shouldGenerateDetailedProvenanceReport() {
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerClient.inspectImageCmd(anyString())).thenReturn(inspectImageCmd);
        when(inspectImageCmd.exec()).thenReturn(inspectImageResponse);
        when(inspectImageResponse.getId()).thenReturn("sha256:realimageid12345");
        when(inspectImageResponse.getRepoDigests()).thenReturn(List.of(
                "moby/buildkit@sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593",
                "moby/buildkit@sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a"
        ));

        BuildKitImageProvenanceReport report = runtimeManager.verifyImageProvenanceReport("moby/buildkit:v0.18.2-rootless");

        assertThat(report.getStatus()).isEqualTo(BuildKitImageProvenance.VERIFIED);
        assertThat(report.isFullyVerified()).isTrue();
        assertThat(report.isIndexDigestVerified()).isTrue();
        assertThat(report.isPlatformDigestVerified()).isTrue();
        assertThat(report.getRuntimeImageId()).isEqualTo("sha256:realimageid12345");
        assertThat(report.getSelectedPlatform()).isEqualTo("linux/amd64");
        assertThat(report.getPlatformManifestDigest()).isEqualTo("sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a");
    }

    @Test
    @DisplayName("Should detect UID map correctly identifying unprivileged mapping vs host root mapping")
    void shouldDetectUidMapCorrectly() {
        // Valid RootlessKit UID map: inside 0, outside 1000, length 1
        String unprivilegedUidMap = "         0       1000          1\n";
        assertThat(BuildKitRuntimeManager.isUnprivilegedMapping(unprivilegedUidMap)).isTrue();
        assertThat(BuildKitRuntimeManager.isHostRootMapping(unprivilegedUidMap)).isFalse();

        // Host root mapping: inside 0, outside 0, length 4294967295
        String hostRootUidMap = "         0          0 4294967295\n";
        assertThat(BuildKitRuntimeManager.isHostRootMapping(hostRootUidMap)).isTrue();
        assertThat(BuildKitRuntimeManager.isUnprivilegedMapping(hostRootUidMap)).isFalse();
    }

    @Test
    @DisplayName("Should parse valid BuildKit worker diagnostic output from buildctl debug workers")
    void shouldParseValidBuildKitWorkerOutput() {
        String sampleOutput = """
                ID:          0k8g1s7z41s7w2n9w87u973t3
                Platforms:   linux/amd64,linux/amd64/v2,linux/amd64/v3,linux/386
                Labels:
                  org.mobyproject.buildkit.worker.executor:     oci
                  org.mobyproject.buildkit.worker.hostname:     cicd-buildkit-rootless
                  org.mobyproject.buildkit.worker.network:      host
                  org.mobyproject.buildkit.worker.selinux.boolean: false
                  org.mobyproject.buildkit.worker.snapshotter:  overlayfs
                """;

        BuildKitWorkerEvidence workerEvidence = BuildKitRuntimeManager.parseWorkerOutput(sampleOutput);

        assertThat(workerEvidence.isWorkerAvailable()).isTrue();
        assertThat(workerEvidence.isCorrelatedWithUserNamespace()).isFalse(); // Not yet correlated with user namespace
        assertThat(workerEvidence.isFullyVerified()).isFalse();
        assertThat(workerEvidence.getWorkerId()).isEqualTo("0k8g1s7z41s7w2n9w87u973t3");
        assertThat(workerEvidence.getExecutor()).isEqualTo("oci");
        assertThat(workerEvidence.getSnapshotter()).isEqualTo("overlayfs");
        assertThat(workerEvidence.getPlatforms()).contains("linux/amd64");
        assertThat(workerEvidence.getFailureReasons()).isEmpty();

        // When correlated with verified daemon user namespace, worker evidence is fully verified
        BuildKitWorkerEvidence correlatedEvidence = BuildKitWorkerEvidence.verified(
                workerEvidence.getWorkerId(),
                workerEvidence.getExecutor(),
                workerEvidence.getSnapshotter(),
                workerEvidence.getPlatforms(),
                true,
                sampleOutput
        );
        assertThat(correlatedEvidence.isFullyVerified()).isTrue();
        assertThat(correlatedEvidence.isCorrelatedWithUserNamespace()).isTrue();
        assertThat(correlatedEvidence.isRootlessWorkerConsistent()).isTrue();
    }

    @Test
    @DisplayName("Should reject BuildKit worker output with contradictory or unexpected executor mode")
    void shouldRejectContradictoryWorkerOutput() {
        String invalidOutput = """
                ID:          root-worker-999
                Platforms:   linux/amd64
                Labels:
                  org.mobyproject.buildkit.worker.executor:     privileged-host-root
                  org.mobyproject.buildkit.worker.snapshotter:  native
                """;

        BuildKitWorkerEvidence workerEvidence = BuildKitRuntimeManager.parseWorkerOutput(invalidOutput);

        assertThat(workerEvidence.isFullyVerified()).isFalse();
        assertThat(workerEvidence.getFailureReasons()).anyMatch(r -> r.contains("Unexpected worker executor mode"));
    }

    @Test
    @DisplayName("Should reject BuildKit worker when output is empty or daemon is not listening")
    void shouldRejectEmptyWorkerOutput() {
        BuildKitWorkerEvidence workerEvidence = BuildKitRuntimeManager.parseWorkerOutput("");

        assertThat(workerEvidence.isFullyVerified()).isFalse();
        assertThat(workerEvidence.getFailureReasons()).anyMatch(r -> r.contains("Empty worker diagnostic"));
    }

    @Test
    @DisplayName("Should correctly parse PID and PPID from topContainerCmd process lists")
    void shouldParsePidAndPpid() {
        String[] proc1 = new String[]{"user", "1", "0", "rootlesskit"};
        assertThat(BuildKitRuntimeManager.parsePid(proc1)).isEqualTo(1);
        assertThat(BuildKitRuntimeManager.parsePpid(proc1)).isEqualTo(0);

        String[] proc2 = new String[]{"user", "14", "1", "buildkitd"};
        assertThat(BuildKitRuntimeManager.parsePid(proc2)).isEqualTo(14);
        assertThat(BuildKitRuntimeManager.parsePpid(proc2)).isEqualTo(1);
    }

    // -------------------------------------------------------------
    // Step 10.3.4 Tests: Multi-Range UID/GID, Process Ancestry, Worker Correlation
    // -------------------------------------------------------------

    @Test
    @DisplayName("Should build PPID map correctly from topContainerCmd output")
    void shouldBuildPpidMapFromProcesses() {
        String[] titles = new String[]{"UID", "PID", "PPID", "C", "STIME", "TTY", "TIME", "CMD"};
        String[][] processes = new String[][]{
                {"1000", "1", "0", "0", "10:00", "?", "00:00:00", "docker-init"},
                {"1000", "10", "1", "0", "10:00", "?", "00:00:00", "rootlesskit --state-dir=/run/user/1000"},
                {"1000", "20", "10", "0", "10:00", "?", "00:00:00", "rootlesskit-child"},
                {"1000", "30", "20", "0", "10:00", "?", "00:00:00", "buildkitd"}
        };

        var ppidMap = BuildKitRuntimeManager.buildPpidMap(processes, titles);

        assertThat(ppidMap).hasSize(4);
        assertThat(ppidMap.get(1)).isEqualTo(0);
        assertThat(ppidMap.get(10)).isEqualTo(1);
        assertThat(ppidMap.get(20)).isEqualTo(10);
        assertThat(ppidMap.get(30)).isEqualTo(20);
    }

    @Test
    @DisplayName("Should verify RootlessKit ancestry across multi-level and direct process hierarchies")
    void shouldVerifyAncestryAcrossHierarchies() {
        // Multi-level hierarchy: 1 -> 10 (rootlesskit) -> 20 (child) -> 30 (buildkitd)
        var ppidMap = java.util.Map.of(
                1, 0,
                10, 1,
                20, 10,
                30, 20
        );

        // Ancestor: rootlesskit (10), Descendant: buildkitd (30)
        assertThat(BuildKitRuntimeManager.verifyAncestry(10, 30, ppidMap)).isTrue();
        // Direct parent-child
        assertThat(BuildKitRuntimeManager.verifyAncestry(10, 20, ppidMap)).isTrue();
        // Self is ancestor of self
        assertThat(BuildKitRuntimeManager.verifyAncestry(10, 10, ppidMap)).isTrue();
    }

    @Test
    @DisplayName("Should reject ancestry when buildkitd does not descend from RootlessKit")
    void shouldRejectBrokenAncestry() {
        // Disjoint hierarchy: buildkitd (30) descends from init (1), NOT rootlesskit (10)
        var ppidMap = java.util.Map.of(
                1, 0,
                10, 1,
                30, 1
        );

        assertThat(BuildKitRuntimeManager.verifyAncestry(10, 30, ppidMap)).isFalse();
    }

    @Test
    @DisplayName("Should fail safely and terminate when ancestry graph contains cycles")
    void shouldHandleCyclesInAncestryGraphSafely() {
        var cycleMap = java.util.Map.of(
                20, 30,
                30, 20
        );

        assertThat(BuildKitRuntimeManager.verifyAncestry(10, 30, cycleMap)).isFalse();
    }

    @Test
    @DisplayName("Should verify image provenance when only the index digest is in RepoDigests")
    void shouldVerifyWhenOnlyIndexDigestPresent() {
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerClient.inspectImageCmd(anyString())).thenReturn(inspectImageCmd);
        when(inspectImageCmd.exec()).thenReturn(inspectImageResponse);
        when(inspectImageResponse.getId()).thenReturn("sha256:imageid-index-only");
        when(inspectImageResponse.getRepoDigests()).thenReturn(List.of(
                "moby/buildkit@sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593"
        ));

        BuildKitImageProvenanceReport report = runtimeManager.verifyImageProvenanceReport("moby/buildkit:v0.18.2-rootless");

        assertThat(report.getStatus()).isEqualTo(BuildKitImageProvenance.VERIFIED);
        assertThat(report.isFullyVerified()).isTrue();
        assertThat(report.isIndexDigestVerified()).isTrue();
    }

    @Test
    @DisplayName("Should verify image provenance when only the platform manifest digest is in RepoDigests")
    void shouldVerifyWhenOnlyPlatformDigestPresent() {
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerClient.inspectImageCmd(anyString())).thenReturn(inspectImageCmd);
        when(inspectImageCmd.exec()).thenReturn(inspectImageResponse);
        when(inspectImageResponse.getId()).thenReturn("sha256:imageid-platform-only");
        when(inspectImageResponse.getRepoDigests()).thenReturn(List.of(
                "moby/buildkit@sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a"
        ));

        BuildKitImageProvenanceReport report = runtimeManager.verifyImageProvenanceReport("moby/buildkit:v0.18.2-rootless");

        assertThat(report.getStatus()).isEqualTo(BuildKitImageProvenance.VERIFIED);
        assertThat(report.isFullyVerified()).isTrue();
        assertThat(report.isPlatformDigestVerified()).isTrue();
    }

    @Test
    @DisplayName("Should detect image provenance mismatch when local image has unapproved digest")
    void shouldDetectImageProvenanceMismatch() {
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerClient.inspectImageCmd(anyString())).thenReturn(inspectImageCmd);
        when(inspectImageCmd.exec()).thenReturn(inspectImageResponse);
        when(inspectImageResponse.getId()).thenReturn("sha256:untrusted-image-id");
        when(inspectImageResponse.getRepoDigests()).thenReturn(List.of(
                "moby/buildkit@sha256:badbadbadbadbadbadbadbadbadbadbadbadbadbadbadbadbadbadbadbadbad1"
        ));

        BuildKitImageProvenanceReport report = runtimeManager.verifyImageProvenanceReport("moby/buildkit:v0.18.2-rootless");

        assertThat(report.getStatus()).isEqualTo(BuildKitImageProvenance.MISMATCH);
        assertThat(report.isFullyVerified()).isFalse();
    }

    @Test
    @DisplayName("Should fail worker verification closed when daemon user namespace verification is not satisfied")
    void shouldFailWorkerVerificationWhenUsernsNotSatisfied() {
        InspectContainerResponse.ContainerState state = org.mockito.Mockito.mock(InspectContainerResponse.ContainerState.class);
        when(state.getRunning()).thenReturn(false);
        when(inspectResponse.getState()).thenReturn(state);

        // For non-running container, verifyActualBuildKitWorker returns unverified
        BuildKitWorkerEvidence workerEvidence = runtimeManager.verifyActualBuildKitWorker("c123", inspectResponse, null);
        assertThat(workerEvidence.isFullyVerified()).isFalse();
        assertThat(workerEvidence.isCorrelatedWithUserNamespace()).isFalse();
    }

    // -------------------------------------------------------------
    // Step 10.4.2 Tests: Independent Image Identifiers & Scoped Security
    // -------------------------------------------------------------

    @Test
    @DisplayName("Should report local image config ID independently from registry index and platform digests")
    void shouldReportImageConfigIdIndependentlyFromDigests() {
        when(dockerService.isConnected()).thenReturn(true);
        when(dockerClient.inspectImageCmd(anyString())).thenReturn(inspectImageCmd);
        when(inspectImageCmd.exec()).thenReturn(inspectImageResponse);
        when(inspectImageResponse.getId()).thenReturn("sha256:local-config-id-12345");
        when(inspectImageResponse.getRepoDigests()).thenReturn(List.of(
                "moby/buildkit@sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593"
        ));

        BuildKitImageProvenanceReport report = runtimeManager.verifyImageProvenanceReport("moby/buildkit:v0.18.2-rootless");

        assertThat(report.getStatus()).isEqualTo(BuildKitImageProvenance.VERIFIED);
        assertThat(report.getRegistryIndexDigest()).isEqualTo("sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593");
        assertThat(report.getPlatformManifestDigest()).isEqualTo("sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a");
        assertThat(report.getLocalImageConfigId()).isEqualTo("sha256:local-config-id-12345");
        assertThat(report.getRuntimeImageId()).isEqualTo("sha256:local-config-id-12345");
        assertThat(report.getContainerImageId()).isNull(); // Not yet associated with running container

        // When associated with running container
        BuildKitImageProvenanceReport withContainer = report.withContainerImageId("sha256:container-image-id-999");
        assertThat(withContainer.getContainerImageId()).isEqualTo("sha256:container-image-id-999");
        assertThat(withContainer.getLocalImageConfigId()).isEqualTo("sha256:local-config-id-12345");
    }

    @Test
    @DisplayName("Should strictly scope seccomp unconfined exception and still reject privileged mode")
    void shouldStrictlyScopeSeccompExceptionAndRejectPrivilegedMode() {
        when(inspectResponse.getHostConfig()).thenReturn(hostConfig);
        when(inspectResponse.getConfig()).thenReturn(containerConfig);
        when(containerConfig.getImage()).thenReturn("moby/buildkit:v0.18.2-rootless");
        when(containerConfig.getUser()).thenReturn("1000:1000");
        when(hostConfig.getUsernsMode()).thenReturn("");
        when(hostConfig.getNetworkMode()).thenReturn("cicd-build-net");
        when(hostConfig.getBinds()).thenReturn(new Bind[0]);
        when(inspectResponse.getMounts()).thenReturn(Collections.emptyList());
        when(hostConfig.getSecurityOpts()).thenReturn(List.of("seccomp=unconfined"));

        // 1. By default, allowUnconfinedSecurity is false -> throws SecurityException
        properties.setAllowUnconfinedSecurity(false);
        assertThatThrownBy(() -> runtimeManager.verifyContainerSecurity(inspectResponse))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("unconfined security profile");

        // 2. When allowUnconfinedSecurity is true and privileged is false -> passes verification
        properties.setAllowUnconfinedSecurity(true);
        when(hostConfig.getPrivileged()).thenReturn(false);
        assertThatCode(() -> runtimeManager.verifyContainerSecurity(inspectResponse))
                .doesNotThrowAnyException();

        // 3. Even with allowUnconfinedSecurity=true, privileged=true must be rejected
        when(hostConfig.getPrivileged()).thenReturn(true);
        assertThatThrownBy(() -> runtimeManager.verifyContainerSecurity(inspectResponse))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("privileged mode");

        // 4. Even with allowUnconfinedSecurity=true, host Docker socket must be rejected
        when(hostConfig.getPrivileged()).thenReturn(false);
        when(hostConfig.getBinds()).thenReturn(new Bind[]{new Bind("/var/run/docker.sock", new Volume("/var/run/docker.sock"))});
        assertThatThrownBy(() -> runtimeManager.verifyContainerSecurity(inspectResponse))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Host Docker socket");
    }
}
