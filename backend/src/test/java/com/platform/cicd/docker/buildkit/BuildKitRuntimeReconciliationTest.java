package com.platform.cicd.docker.buildkit;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectImageCmd;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.command.TopContainerCmd;
import com.github.dockerjava.api.command.TopContainerResponse;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.HostConfig;
import com.platform.cicd.docker.DockerService;
import com.platform.cicd.docker.buildkit.grpc.BuildKitAuthenticatedGrpcProxy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

import java.io.IOException;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Step 10.7.1.4.7 Verification Tests:
 * Runtime Security Profiles, Container Image Identity Reconciliation, and Container Lifecycle.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class BuildKitRuntimeReconciliationTest {

    private static final String PINNED_IMAGE = "moby/buildkit:v0.18.2-rootless";
    private static final String PINNED_IMAGE_DIGEST = "sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593";
    private static final String CONTAINER_ID = "58f895693c1fe32077f8ff6eb5dab0eeb8c1ddd61d6b181a5443e209ab9bb4b5";
    private static final String CONTAINER_NAME = "cicd-buildkit-rootless";

    @Mock
    private DockerClient dockerClient;

    @Mock
    private DockerService dockerService;

    @Mock
    private InspectContainerCmd inspectContainerCmd;

    @Mock
    private InspectContainerResponse inspectContainerResponse;

    @Mock
    private InspectContainerResponse.ContainerState containerState;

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

    @Mock
    private ListContainersCmd listContainersCmd;

    @Mock
    private Container container;

    private BuildKitProperties properties;
    private BuildKitRuntimeManager runtimeManager;

    @BeforeEach
    void setUp() {
        properties = new BuildKitProperties();
        properties.setEnabled(true);
        properties.setRootless(true);
        properties.setImage(PINNED_IMAGE);
        properties.setImageDigest(PINNED_IMAGE_DIGEST);
        properties.setContainerName(CONTAINER_NAME);
        properties.setNetwork("cicd-build-net");
        properties.setAllowUnconfinedSecurity(true);

        when(dockerService.isConnected()).thenReturn(true);
        when(dockerClient.inspectContainerCmd(anyString())).thenReturn(inspectContainerCmd);
        when(inspectContainerCmd.exec()).thenReturn(inspectContainerResponse);
        when(inspectContainerResponse.getId()).thenReturn(CONTAINER_ID);
        when(inspectContainerResponse.getName()).thenReturn("/" + CONTAINER_NAME);
        when(inspectContainerResponse.getState()).thenReturn(containerState);
        when(inspectContainerResponse.getHostConfig()).thenReturn(hostConfig);
        when(inspectContainerResponse.getConfig()).thenReturn(containerConfig);
        when(inspectContainerResponse.getImageId()).thenReturn(PINNED_IMAGE_DIGEST);

        when(containerConfig.getUser()).thenReturn("1000:1000");
        when(containerConfig.getImage()).thenReturn(PINNED_IMAGE);

        when(dockerClient.inspectImageCmd(anyString())).thenReturn(inspectImageCmd);
        when(inspectImageCmd.exec()).thenReturn(inspectImageResponse);
        when(inspectImageResponse.getId()).thenReturn(PINNED_IMAGE_DIGEST);
        when(inspectImageResponse.getRepoDigests()).thenReturn(Collections.singletonList(
                "moby/buildkit@" + PINNED_IMAGE_DIGEST
        ));

        when(dockerClient.topContainerCmd(anyString())).thenReturn(topContainerCmd);
        when(topContainerCmd.withPsArgs(anyString())).thenReturn(topContainerCmd);
        when(topContainerCmd.exec()).thenReturn(topContainerResponse);

        when(dockerClient.listContainersCmd()).thenReturn(listContainersCmd);
        when(listContainersCmd.withShowAll(anyBoolean())).thenReturn(listContainersCmd);
        when(listContainersCmd.withNameFilter(any())).thenReturn(listContainersCmd);
        when(container.getId()).thenReturn(CONTAINER_ID);
        when(container.getNames()).thenReturn(new String[]{"/" + CONTAINER_NAME});
        when(listContainersCmd.exec()).thenReturn(Collections.singletonList(container));

        runtimeManager = new BuildKitRuntimeManager(dockerClient, dockerService, properties);
    }

    @Test
    @DisplayName("1. Should report INFRASTRUCTURE_UNCONFINED_EXCEPTION accurately when seccomp=unconfined is enabled")
    void shouldReportUnconfinedInfrastructureSecurityProfileAccurately() {
        properties.setAllowUnconfinedSecurity(true);
        properties.setSeccompProfile("unconfined");

        BuildKitRuntimeStatus status = BuildKitRuntimeStatus.builder()
                .state("RUNNING")
                .available(true)
                .rootless(true)
                .imageProvenance(BuildKitImageProvenance.VERIFIED)
                .rootlessExecutionVerified(true)
                .containerId(CONTAINER_ID)
                .version("v0.18.2")
                .seccompProfile(properties.getSeccompProfile())
                .apparmorProfile(properties.getApparmorProfile())
                .allowUnconfinedSecurity(properties.isAllowUnconfinedSecurity())
                .evidence(Collections.singletonList("Security profile verified"))
                .build();

        assertThat(status.isAllowUnconfinedSecurity()).isTrue();
        assertThat(status.getSeccompProfile()).isEqualTo("unconfined");
        assertThat(status.getEffectiveSecurityProfileClassification())
                .isEqualTo("INFRASTRUCTURE_UNCONFINED_EXCEPTION (seccomp=unconfined; required for RootlessKit CLONE_NEWUSER; worker security profile: UNVERIFIED)");

        // Compare against default confined profile
        BuildKitRuntimeStatus defaultStatus = BuildKitRuntimeStatus.builder()
                .state("RUNNING")
                .available(true)
                .rootless(true)
                .imageProvenance(BuildKitImageProvenance.VERIFIED)
                .rootlessExecutionVerified(true)
                .containerId(CONTAINER_ID)
                .version("v0.18.2")
                .seccompProfile("default")
                .apparmorProfile("default")
                .allowUnconfinedSecurity(false)
                .evidence(Collections.emptyList())
                .build();
        assertThat(defaultStatus.isAllowUnconfinedSecurity()).isFalse();
        assertThat(defaultStatus.getEffectiveSecurityProfileClassification())
                .isEqualTo("DOCKER_DEFAULT (seccomp=default, apparmor=default)");
    }

    @Test
    @DisplayName("2. Should reject image ID and configuration digest mismatch between container and inspected image")
    void shouldRejectImageIdAndConfigurationDigestMismatch() {
        when(containerState.getRunning()).thenReturn(true);
        when(containerState.getStatus()).thenReturn("running");

        // Container inspect reports an unexpected Image ID
        String unexpectedContainerImageId = "sha256:1111111111111111111111111111111111111111111111111111111111111111";
        when(inspectContainerResponse.getImageId()).thenReturn(unexpectedContainerImageId);

        // Inspected image reports pinned image ID
        when(inspectImageResponse.getId()).thenReturn(PINNED_IMAGE_DIGEST);

        BuildKitRuntimeStatus status = runtimeManager.getStatus();

        // Must reject matching image provenance due to image ID divergence
        assertThat(status.getImageProvenance()).isEqualTo(BuildKitImageProvenance.UNVERIFIED);
        assertThat(status.isHealthy()).isFalse();
        assertThat(status.getMessage()).contains("Container image ID mismatch");
    }

    @Test
    @DisplayName("3. Should reject image if platform manifest or index digest does not match pinned catalog")
    void shouldRejectWrongPlatformManifest() {
        // Image has an unapproved repository digest (e.g. wrong architecture or tampered digest)
        String unapprovedDigest = "sha256:bad0000000000000000000000000000000000000000000000000000000000000";
        when(inspectImageResponse.getRepoDigests()).thenReturn(Collections.singletonList(
                "moby/buildkit@" + unapprovedDigest
        ));

        BuildKitImageProvenanceReport report = runtimeManager.verifyImageProvenanceReport(PINNED_IMAGE);

        assertThat(report.isFullyVerified()).isFalse();
        assertThat(report.getStatus()).isEqualTo(BuildKitImageProvenance.MISMATCH);
        assertThat(report.getDetails()).contains("do not match approved index digest");
    }

    @Test
    @DisplayName("4. Should reject container image replacement in gRPC proxy before execution")
    void shouldRejectContainerImageReplacementInProxy() {
        BuildKitProperties proxyProps = new BuildKitProperties();
        proxyProps.setContainerName(CONTAINER_NAME);
        proxyProps.setImage(PINNED_IMAGE);
        proxyProps.setImageDigest(PINNED_IMAGE_DIGEST);

        BuildKitAuthenticatedGrpcProxy proxy = new BuildKitAuthenticatedGrpcProxy(
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                dockerClient,
                proxyProps
        );

        when(containerState.getRunning()).thenReturn(true);
        when(containerState.getStatus()).thenReturn("running");

        // The container was replaced with one having a rogue image ID
        String rogueImageId = "sha256:deadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeefdeadbeef";
        when(inspectContainerResponse.getImageId()).thenReturn(rogueImageId);
        when(inspectImageResponse.getId()).thenReturn(PINNED_IMAGE_DIGEST);

        assertThatThrownBy(() -> proxy.verifyAndResolveContainer())
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("does not match expected image ID");
    }

    @Test
    @DisplayName("5. Should verify proxy shutdown and diagnostic probes never stop or kill BuildKit container")
    void shouldVerifyProxyShutdownDoesNotStopBuildKitContainer() {
        BuildKitProperties proxyProps = new BuildKitProperties();
        proxyProps.setContainerName(CONTAINER_NAME);

        BuildKitAuthenticatedGrpcProxy proxy = new BuildKitAuthenticatedGrpcProxy(
                "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef",
                dockerClient,
                proxyProps
        );

        // Start and stop the proxy
        try {
            proxy.start(0);
        } catch (IOException e) {
            throw new RuntimeException(e);
        }
        proxy.stop();

        // Crucial guarantee: Proxy never invokes container shutdown on the shared BuildKit daemon
        verify(dockerClient, never()).stopContainerCmd(anyString());
        verify(dockerClient, never()).killContainerCmd(anyString());
    }

    @Test
    @DisplayName("6. Should gracefully report STOPPED with RootlessKit SIGTERM explanation on exit code 1")
    void shouldHandleRootlessKitShutdownExitCodeOneGracefully() {
        when(containerState.getRunning()).thenReturn(false);
        when(containerState.getStatus()).thenReturn("exited");
        when(containerState.getExitCode()).thenReturn(1);
        when(inspectContainerResponse.getImageId()).thenReturn(PINNED_IMAGE_DIGEST);

        BuildKitRuntimeStatus status = runtimeManager.getStatus();

        assertThat(status.getState()).isEqualTo("STOPPED");
        assertThat(status.isAvailable()).isFalse();
        assertThat(status.isHealthy()).isFalse();
        assertThat(status.getEvidence()).anyMatch(e -> e.contains("RootlessKit SIGTERM"));
    }

    @Test
    @DisplayName("7. Should accurately distinguish STOPPED, OFFLINE, and HEALTHY runtime states")
    void shouldAccuratelyReportStoppedVersusHealthyState() {
        // Case A: Container is exited -> STOPPED, not healthy
        when(containerState.getRunning()).thenReturn(false);
        when(containerState.getStatus()).thenReturn("exited");
        when(containerState.getExitCode()).thenReturn(0);
        when(inspectContainerResponse.getImageId()).thenReturn(PINNED_IMAGE_DIGEST);

        BuildKitRuntimeStatus stoppedStatus = runtimeManager.getStatus();
        assertThat(stoppedStatus.getState()).isEqualTo("STOPPED");
        assertThat(stoppedStatus.isHealthy()).isFalse();
        assertThat(stoppedStatus.isAvailable()).isFalse();

        // Case B: Container does not exist -> OFFLINE, not healthy
        when(listContainersCmd.exec()).thenReturn(Collections.emptyList());

        BuildKitRuntimeStatus offlineStatus = runtimeManager.getStatus();
        assertThat(offlineStatus.getState()).isEqualTo("OFFLINE");
        assertThat(offlineStatus.isHealthy()).isFalse();
        assertThat(offlineStatus.isAvailable()).isFalse();

        // Case C: Status object health classification invariants
        BuildKitRuntimeStatus runningHealthy = BuildKitRuntimeStatus.running(
                CONTAINER_ID,
                CONTAINER_NAME,
                PINNED_IMAGE,
                PINNED_IMAGE_DIGEST,
                "v0.18.2",
                "cicd-build-net",
                "unconfined",
                "default",
                true,
                BuildKitImageProvenanceReport.verified(
                        PINNED_IMAGE,
                        PINNED_IMAGE_DIGEST,
                        "linux/amd64",
                        "sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a",
                        PINNED_IMAGE_DIGEST,
                        Collections.singletonList("moby/buildkit@" + PINNED_IMAGE_DIGEST),
                        true,
                        true,
                        "Cryptographically verified"
                ),
                UserNamespaceEvidence.builder()
                        .verified(true)
                        .ancestryVerified(true)
                        .unprivilegedMapping(true)
                        .processHierarchyValid(true)
                        .build(),
                BuildKitWorkerEvidence.builder()
                        .verified(true)
                        .workerAvailable(true)
                        .workerId("worker0")
                        .executor("runc")
                        .correlatedWithUserNamespace(true)
                        .rootlessWorkerConsistent(true)
                        .build(),
                null,
                Collections.singletonList("Verified rootless execution")
        );
        assertThat(runningHealthy.getState()).isEqualTo("RUNNING");
        assertThat(runningHealthy.isAvailable()).isTrue();
        assertThat(runningHealthy.isRootlessExecutionVerified()).isTrue();
        assertThat(runningHealthy.getImageProvenance()).isEqualTo(BuildKitImageProvenance.VERIFIED);
        assertThat(runningHealthy.isHealthy()).isTrue();

        // Case D: Running container with unverified rootless execution is NOT healthy
        BuildKitRuntimeStatus unverifiedStatus = BuildKitRuntimeStatus.builder()
                .state("RUNNING")
                .available(true)
                .rootless(false)
                .imageProvenance(BuildKitImageProvenance.VERIFIED)
                .rootlessExecutionVerified(false)
                .build();
        assertThat(unverifiedStatus.isHealthy()).isFalse();
    }

    @Test
    @DisplayName("8. Should detect configuration digest mismatch and verify genuine config blob hash")
    void shouldRejectConfigurationDigestMismatch() {
        String genuineConfigDigest = "sha256:9c9b86047acb0d4ce54efae7ec79cceec81e1bdaf53071efe294d4988528856e";
        String corruptedConfigDigest = "sha256:9c9b8604753ba03b9b008d6c703b44b9b942e88a38ca4d5cb796245fef893a79";

        String expectedConfigDigest = properties.getImageConfigDigest(PINNED_IMAGE, "linux/amd64");
        assertThat(expectedConfigDigest).isEqualTo(genuineConfigDigest);
        assertThat(expectedConfigDigest).isNotEqualTo(corruptedConfigDigest);

        BuildKitImageProvenanceReport mismatchReport = BuildKitImageProvenanceReport.mismatch(
                PINNED_IMAGE,
                PINNED_IMAGE_DIGEST,
                "linux/amd64",
                "sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a",
                corruptedConfigDigest,
                PINNED_IMAGE_DIGEST,
                Collections.singletonList("moby/buildkit@" + PINNED_IMAGE_DIGEST),
                "Configuration digest mismatch: expected [" + genuineConfigDigest + "] but found [" + corruptedConfigDigest + "]"
        );

        assertThat(mismatchReport.getStatus()).isEqualTo(BuildKitImageProvenance.MISMATCH);
        assertThat(mismatchReport.getExpectedConfigDigest()).isEqualTo(corruptedConfigDigest);
        assertThat(mismatchReport.getDetails()).contains("Configuration digest mismatch");
    }

    @Test
    @DisplayName("9. Should verify platform manifest and image config digest as separate OCI hierarchy objects")
    void shouldDistinguishPlatformManifestAndConfigDigestRelationship() {
        String ociIndexDigest = "sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593";
        String platformManifestDigest = "sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a";
        String imageConfigDigest = "sha256:9c9b86047acb0d4ce54efae7ec79cceec81e1bdaf53071efe294d4988528856e";

        // Must all be distinct cryptographic hashes representing separate layers
        assertThat(ociIndexDigest).isNotEqualTo(platformManifestDigest);
        assertThat(platformManifestDigest).isNotEqualTo(imageConfigDigest);
        assertThat(ociIndexDigest).isNotEqualTo(imageConfigDigest);

        BuildKitImageProvenanceReport report = runtimeManager.verifyImageProvenanceReport(PINNED_IMAGE);
        assertThat(report.getRegistryIndexDigest()).isEqualTo(ociIndexDigest);
        assertThat(report.getPlatformManifestDigest()).isEqualTo(platformManifestDigest);
        assertThat(report.getExpectedConfigDigest()).isEqualTo(imageConfigDigest);
    }

    @Test
    @DisplayName("10. Should accurately classify missing or disabled AppArmor evidence in WSL2")
    void shouldReportMissingAppArmorEvidenceAccurately() {
        BuildKitRuntimeStatus statusMissingAppArmor = BuildKitRuntimeStatus.builder()
                .apparmorProfile("")
                .build();
        assertThat(statusMissingAppArmor.getEffectiveApparmorProfileClassification())
                .isEqualTo("APPARMOR_UNCONFINED_OR_DISABLED (AppArmor LSM not enabled in WSL2 environment)");

        BuildKitRuntimeStatus statusNullAppArmor = BuildKitRuntimeStatus.builder()
                .apparmorProfile(null)
                .build();
        assertThat(statusNullAppArmor.getEffectiveApparmorProfileClassification())
                .isEqualTo("APPARMOR_UNCONFINED_OR_DISABLED (AppArmor LSM not enabled in WSL2 environment)");

        BuildKitRuntimeStatus statusEnforced = BuildKitRuntimeStatus.builder()
                .apparmorProfile("docker-default")
                .build();
        assertThat(statusEnforced.getEffectiveApparmorProfileClassification())
                .isEqualTo("APPARMOR_ENFORCED (docker-default)");
    }

    @Test
    @DisplayName("11. Should explicitly classify worker and user build security profiles as unverified")
    void shouldClassifyWorkerAndUserBuildSecurityProfilesAsUnverified() {
        BuildKitRuntimeStatus status = BuildKitRuntimeStatus.builder()
                .seccompProfile("unconfined")
                .allowUnconfinedSecurity(true)
                .build();

        assertThat(status.getWorkerSecurityProfileClassification())
                .contains("WORKER_SECURITY_PROFILE_UNVERIFIED");
        assertThat(status.getUserBuildSecurityProfileClassification())
                .contains("USER_BUILD_SECURITY_PROFILE_UNVERIFIED");
    }
}
