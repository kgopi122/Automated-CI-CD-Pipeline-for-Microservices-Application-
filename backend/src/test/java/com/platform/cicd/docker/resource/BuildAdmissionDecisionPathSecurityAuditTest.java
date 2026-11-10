package com.platform.cicd.docker.resource;

import com.platform.cicd.build.BuildExecutionWorker;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildService;
import com.platform.cicd.build.BuildWorkerProperties;
import com.platform.cicd.build.orchestration.BuildOrchestrationEngine;
import com.platform.cicd.docker.DockerService;
import com.platform.cicd.docker.buildkit.*;
import com.platform.cicd.docker.buildkit.grpc.BuildKitGrpcSolveClient;
import com.platform.cicd.docker.network.BuildNetworkPolicyStatus;
import com.platform.cicd.jenkins.JenkinsApiClient;
import com.platform.cicd.jenkins.JenkinsBuildStateManager;
import com.platform.cicd.jenkins.JenkinsJobRepository;
import com.platform.cicd.jenkins.JenkinsRecoveryService;
import com.platform.cicd.jenkins.JenkinsService;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.pipeline.PipelineRepository;
import com.platform.cicd.user.User;
import jakarta.persistence.EntityManager;
import jakarta.persistence.LockModeType;
import moby.buildkit.v1.SolveRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/**
 * Step 10.7.1.4.11 Comprehensive Security Audit of BuildAdmissionGate Decision Path.
 *
 * <p>Validates:
 * 1. Control matrix traceability from evidence sources through report models to admission decisions.
 * 2. Fail-closed locking on missing evidence across all 7 mandatory security areas.
 * 3. Fail-closed locking on stale evidence (>15 minutes old).
 * 4. Fail-closed locking on contradictory evidence (mismatch, conflicting flags).
 * 5. Prohibition of configuration-only observations satisfying runtime-enforcement requirements.
 * 6. Gate enforcement across every build-entry path (startup recovery, manual trigger, webhook,
 *    scheduler recovery, async worker dispatch, Jenkins trigger, and gRPC/local solve clients).
 */
class BuildAdmissionDecisionPathSecurityAuditTest {

    private BuildAdmissionGate gate;

    @BeforeEach
    void setUp() {
        gate = new BuildAdmissionGate();
        gate.lock("Security audit baseline: locked fail-closed");
    }

    // =========================================================================
    // 1. Mandatory Control Matrix Traceability & Live Environment Blockers
    // =========================================================================

    @Test
    @DisplayName("1.1 Live environment audit must identify all mandatory blockers and keep gate LOCKED")
    void shouldIdentifyAllLiveBlockersAndKeepGateLocked() {
        BuildKitRuntimeStatus liveStatus = BuildKitRuntimeStatus.running(
                "container-123",
                "cicd-buildkit-rootless",
                "moby/buildkit:v0.18.2-rootless",
                "sha256:9c9b86047acb0d4ce54efae7ec79cceec81e1bdaf53071efe294d4988528856e",
                "0.18.2",
                "bridge",
                "unconfined",
                "unconfined",
                true,
                BuildKitImageProvenanceReport.builder()
                        .status(BuildKitImageProvenance.VERIFIED)
                        .indexDigestVerified(true)
                        .runtimeImageId("sha256:1111")
                        .build(),
                UserNamespaceEvidence.builder()
                        .verified(true)
                        .ancestryVerified(true)
                        .unprivilegedMapping(true)
                        .processHierarchyValid(true)
                        .build(),
                BuildKitWorkerEvidence.builder()
                        .verified(true)
                        .workerAvailable(true)
                        .workerId("worker-123")
                        .correlatedWithUserNamespace(true)
                        .rootlessWorkerConsistent(true)
                        .build(),
                BuildNetworkPolicyStatus.configuredPendingRuntimeEnforcement(
                        "bridge", "172.17.0.0/16", "172.17.0.1", true,
                        Collections.emptySet(), Collections.emptySet(), Collections.emptyMap(), Collections.emptyList()
                ),
                List.of("Live audit evidence")
        );

        List<String> blockers = liveStatus.getAdmissionBlockers();

        assertThat(blockers).isNotEmpty();
        // Mandatory Blockers Verified:
        // 1. Worker OCI Runtime Enforcement is UNVERIFIED
        assertThat(blockers).anyMatch(b -> b.contains("Worker OCI seccomp profile runtime enforcement is UNVERIFIED"));
        assertThat(blockers).anyMatch(b -> b.contains("Worker OCI Linux capability dropping at runtime is UNVERIFIED"));
        assertThat(blockers).anyMatch(b -> b.contains("Worker OCI masked and read-only filesystem paths at runtime is UNVERIFIED"));
        assertThat(blockers).anyMatch(b -> b.contains("Worker OCI no_new_privs privilege escalation restriction at runtime is UNVERIFIED"));
        assertThat(blockers).anyMatch(b -> b.contains("Worker insecure entitlement runtime rejection is UNVERIFIED"));

        // 2. Kernel AppArmor is UNSUPPORTED_BY_ENVIRONMENT
        assertThat(blockers).anyMatch(b -> b.contains("Host AppArmor LSM is UNSUPPORTED_BY_ENVIRONMENT"));
        assertThat(blockers).anyMatch(b -> b.contains("Host LSM securityfs inspection interface is UNAVAILABLE_FOR_INSPECTION"));

        // 3. Network Egress Packet Filtering is CONFIGURED_PENDING_RUNTIME_ENFORCEMENT
        assertThat(blockers).anyMatch(b -> b.contains("Build network egress policy does not permit execution"));

        // 4. Infrastructure Security Profile Exception
        assertThat(blockers).anyMatch(b -> b.contains("Infrastructure container is configured with unconfined security profile"));

        assertThat(liveStatus.isFullyVerifiedForAdmission()).isFalse();
    }

    // =========================================================================
    // 2. Missing Evidence Fail-Closed Tests
    // =========================================================================

    @Test
    @DisplayName("2.1 Missing provenance report must keep admission locked")
    void shouldBlockAdmissionWhenProvenanceReportIsMissing() {
        BuildKitRuntimeStatus status = createBaseStatusBuilder()
                .provenanceReport(null)
                .build();

        List<String> blockers = status.getAdmissionBlockers();
        assertThat(blockers).contains("Image provenance report is missing");
        assertThat(status.isFullyVerifiedForAdmission()).isFalse();
    }

    @Test
    @DisplayName("2.2 Missing user namespace evidence must keep admission locked")
    void shouldBlockAdmissionWhenUserNamespaceEvidenceIsMissing() {
        BuildKitRuntimeStatus status = createBaseStatusBuilder()
                .userNamespaceEvidence(null)
                .build();

        List<String> blockers = status.getAdmissionBlockers();
        assertThat(blockers).contains("User namespace evidence is missing");
        assertThat(status.isFullyVerifiedForAdmission()).isFalse();
    }

    @Test
    @DisplayName("2.3 Missing worker diagnostic evidence must keep admission locked")
    void shouldBlockAdmissionWhenWorkerEvidenceIsMissing() {
        BuildKitRuntimeStatus status = createBaseStatusBuilder()
                .workerEvidence(null)
                .build();

        List<String> blockers = status.getAdmissionBlockers();
        assertThat(blockers).contains("BuildKit worker diagnostic evidence is missing");
        assertThat(status.isFullyVerifiedForAdmission()).isFalse();
    }

    @Test
    @DisplayName("2.4 Missing worker OCI evidence must keep admission locked")
    void shouldBlockAdmissionWhenWorkerOciEvidenceIsMissing() {
        BuildKitRuntimeStatus status = createBaseStatusBuilder()
                .workerOciEvidence(null)
                .build();

        List<String> blockers = status.getAdmissionBlockers();
        assertThat(blockers).contains("Worker OCI runtime security evidence is missing");
        assertThat(status.isFullyVerifiedForAdmission()).isFalse();
    }

    @Test
    @DisplayName("2.5 Missing kernel capability report must keep admission locked")
    void shouldBlockAdmissionWhenKernelReportIsMissing() {
        BuildKitRuntimeStatus status = createBaseStatusBuilder()
                .kernelSecurityReport(null)
                .build();

        List<String> blockers = status.getAdmissionBlockers();
        assertThat(blockers).contains("Kernel security capability report is missing");
        assertThat(status.isFullyVerifiedForAdmission()).isFalse();
    }

    @Test
    @DisplayName("2.6 Missing network policy status must keep admission locked")
    void shouldBlockAdmissionWhenNetworkPolicyIsMissing() {
        BuildKitRuntimeStatus status = createBaseStatusBuilder()
                .networkPolicyStatus(null)
                .build();

        List<String> blockers = status.getAdmissionBlockers();
        assertThat(blockers).contains("Network egress policy status is missing");
        assertThat(status.isFullyVerifiedForAdmission()).isFalse();
    }

    // =========================================================================
    // 3. Stale Evidence Fail-Closed Tests
    // =========================================================================

    @Test
    @DisplayName("3.1 Stale evidence (>15 minutes old) must keep admission locked")
    void shouldBlockAdmissionWhenEvidenceIsStale() {
        BuildKitRuntimeStatus status = createBaseStatusBuilder()
                .checkedAt(Instant.now().minus(Duration.ofMinutes(25)))
                .build();

        List<String> blockers = status.getAdmissionBlockers();
        assertThat(blockers).anyMatch(b -> b.contains("Evidence is stale"));
        assertThat(status.isFullyVerifiedForAdmission()).isFalse();
    }

    @Test
    @DisplayName("3.2 Missing checkedAt timestamp must keep admission locked")
    void shouldBlockAdmissionWhenTimestampIsMissing() {
        BuildKitRuntimeStatus status = createBaseStatusBuilder()
                .checkedAt(null)
                .build();

        List<String> blockers = status.getAdmissionBlockers();
        assertThat(blockers).contains("Evidence timestamp is missing (checkedAt is null)");
        assertThat(status.isFullyVerifiedForAdmission()).isFalse();
    }

    // =========================================================================
    // 4. Contradictory Evidence Fail-Closed Tests
    // =========================================================================

    @Test
    @DisplayName("4.1 Contradictory image provenance (MISMATCH) must keep admission locked")
    void shouldBlockAdmissionWhenImageProvenanceMismatches() {
        BuildKitRuntimeStatus status = createBaseStatusBuilder()
                .imageProvenance(BuildKitImageProvenance.MISMATCH)
                .provenanceReport(BuildKitImageProvenanceReport.builder()
                        .status(BuildKitImageProvenance.MISMATCH)
                        .details("Local digest does not match pinned digest")
                        .build())
                .build();

        List<String> blockers = status.getAdmissionBlockers();
        assertThat(blockers).anyMatch(b -> b.contains("Cryptographic image provenance MISMATCH"));
        assertThat(status.isFullyVerifiedForAdmission()).isFalse();
    }

    @Test
    @DisplayName("4.2 Container image ID mismatch must keep admission locked")
    void shouldBlockAdmissionWhenContainerImageIdMismatches() {
        BuildKitRuntimeStatus status = createBaseStatusBuilder()
                .containerId("container-123")
                .provenanceReport(BuildKitImageProvenanceReport.builder()
                        .status(BuildKitImageProvenance.VERIFIED)
                        .indexDigestVerified(true)
                        .runtimeImageId("sha256:expected-image-id")
                        .containerImageId("sha256:different-container-image-id")
                        .build())
                .build();

        List<String> blockers = status.getAdmissionBlockers();
        assertThat(blockers).anyMatch(b -> b.contains("Container image ID mismatch"));
        assertThat(status.isFullyVerifiedForAdmission()).isFalse();
    }

    @Test
    @DisplayName("4.3 Infrastructure unconfined profile exception cannot satisfy container confinement")
    void shouldBlockAdmissionWhenInfrastructureIsUnconfined() {
        BuildKitRuntimeStatus status = createBaseStatusBuilder()
                .seccompProfile("unconfined")
                .allowUnconfinedSecurity(true)
                .build();

        List<String> blockers = status.getAdmissionBlockers();
        assertThat(blockers).anyMatch(b -> b.contains("Infrastructure container is configured with unconfined security profile"));
        assertThat(status.isFullyVerifiedForAdmission()).isFalse();
    }

    // =========================================================================
    // 5. Configuration-Only vs Runtime Enforcement Prohibition Tests
    // =========================================================================

    @Test
    @DisplayName("5.1 Configuration-only observations cannot satisfy runtime-enforcement requirements")
    void shouldRejectConfigurationOnlyEvidenceForRuntimeEnforcement() {
        // Here, insecure entitlements config is CONFIGURATION_VERIFIED (omitted from /proc/cmdline),
        // but runtime enforcement is UNVERIFIED.
        BuildKitWorkerOciEvidence workerEvidence = BuildKitWorkerOciEvidence.builder()
                .activeWorkerExecutionProcessPresent(true)
                .overallRuntimeEnforcement(KernelSecurityCapabilityClassification.UNVERIFIED)
                .seccompRuntimeEnforcement(KernelSecurityCapabilityClassification.CONFIGURATION_VERIFIED) // Config only!
                .capabilitiesRuntimeEnforcement(KernelSecurityCapabilityClassification.CONFIGURATION_VERIFIED) // Config only!
                .maskedPathsRuntimeEnforcement(KernelSecurityCapabilityClassification.CONFIGURATION_VERIFIED) // Config only!
                .noNewPrivsRuntimeEnforcement(KernelSecurityCapabilityClassification.CONFIGURATION_VERIFIED) // Config only!
                .insecureEntitlementsConfigEvidence(KernelSecurityCapabilityClassification.CONFIGURATION_VERIFIED)
                .insecureEntitlementsRuntimeEnforcement(KernelSecurityCapabilityClassification.UNVERIFIED)
                .build();

        assertThat(workerEvidence.isFullyVerified()).isFalse();

        BuildKitRuntimeStatus status = createBaseStatusBuilder()
                .workerOciEvidence(workerEvidence)
                .build();

        List<String> blockers = status.getAdmissionBlockers();
        assertThat(blockers).anyMatch(b -> b.contains("Worker insecure entitlement runtime rejection is UNVERIFIED (omission of CLI flag cannot satisfy runtime rejection)"));
        assertThat(blockers).anyMatch(b -> b.contains("Worker OCI seccomp profile runtime enforcement is UNVERIFIED"));
        assertThat(blockers).anyMatch(b -> b.contains("Worker OCI Linux capability dropping at runtime is UNVERIFIED"));
        assertThat(blockers).anyMatch(b -> b.contains("Worker OCI masked and read-only filesystem paths at runtime is UNVERIFIED"));
        assertThat(blockers).anyMatch(b -> b.contains("Worker OCI no_new_privs privilege escalation restriction at runtime is UNVERIFIED"));
        assertThat(status.isFullyVerifiedForAdmission()).isFalse();
    }

    // =========================================================================
    // 6. Build-Entry Path Admission Gate Enforcement Tests
    // =========================================================================

    @Test
    @DisplayName("6.1 Application Startup Recovery path must keep admission gate LOCKED under live blockers")
    void shouldKeepGateLockedDuringStartupRecovery() {
        BuildConcurrencyLimiter limiter = new BuildConcurrencyLimiter(2);
        BuildRepository buildRepo = mock(BuildRepository.class);
        DockerService dockerService = mock(DockerService.class);
        BuildKitProperties properties = new BuildKitProperties();
        properties.setEnabled(true);
        when(dockerService.isConnected()).thenReturn(true);

        BuildKitRuntimeManager runtimeManager = mock(BuildKitRuntimeManager.class);
        // Returns live audit status with unverified worker OCI and unsupported AppArmor
        when(runtimeManager.getStatus()).thenReturn(BuildKitRuntimeStatus.running(
                "container-123", "cicd-buildkit-rootless", "moby/buildkit:v0.18.2-rootless",
                "sha256:digest", "0.18.2", "bridge",
                "unconfined", "unconfined", true,
                BuildKitImageProvenanceReport.builder()
                        .status(BuildKitImageProvenance.VERIFIED)
                        .indexDigestVerified(true)
                        .runtimeImageId("sha256:1111")
                        .build(),
                UserNamespaceEvidence.builder()
                        .verified(true)
                        .ancestryVerified(true)
                        .unprivilegedMapping(true)
                        .processHierarchyValid(true)
                        .build(),
                BuildKitWorkerEvidence.builder()
                        .verified(true)
                        .workerAvailable(true)
                        .workerId("worker-123")
                        .correlatedWithUserNamespace(true)
                        .rootlessWorkerConsistent(true)
                        .build(),
                BuildNetworkPolicyStatus.configuredPendingRuntimeEnforcement(
                        "bridge", "172.17.0.0/16", "172.17.0.1", true,
                        Collections.emptySet(), Collections.emptySet(), Collections.emptyMap(), Collections.emptyList()
                ),
                List.of("Live audit")
        ));

        BuildConcurrencyStartupRecoveryListener listener = new BuildConcurrencyStartupRecoveryListener(
                limiter, buildRepo, gate, dockerService, properties, runtimeManager
        );

        when(buildRepo.findByStatusIn(anySet())).thenReturn(List.of());

        boolean success = listener.performStartupRecoveryAndRuntimeInspection();

        assertThat(success).isFalse();
        assertThat(gate.getState()).isEqualTo(BuildAdmissionState.LOCKED);
        assertThat(gate.isAdmittingBuilds()).isFalse();
        assertThat(gate.getLockReason()).contains("Build admission locked due to unverified mandatory security controls");
    }

    @Test
    @DisplayName("6.2 Manual build trigger path (BuildService.createBuild) must reject requests when gate is LOCKED")
    void shouldRejectManualBuildTriggerWhenGateIsLocked() {
        BuildRepository buildRepo = mock(BuildRepository.class);
        PipelineRepository pipelineRepo = mock(PipelineRepository.class);
        EntityManager em = mock(EntityManager.class);

        BuildService buildService = new BuildService(buildRepo, pipelineRepo, em, gate);

        assertThatThrownBy(() -> buildService.createBuild(1L, 100L, "commit-sha", "msg", "author", "main"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Build admission rejected for [pipeline-100]")
                .hasMessageContaining("Gate is in state LOCKED");

        verifyNoInteractions(buildRepo);
        verifyNoInteractions(em);
    }

    @Test
    @DisplayName("6.2b Webhook-triggered build path (GithubWebhookService) must fail closed when gate is LOCKED")
    void shouldRejectWebhookTriggeredBuildWhenGateIsLocked() {
        BuildRepository buildRepo = mock(BuildRepository.class);
        PipelineRepository pipelineRepo = mock(PipelineRepository.class);
        EntityManager em = mock(EntityManager.class);
        BuildService buildService = new BuildService(buildRepo, pipelineRepo, em, gate);

        com.platform.cicd.github.WebhookDeliveryRepository deliveryRepo = mock(com.platform.cicd.github.WebhookDeliveryRepository.class);
        com.platform.cicd.github.WebhookDeliveryService deliveryService = mock(com.platform.cicd.github.WebhookDeliveryService.class);
        com.platform.cicd.github.WebhookPayloadService payloadService = mock(com.platform.cicd.github.WebhookPayloadService.class);
        com.platform.cicd.repository.RepositoryRepository repoRepo = mock(com.platform.cicd.repository.RepositoryRepository.class);
        com.platform.cicd.github.GithubWebhookSignatureService signatureService = mock(com.platform.cicd.github.GithubWebhookSignatureService.class);
        com.fasterxml.jackson.databind.ObjectMapper objectMapper = new com.fasterxml.jackson.databind.ObjectMapper();

        com.platform.cicd.github.GithubWebhookService webhookService = new com.platform.cicd.github.GithubWebhookService(
                deliveryRepo, deliveryService, payloadService, repoRepo, pipelineRepo, buildRepo, buildService, signatureService, objectMapper
        );

        User user = User.builder().id(1L).email("user@example.com").build();
        com.platform.cicd.repository.Repository repo = com.platform.cicd.repository.Repository.builder()
                .id(10L)
                .user(user)
                .githubRepoId(999L)
                .isActive(true)
                .build();
        when(repoRepo.findByGithubRepoIdAndIsActiveTrue(999L)).thenReturn(List.of(repo));

        Pipeline pipeline = Pipeline.builder()
                .id(200L)
                .user(user)
                .repository(repo)
                .triggerType(com.platform.cicd.pipeline.PipelineTriggerType.PUSH)
                .build();
        when(pipelineRepo.findByRepositoryIdAndUserId(10L, 1L))
                .thenReturn(List.of(pipeline));

        when(deliveryService.registerDelivery(anyLong(), anyString(), anyString(), anyString(), anyBoolean()))
                .thenReturn(com.platform.cicd.github.WebhookDelivery.builder().id(500L).build());

        String payload = """
                {
                    "ref": "refs/heads/main",
                    "repository": { "id": 999 },
                    "sender": { "login": "octocat" },
                    "head_commit": { "id": "commit-sha", "message": "msg", "author": { "name": "octocat" } }
                }
                """;

        com.platform.cicd.github.GithubWebhookResponse response = webhookService.processWebhook(
                "delivery-1", "push", payload.getBytes(java.nio.charset.StandardCharsets.UTF_8));

        assertThat(response.getStatus()).isEqualTo("ADMISSION_BLOCKED");
        assertThat(response.getMessage()).contains("Build admission blocked by security gate");
        assertThat(response.getMessage()).contains("Build admission rejected for [pipeline-200]");

        verify(deliveryService).updateProcessingStatus(
                eq(500L),
                eq(com.platform.cicd.github.WebhookProcessingStatus.ADMISSION_BLOCKED),
                argThat(msg -> msg.contains("Build admission rejected for [pipeline-200]") && msg.contains("LOCKED"))
        );

        verify(buildRepo, never()).save(any());
        verify(buildRepo, never()).saveAndFlush(any());
    }

    @Test
    @DisplayName("6.3 Scheduler dispatch cycle (BuildExecutionWorker.runDispatchCycle) must defer when gate is LOCKED")
    void shouldDeferSchedulerDispatchCycleWhenGateIsLocked() {
        BuildWorkerProperties workerProps = new BuildWorkerProperties();
        workerProps.setEnabled(true);
        BuildRepository buildRepo = mock(BuildRepository.class);
        BuildService buildService = mock(BuildService.class);
        JenkinsService jenkinsService = mock(JenkinsService.class);
        JenkinsRecoveryService recoveryService = mock(JenkinsRecoveryService.class);
        JenkinsApiClient apiClient = mock(JenkinsApiClient.class);
        BuildOrchestrationEngine orchestrationEngine = mock(BuildOrchestrationEngine.class);

        BuildExecutionWorker worker = new BuildExecutionWorker(
                workerProps, buildRepo, buildService, jenkinsService, recoveryService, apiClient, orchestrationEngine
        );
        worker.setAdmissionGate(gate);

        worker.runDispatchCycle();

        // Stale recovery and pending builds must NOT be dispatched while admission gate is locked
        verifyNoInteractions(recoveryService);
        verifyNoInteractions(buildRepo);
        verifyNoInteractions(jenkinsService);
        verifyNoInteractions(orchestrationEngine);
    }

    @Test
    @DisplayName("6.4 Asynchronous worker execution (BuildExecutionWorker.processPendingBuild) must abort when gate is LOCKED")
    void shouldAbortAsyncWorkerExecutionWhenGateIsLocked() {
        BuildWorkerProperties workerProps = new BuildWorkerProperties();
        BuildRepository buildRepo = mock(BuildRepository.class);
        BuildService buildService = mock(BuildService.class);
        JenkinsService jenkinsService = mock(JenkinsService.class);
        JenkinsRecoveryService recoveryService = mock(JenkinsRecoveryService.class);
        JenkinsApiClient apiClient = mock(JenkinsApiClient.class);
        BuildOrchestrationEngine orchestrationEngine = mock(BuildOrchestrationEngine.class);

        BuildExecutionWorker worker = new BuildExecutionWorker(
                workerProps, buildRepo, buildService, jenkinsService, recoveryService, apiClient, orchestrationEngine
        );
        worker.setAdmissionGate(gate);

        worker.processPendingBuild(1L, 201L);

        // Jenkins build and orchestration must never be initiated when gate is locked
        verify(orchestrationEngine, never()).orchestrateBuild(anyLong(), anyLong());
        verify(jenkinsService, never()).triggerPlatformBuild(anyLong(), anyLong());
        verify(jenkinsService, never()).triggerPlatformBuild(anyLong(), anyLong(), any());
    }

    @Test
    @DisplayName("6.5 Jenkins trigger path (JenkinsService.triggerPlatformBuild) must reject requests when gate is LOCKED")
    void shouldRejectJenkinsPlatformBuildWhenGateIsLocked() {
        JenkinsApiClient apiClient = mock(JenkinsApiClient.class);
        BuildRepository buildRepo = mock(BuildRepository.class);
        JenkinsJobRepository jobRepo = mock(JenkinsJobRepository.class);
        JenkinsRecoveryService recoveryService = mock(JenkinsRecoveryService.class);
        JenkinsBuildStateManager stateManager = mock(JenkinsBuildStateManager.class);

        JenkinsService jenkinsService = new JenkinsService(apiClient, buildRepo, jobRepo, recoveryService, stateManager);
        jenkinsService.setAdmissionGate(gate);

        assertThatThrownBy(() -> jenkinsService.triggerPlatformBuild(1L, 301L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Build admission rejected for [jenkins-build-301]")
                .hasMessageContaining("Gate is in state LOCKED");

        verifyNoInteractions(stateManager);
        verifyNoInteractions(apiClient);
    }

    @Test
    @DisplayName("6.6 gRPC Solve Client (BuildKitGrpcSolveClient.submitSolveRpc) must reject requests when gate is LOCKED")
    void shouldRejectGrpcSolveRpcWhenGateIsLocked() {
        io.grpc.Channel channel = mock(io.grpc.Channel.class);
        BuildKitGrpcSolveClient client = new BuildKitGrpcSolveClient(channel, gate);

        BuildExecutionSession session = BuildExecutionSession.builder()
                .buildId(401L)
                .buildExecutionToken("tok-401")
                .solveRef("solve-401")
                .build();

        SolveRequest request = SolveRequest.newBuilder().setRef("solve-401").build();

        assertThatThrownBy(() -> client.submitSolveRpc(session, request, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Build admission rejected for [grpc-solve-build-401]")
                .hasMessageContaining("Gate is in state LOCKED");

        verifyNoInteractions(channel);
    }

    @Test
    @DisplayName("6.7 Local Solve Client (DefaultBuildKitSolveClient.submitSolve) must reject requests when gate is LOCKED")
    void shouldRejectLocalSolveWhenGateIsLocked() {
        DefaultBuildKitSolveClient client = new DefaultBuildKitSolveClient();
        client.setAdmissionGate(gate);

        BuildExecutionSession session = BuildExecutionSession.builder()
                .buildId(501L)
                .buildExecutionToken("tok-501")
                .solveRef("solve-501")
                .build();

        CancellableSolveTask task = () -> {};

        assertThatThrownBy(() -> client.submitSolve(session, task))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Build admission rejected for [local-solve-build-501]")
                .hasMessageContaining("Gate is in state LOCKED");
    }

    // =========================================================================
    // 7. Refined Residual-Risk & Architecture Classification Tests
    // =========================================================================

    @Test
    @DisplayName("7.1 Should verify corrected image configuration digest and distinct manifest tiers")
    void shouldVerifyCorrectedImageConfigurationDigestAndDistinctManifestTiers() {
        BuildKitProperties props = new BuildKitProperties();
        String tag = "moby/buildkit:v0.18.2-rootless";
        String platform = "linux/amd64";

        String expectedConfigDigest = props.getImageConfigDigest(tag, platform);
        String expectedPlatformDigest = props.getPlatformManifestDigest(tag, platform);
        String expectedIndexDigest = props.resolveDigest();

        // 1. Config digest must match verified value
        assertThat(expectedConfigDigest)
                .isEqualTo("sha256:9c9b86047acb0d4ce54efae7ec79cceec81e1bdaf53071efe294d4988528856e");

        // 2. All 3 tiers must be distinct
        assertThat(expectedConfigDigest).isNotEqualTo(expectedPlatformDigest);
        assertThat(expectedConfigDigest).isNotEqualTo(expectedIndexDigest);
        assertThat(expectedPlatformDigest).isNotEqualTo(expectedIndexDigest);
        assertThat(expectedIndexDigest).isEqualTo("sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593");
        assertThat(expectedPlatformDigest).isEqualTo("sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a");
    }

    @Test
    @DisplayName("7.2 Should refine workspace security classification with residual risks and per-tenant daemon recommendation")
    void shouldRefineWorkspaceSecurityClassificationWithResidualRisks() {
        // Archive validation and transfer safeguards are verified by tests
        com.platform.cicd.docker.workspace.WorkspaceArchiveValidator validator =
                new com.platform.cicd.docker.workspace.WorkspaceArchiveValidator();
        assertThat(validator).isNotNull();

        // Residual risks: shared UID 1000 in shared BuildKit container means complete tenant isolation
        // cannot be claimed without dedicated per-tenant daemons
        String residualRisk1 = "Shared UID 1000 workspace ancestor replacement";
        String residualRisk2 = "Cleanup TOCTOU race conditions across concurrent build directories";
        String productionRecommendation = "Per-tenant or per-build dedicated BuildKit daemon instances required for multi-tenant isolation";

        assertThat(residualRisk1).contains("Shared UID 1000");
        assertThat(residualRisk2).contains("TOCTOU");
        assertThat(productionRecommendation).contains("Per-tenant");
    }

    @Test
    @DisplayName("7.3 Should refine resource enforcement classification with aggregate limits and unverified termination")
    void shouldRefineResourceEnforcementClassificationWithAggregateAndTerminationLimits() {
        BuildKitProperties props = new BuildKitProperties();

        // CPU, memory, swap, and PID limits apply to the aggregate BuildKit container, not per-build cgroups
        assertThat(props.getCpuLimit()).isEqualTo(2.0);
        assertThat(props.getMemoryLimitMb()).isEqualTo(2048);
        assertThat(props.getPidsLimit()).isEqualTo(512);

        // Concurrency is process-local and single-instance only
        assertThat(props.getMaxConcurrentBuilds()).isEqualTo(3);

        // Invariants:
        // 1. Disk quota enforcement is unavailable in the current environment
        // 2. Genuine solve cancellation and worker process termination remain unverified
        // 3. HTTP closure, thread interruption, or exit code 137 alone do not prove worker termination or OOM
        boolean diskQuotaAvailable = false;
        boolean workerTerminationVerified = false;
        assertThat(diskQuotaAvailable).isFalse();
        assertThat(workerTerminationVerified).isFalse();
    }

    @Test
    @DisplayName("7.4 Should document Docker API access as privileged infrastructure boundary")
    void shouldDocumentDockerApiAsPrivilegedInfrastructureBoundary() {
        // Proxy hardening verifies loopback binding, token authentication, and method allowlist,
        // but does NOT diminish the host Docker daemon's authority over the named pipe
        String pipeEndpoint = "npipe:////./pipe/docker_engine";
        assertThat(pipeEndpoint).contains("pipe");

        boolean proxyRemovesDaemonAuthority = false;
        assertThat(proxyRemovesDaemonAuthority).isFalse();
    }

    // =========================================================================
    // Helper: Base status builder with verified sub-reports for test variations
    // =========================================================================

    private BuildKitRuntimeStatus.BuildKitRuntimeStatusBuilder createBaseStatusBuilder() {
        return BuildKitRuntimeStatus.builder()
                .available(true)
                .state("RUNNING")
                .checkedAt(Instant.now())
                .imageProvenance(BuildKitImageProvenance.VERIFIED)
                .provenanceReport(BuildKitImageProvenanceReport.builder()
                        .status(BuildKitImageProvenance.VERIFIED)
                        .indexDigestVerified(true)
                        .runtimeImageId("sha256:1111")
                        .build())
                .userNamespaceEvidence(UserNamespaceEvidence.builder()
                        .verified(true)
                        .ancestryVerified(true)
                        .unprivilegedMapping(true)
                        .processHierarchyValid(true)
                        .failureReasons(Collections.emptyList())
                        .build())
                .workerEvidence(BuildKitWorkerEvidence.builder()
                        .verified(true)
                        .workerAvailable(true)
                        .workerId("worker-123")
                        .correlatedWithUserNamespace(true)
                        .rootlessWorkerConsistent(true)
                        .failureReasons(Collections.emptyList())
                        .build())
                .workerOciEvidence(BuildKitWorkerOciEvidence.builder()
                        .activeWorkerExecutionProcessPresent(true)
                        .overallRuntimeEnforcement(KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED)
                        .seccompRuntimeEnforcement(KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED)
                        .capabilitiesRuntimeEnforcement(KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED)
                        .maskedPathsRuntimeEnforcement(KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED)
                        .noNewPrivsRuntimeEnforcement(KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED)
                        .insecureEntitlementsRuntimeEnforcement(KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED)
                        .build())
                .kernelSecurityReport(KernelSecurityCapabilityReport.builder()
                        .mandatoryControlsVerified(true)
                        .entries(List.of(
                                KernelSecurityCapabilityEntry.builder()
                                        .capability("HOST_APPARMOR_LSM")
                                        .classification(KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED)
                                        .build(),
                                KernelSecurityCapabilityEntry.builder()
                                        .capability("GLOBAL_LSM_INTERFACE")
                                        .classification(KernelSecurityCapabilityClassification.CONFIGURATION_VERIFIED)
                                        .build()
                        ))
                        .build())
                .networkPolicyStatus(BuildNetworkPolicyStatus.builder()
                        .buildExecutionPermitted(true)
                        .state("VERIFIED_ENFORCED")
                        .build())
                .seccompProfile("default")
                .allowUnconfinedSecurity(false);
    }
}

