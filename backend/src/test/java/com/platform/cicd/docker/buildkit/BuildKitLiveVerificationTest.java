package com.platform.cicd.docker.buildkit;

import com.github.dockerjava.api.DockerClient;
import com.platform.cicd.docker.DockerConfiguration;
import com.platform.cicd.docker.DockerProperties;
import com.platform.cicd.docker.DockerService;
import com.platform.cicd.docker.network.BuildNetworkControl;
import com.platform.cicd.docker.network.BuildNetworkEgressProperties;
import com.platform.cicd.docker.network.BuildNetworkEgressValidator;
import com.platform.cicd.docker.network.BuildNetworkManager;
import com.platform.cicd.docker.network.BuildNetworkPolicyStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Live verification test for the Rootless BuildKit Runtime.
 *
 * <p>When Docker is stopped/offline:
 * Verifies that the platform strictly fails closed (reports OFFLINE, image unverified, no activation).
 *
 * <p>When Docker is online and reachable:
 * Starts the BuildKit runtime through BuildKitRuntimeManager, verifies pinned image digest provenance,
 * validates container security profiles, inspects UID/GID mappings and process ancestry, queries worker
 * diagnostics, and confirms graceful shutdown.
 */
class BuildKitLiveVerificationTest {

    private static final Logger log = LoggerFactory.getLogger(BuildKitLiveVerificationTest.class);

    private DockerClient dockerClient;
    private DockerService dockerService;
    private BuildKitProperties buildKitProperties;
    private BuildKitRuntimeManager runtimeManager;
    private boolean isDockerAvailable;

    @BeforeEach
    void setUp() {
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
        // Required on Docker Desktop WSL2 for rootlesskit user namespace creation (clone/unshare)
        buildKitProperties.setSeccompProfile("unconfined");
        buildKitProperties.setAllowUnconfinedSecurity(true);

        BuildNetworkEgressProperties egressProperties = new BuildNetworkEgressProperties();
        egressProperties.setNetworkName("cicd-build-net");
        egressProperties.setAllowIncompleteControlsInDev(true);
        BuildNetworkEgressValidator egressValidator = new BuildNetworkEgressValidator(egressProperties);
        BuildNetworkManager networkManager = new BuildNetworkManager(egressProperties, dockerService, dockerClient, egressValidator);

        runtimeManager = new BuildKitRuntimeManager(dockerClient, dockerService, buildKitProperties, networkManager);
    }

    @AfterEach
    void tearDown() {
        if (runtimeManager != null && isDockerAvailable) {
            try {
                runtimeManager.stopRuntime();
            } catch (Exception e) {
                log.warn("Error during teardown stopRuntime: {}", e.getMessage());
            }
        }
    }

    @Test
    @DisplayName("Live verification: Validate fail-closed behavior when offline or full runtime flow when online")
    void executeLiveVerification() {
        if (!isDockerAvailable) {
            log.info("Docker daemon is OFFLINE. Verifying strict fail-closed security invariants...");

            BuildKitRuntimeStatus status = runtimeManager.getStatus();
            assertThat(status.getState()).isEqualTo("OFFLINE");
            assertThat(status.isAvailable()).isFalse();
            assertThat(status.getImageProvenance()).isEqualTo(BuildKitImageProvenance.UNVERIFIED);
            assertThat(status.isRootlessExecutionVerified()).isFalse();

            BuildKitRuntimeStatus startAttempt = runtimeManager.ensureRuntimeStarted();
            assertThat(startAttempt.getState()).isEqualTo("OFFLINE");
            assertThat(startAttempt.isAvailable()).isFalse();

            log.info("Verified fail-closed invariant: Runtime activation is strictly prevented when Docker daemon is offline.");
            return;
        }

        log.info("Docker daemon is ONLINE. Executing live Rootless BuildKit runtime verification...");

        // 1. Image Provenance & Platform Verification (Independent Identifiers)
        String fullImage = buildKitProperties.getPinnedFullImage();
        BuildKitImageProvenanceReport report = runtimeManager.verifyImageProvenanceReport(fullImage);
        log.info("Image Provenance Report: status={}, indexVerified={}, platformVerified={}, platform={}",
                report.getStatus(), report.isIndexDigestVerified(), report.isPlatformDigestVerified(), report.getSelectedPlatform());
        log.info("  - Registry Multi-Arch Index Digest: {}", report.getRegistryIndexDigest());
        log.info("  - Selected Platform Manifest Digest: {}", report.getPlatformManifestDigest());
        log.info("  - Local Docker Image Config ID: {}", report.getLocalImageConfigId());
        log.info("  - Local RepoDigests: {}", report.getLocalRepoDigests());

        assertThat(report.getStatus()).isEqualTo(BuildKitImageProvenance.VERIFIED);
        assertThat(report.getRegistryIndexDigest()).isEqualTo("sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593");
        assertThat(report.getPlatformManifestDigest()).isEqualTo("sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a");
        assertThat(report.getLocalRepoDigests()).anyMatch(rd -> rd.contains("sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593"));

        // 2. Start BuildKit runtime via Spring Boot BuildKitRuntimeManager
        BuildKitRuntimeStatus status = runtimeManager.ensureRuntimeStarted();
        log.info("Runtime Started: state={}, available={}, provenance={}, rootlessVerified={}",
                status.getState(), status.isAvailable(), status.getImageProvenance(), status.isRootlessExecutionVerified());
        log.info("  - Container Image Reference (.Config.Image): {}", status.getProvenanceReport().getContainerImageReference());
        log.info("  - Container Image ID (.Image): {}", status.getProvenanceReport().getContainerImageId());

        assertThat(status.getState()).isEqualTo("RUNNING");
        assertThat(status.isAvailable()).isTrue();
        assertThat(status.getImageProvenance()).isEqualTo(BuildKitImageProvenance.VERIFIED);
        assertThat(status.isRootlessExecutionVerified()).isTrue();
        assertThat(status.getProvenanceReport().getContainerImageReference()).isEqualTo(buildKitProperties.getPinnedFullImage());
        assertThat(status.getProvenanceReport().getContainerImageId()).isNotBlank().startsWith("sha256:");
        // Local image config ID is tracked independently from registry index digest
        assertThat(status.getProvenanceReport().getLocalImageConfigId()).isNotBlank().startsWith("sha256:");

        // 3. User Namespace & Process Ancestry Evidence
        UserNamespaceEvidence userns = status.getUserNamespaceEvidence();
        assertThat(userns).isNotNull();
        assertThat(userns.isFullyVerified()).isTrue();
        assertThat(userns.isAncestryVerified()).isTrue();
        log.info("User Namespace Evidence: targetPid={}, command={}, ancestryVerified={}, details={}",
                userns.getTargetProcessPid(), userns.getTargetProcessCommand(), userns.isAncestryVerified(), userns.getVerifiedDetails());

        // 4. BuildKit Worker Diagnostics
        BuildKitWorkerEvidence worker = status.getWorkerEvidence();
        assertThat(worker).isNotNull();
        assertThat(worker.isFullyVerified()).isTrue();
        assertThat(worker.isCorrelatedWithUserNamespace()).isTrue();
        assertThat(worker.getExecutor()).isEqualTo("oci");
        log.info("BuildKit Worker Evidence: workerId={}, executor={}, snapshotter={}, platforms={}",
                worker.getWorkerId(), worker.getExecutor(), worker.getSnapshotter(), worker.getPlatforms());

        // 5. Network Egress Policy Verification
        BuildNetworkPolicyStatus netStatus = status.getNetworkPolicyStatus();
        assertThat(netStatus).isNotNull();
        assertThat(netStatus.getNetworkName()).isEqualTo("cicd-build-net");
        assertThat(netStatus.isIccDisabled()).isTrue();
        assertThat(netStatus.getEnforcedControls()).contains(
                BuildNetworkControl.ICC_DISABLED,
                BuildNetworkControl.NO_HOST_NETWORKING,
                BuildNetworkControl.ISOLATED_BRIDGE_SUBNET,
                BuildNetworkControl.STATIC_DESTINATION_VALIDATION
        );
        log.info("Network Policy Status: state={}, iccDisabled={}, enforcedCount={}, pendingCount={}, buildPermitted={}",
                netStatus.getState(), netStatus.isIccDisabled(), netStatus.getEnforcedControls().size(),
                netStatus.getPendingControls().size(), netStatus.isBuildExecutionPermitted());
        assertThat(netStatus.isBuildExecutionPermitted()).isFalse(); // Fail-closed: pending host controls prohibit build execution
        assertThat(netStatus.getControlStates().get(BuildNetworkControl.ICC_DISABLED))
                .isEqualTo(com.platform.cicd.docker.network.NetworkControlState.ENFORCEMENT_VERIFIED);
        assertThat(netStatus.getControlStates().get(BuildNetworkControl.NO_USER_NETWORK_OVERRIDE))
                .isEqualTo(com.platform.cicd.docker.network.NetworkControlState.ENFORCEMENT_VERIFIED);
        assertThat(netStatus.getControlStates().get(BuildNetworkControl.IPV6_EGRESS_FILTERING))
                .isEqualTo(com.platform.cicd.docker.network.NetworkControlState.PENDING_OR_UNAVAILABLE);
        assertThat(netStatus.getPendingControls()).contains(
                BuildNetworkControl.KERNEL_EGRESS_FIREWALL,
                BuildNetworkControl.CLOUD_METADATA_SINKHOLE,
                BuildNetworkControl.DNS_EGRESS_SINKHOLE,
                BuildNetworkControl.IPV6_EGRESS_FILTERING
        );

        // 6. Graceful Shutdown & Exit Code Verification
        long shutdownStart = System.currentTimeMillis();
        runtimeManager.stopRuntime();
        long shutdownDurationMs = System.currentTimeMillis() - shutdownStart;

        BuildKitRuntimeStatus postStopStatus = runtimeManager.getStatus();
        log.info("Runtime Status After Stop: state={}, shutdownDuration={}ms", postStopStatus.getState(), shutdownDurationMs);
        assertThat(postStopStatus.getState()).isNotEqualTo("RUNNING");
        assertThat(shutdownDurationMs).isLessThan(10000); // Must terminate within 10-second timeout

        // Inspect stopped container exit status directly
        var runningContainers = dockerClient.listContainersCmd().withShowAll(false)
                .withNameFilter(java.util.Collections.singletonList(buildKitProperties.getContainerName())).exec();
        assertThat(runningContainers).isEmpty(); // Zero running containers remain

        var stoppedContainers = dockerClient.listContainersCmd().withShowAll(true)
                .withNameFilter(java.util.Collections.singletonList(buildKitProperties.getContainerName())).exec();
        if (!stoppedContainers.isEmpty()) {
            String stoppedId = stoppedContainers.get(0).getId();
            var stoppedInspect = dockerClient.inspectContainerCmd(stoppedId).exec();
            Integer exitCode = stoppedInspect.getState() != null ? stoppedInspect.getState().getExitCode() : null;
            log.info("Stopped container inspect: exitCode={}, status={}, duration={}ms",
                    exitCode, stoppedInspect.getState().getStatus(), shutdownDurationMs);
            // RootlessKit propagates buildkitd v0.18.2 SIGTERM exit status 1 upon receiving termination signal
            assertThat(exitCode).isIn(0, 1, 130, 143);
            dockerClient.removeContainerCmd(stoppedId).exec();
            log.info("Cleaned up stopped BuildKit container: {}", stoppedId);
        }
    }
}
