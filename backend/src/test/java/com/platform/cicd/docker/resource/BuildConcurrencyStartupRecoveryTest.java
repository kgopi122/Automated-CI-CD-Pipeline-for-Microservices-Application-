package com.platform.cicd.docker.resource;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.docker.DockerService;
import com.platform.cicd.docker.buildkit.*;
import com.platform.cicd.docker.network.BuildNetworkPolicyStatus;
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
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BuildConcurrencyStartupRecoveryTest {

    private BuildConcurrencyLimiter limiter;
    private BuildRepository buildRepository;
    private BuildConcurrencyStartupRecoveryListener recoveryListener;

    @BeforeEach
    void setUp() {
        limiter = new BuildConcurrencyLimiter(3);
        buildRepository = mock(BuildRepository.class);
        recoveryListener = new BuildConcurrencyStartupRecoveryListener(limiter, buildRepository);
    }

    @Test
    @DisplayName("Should reconstruct reservations on startup for in-flight and uncertain builds")
    void shouldReconstructReservationsOnStartup() {
        Build b1 = Build.builder().id(101L).status(BuildStatus.BUILDING).build();
        Build b2 = Build.builder().id(102L).status(BuildStatus.UNCERTAIN).build();

        when(buildRepository.findByStatusIn(anySet())).thenReturn(List.of(b1, b2));

        int count = recoveryListener.reconstructActiveBuildReservations();

        assertThat(count).isEqualTo(2);
        assertThat(limiter.getUnconfirmedCount()).isEqualTo(2);
        assertThat(limiter.getAvailablePermits()).isEqualTo(1); // 3 - 2 = 1 permit left
        assertThat(limiter.isSlotAvailable()).isTrue();

        // A new build can take the remaining 1 slot
        limiter.acquireSlot(201L, Duration.ZERO);
        assertThat(limiter.getAvailablePermits()).isEqualTo(0);
        assertThat(limiter.isSlotAvailable()).isFalse();

        // Any further build must be rejected (cannot exceed 3 builds)
        assertThatThrownBy(() -> limiter.acquireSlot(202L, Duration.ZERO))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Build concurrency quota exhausted");
    }

    @Test
    @DisplayName("Should cap permits at 0 when active/uncertain builds exceed maxSlots")
    void shouldCapPermitsWhenActiveBuildsExceedMaxSlots() {
        Build b1 = Build.builder().id(1L).status(BuildStatus.BUILDING).build();
        Build b2 = Build.builder().id(2L).status(BuildStatus.BUILDING).build();
        Build b3 = Build.builder().id(3L).status(BuildStatus.TRIGGERING).build();
        Build b4 = Build.builder().id(4L).status(BuildStatus.UNCERTAIN).build();

        when(buildRepository.findByStatusIn(anySet())).thenReturn(List.of(b1, b2, b3, b4));

        int count = recoveryListener.reconstructActiveBuildReservations();

        assertThat(count).isEqualTo(4);
        assertThat(limiter.getUnconfirmedCount()).isEqualTo(4);
        assertThat(limiter.getAvailablePermits()).isEqualTo(0);

        // When 1 of the 4 builds is confirmed stopped, permits should STILL be 0 because 3 remain unconfirmed
        limiter.recoverUnconfirmedSlot(4L, "Build 4 confirmed terminated");
        assertThat(limiter.getUnconfirmedCount()).isEqualTo(3);
        assertThat(limiter.getAvailablePermits()).isEqualTo(0);

        // When another build is confirmed stopped, now 2 remain unconfirmed, so 1 permit becomes available!
        limiter.recoverUnconfirmedSlot(3L, "Build 3 confirmed terminated");
        assertThat(limiter.getUnconfirmedCount()).isEqualTo(2);
        assertThat(limiter.getAvailablePermits()).isEqualTo(1);
    }

    @Test
    @DisplayName("Should apply conservative lockout if DB query fails on startup")
    void shouldApplyConservativeLockoutWhenDbFails() {
        when(buildRepository.findByStatusIn(anySet())).thenThrow(new RuntimeException("Database offline"));

        int result = recoveryListener.reconstructActiveBuildReservations();

        assertThat(result).isEqualTo(-1);
        assertThat(limiter.getUnconfirmedCount()).isEqualTo(1);
        assertThat(limiter.getAvailablePermits()).isEqualTo(2); // Conservative reservation taken
    }

    @Test
    @DisplayName("Should prevent duplicate reservations during startup reconstruction")
    void shouldPreventDuplicateReservations() {
        boolean first = limiter.reconstructReservation(501L, "Initial recovery");
        boolean second = limiter.reconstructReservation(501L, "Duplicate recovery");

        assertThat(first).isTrue();
        assertThat(second).isFalse();
        assertThat(limiter.getUnconfirmedCount()).isEqualTo(1);
        assertThat(limiter.getAvailablePermits()).isEqualTo(2);
    }

    @Test
    @DisplayName("Should transition admission gate to READY on successful startup recovery")
    void shouldTransitionGateToReadyOnSuccess() {
        when(buildRepository.findByStatusIn(anySet())).thenReturn(List.of());

        boolean success = recoveryListener.performStartupRecoveryAndRuntimeInspection();

        assertThat(success).isTrue();
        assertThat(recoveryListener.getAdmissionGate().getState()).isEqualTo(BuildAdmissionState.READY);
        assertThat(recoveryListener.getAdmissionGate().isAdmittingBuilds()).isTrue();
    }

    @Test
    @DisplayName("Should lock admission gate when database query fails during startup recovery")
    void shouldLockGateWhenDatabaseQueryFails() {
        when(buildRepository.findByStatusIn(anySet())).thenThrow(new RuntimeException("DB Connection Timeout"));

        boolean success = recoveryListener.performStartupRecoveryAndRuntimeInspection();

        assertThat(success).isFalse();
        assertThat(recoveryListener.getAdmissionGate().getState()).isEqualTo(BuildAdmissionState.LOCKED);
        assertThat(recoveryListener.getAdmissionGate().isAdmittingBuilds()).isFalse();
        assertThat(recoveryListener.getAdmissionGate().getLockReason()).contains("Database query failed");
    }

    @Test
    @DisplayName("Should lock admission gate when BuildKit enabled but Docker is unavailable")
    void shouldLockGateWhenBuildKitEnabledButDockerUnavailable() {
        DockerService dockerService = mock(DockerService.class);
        BuildKitProperties buildKitProperties = new BuildKitProperties();
        buildKitProperties.setEnabled(true);
        when(dockerService.isConnected()).thenReturn(false);

        BuildConcurrencyStartupRecoveryListener customListener = new BuildConcurrencyStartupRecoveryListener(
                limiter,
                buildRepository,
                new BuildAdmissionGate(),
                dockerService,
                buildKitProperties
        );

        when(buildRepository.findByStatusIn(anySet())).thenReturn(List.of());

        boolean success = customListener.performStartupRecoveryAndRuntimeInspection();

        assertThat(success).isFalse();
        assertThat(customListener.getAdmissionGate().getState()).isEqualTo(BuildAdmissionState.LOCKED);
        assertThat(customListener.getAdmissionGate().isAdmittingBuilds()).isFalse();
        assertThat(customListener.getAdmissionGate().getLockReason()).contains("Docker daemon is disconnected or unavailable");
    }

    @Test
    @DisplayName("Should lock admission gate when BuildKit daemon is unhealthy or unavailable")
    void shouldLockGateWhenBuildKitDaemonIsUnhealthy() {
        DockerService dockerService = mock(DockerService.class);
        BuildKitProperties buildKitProperties = new BuildKitProperties();
        buildKitProperties.setEnabled(true);
        when(dockerService.isConnected()).thenReturn(true);

        BuildKitRuntimeManager runtimeManager = mock(BuildKitRuntimeManager.class);
        when(runtimeManager.getStatus()).thenReturn(BuildKitRuntimeStatus.unhealthy("BuildKit container probe failed"));

        BuildConcurrencyStartupRecoveryListener customListener = new BuildConcurrencyStartupRecoveryListener(
                limiter,
                buildRepository,
                new BuildAdmissionGate(),
                dockerService,
                buildKitProperties,
                runtimeManager
        );

        when(buildRepository.findByStatusIn(anySet())).thenReturn(List.of());

        boolean success = customListener.performStartupRecoveryAndRuntimeInspection();

        assertThat(success).isFalse();
        assertThat(customListener.getAdmissionGate().getState()).isEqualTo(BuildAdmissionState.LOCKED);
        assertThat(customListener.getAdmissionGate().isAdmittingBuilds()).isFalse();
        assertThat(customListener.getAdmissionGate().getLockReason()).contains("BuildKit daemon is not running, unhealthy, or unverified");
    }

    @Test
    @DisplayName("Should lock admission gate when BuildKit workers cannot be verified")
    void shouldLockGateWhenBuildKitWorkersUnverified() {
        DockerService dockerService = mock(DockerService.class);
        BuildKitProperties buildKitProperties = new BuildKitProperties();
        buildKitProperties.setEnabled(true);
        when(dockerService.isConnected()).thenReturn(true);

        BuildKitRuntimeManager runtimeManager = mock(BuildKitRuntimeManager.class);
        BuildKitRuntimeStatus status = BuildKitRuntimeStatus.builder()
                .available(true)
                .state("RUNNING")
                .workerEvidence(BuildKitWorkerEvidence.builder()
                        .verified(false)
                        .workerAvailable(false) // No active worker!
                        .build())
                .build();
        when(runtimeManager.getStatus()).thenReturn(status);

        BuildConcurrencyStartupRecoveryListener customListener = new BuildConcurrencyStartupRecoveryListener(
                limiter,
                buildRepository,
                new BuildAdmissionGate(),
                dockerService,
                buildKitProperties,
                runtimeManager
        );

        when(buildRepository.findByStatusIn(anySet())).thenReturn(List.of());

        boolean success = customListener.performStartupRecoveryAndRuntimeInspection();

        assertThat(success).isFalse();
        assertThat(customListener.getAdmissionGate().getState()).isEqualTo(BuildAdmissionState.LOCKED);
        assertThat(customListener.getAdmissionGate().isAdmittingBuilds()).isFalse();
        assertThat(customListener.getAdmissionGate().getLockReason()).contains("BuildKit worker availability could not be verified");
    }

    @Test
    @DisplayName("Should transition admission gate to READY when Docker, BuildKit daemon and all mandatory security controls are verified")
    void shouldTransitionToReadyWhenAllStartupChecksSucceed() {
        DockerService dockerService = mock(DockerService.class);
        BuildKitProperties buildKitProperties = new BuildKitProperties();
        buildKitProperties.setEnabled(true);
        when(dockerService.isConnected()).thenReturn(true);

        BuildKitRuntimeManager runtimeManager = mock(BuildKitRuntimeManager.class);
        BuildKitRuntimeStatus status = BuildKitRuntimeStatus.builder()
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
                .allowUnconfinedSecurity(false)
                .build();
        when(runtimeManager.getStatus()).thenReturn(status);

        BuildConcurrencyStartupRecoveryListener customListener = new BuildConcurrencyStartupRecoveryListener(
                limiter,
                buildRepository,
                new BuildAdmissionGate(),
                dockerService,
                buildKitProperties,
                runtimeManager
        );

        when(buildRepository.findByStatusIn(anySet())).thenReturn(List.of());

        boolean success = customListener.performStartupRecoveryAndRuntimeInspection();

        assertThat(success).isTrue();
        assertThat(customListener.getAdmissionGate().getState()).isEqualTo(BuildAdmissionState.READY);
        assertThat(customListener.getAdmissionGate().isAdmittingBuilds()).isTrue();
    }

    @Test
    @DisplayName("Should lock admission gate when mandatory security controls have unverified blockers")
    void shouldLockGateWhenMandatorySecurityControlsHaveBlockers() {
        DockerService dockerService = mock(DockerService.class);
        BuildKitProperties buildKitProperties = new BuildKitProperties();
        buildKitProperties.setEnabled(true);
        when(dockerService.isConnected()).thenReturn(true);

        BuildKitRuntimeManager runtimeManager = mock(BuildKitRuntimeManager.class);
        // Live status has unverified worker OCI, unsupported AppArmor, and unverified packet filtering
        BuildKitRuntimeStatus liveStatus = BuildKitRuntimeStatus.running(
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
                List.of("Live audit evidence")
        );
        when(runtimeManager.getStatus()).thenReturn(liveStatus);

        BuildConcurrencyStartupRecoveryListener customListener = new BuildConcurrencyStartupRecoveryListener(
                limiter,
                buildRepository,
                new BuildAdmissionGate(),
                dockerService,
                buildKitProperties,
                runtimeManager
        );

        when(buildRepository.findByStatusIn(anySet())).thenReturn(List.of());

        boolean success = customListener.performStartupRecoveryAndRuntimeInspection();

        assertThat(success).isFalse();
        assertThat(customListener.getAdmissionGate().getState()).isEqualTo(BuildAdmissionState.LOCKED);
        assertThat(customListener.getAdmissionGate().isAdmittingBuilds()).isFalse();
        assertThat(customListener.getAdmissionGate().getLockReason())
                .contains("Build admission locked due to unverified mandatory security controls")
                .contains("Worker OCI seccomp profile runtime enforcement is UNVERIFIED")
                .contains("Host AppArmor LSM is UNSUPPORTED_BY_ENVIRONMENT");
    }

    @Test
    @DisplayName("Should preserve and retain permits across worker shutdown and application restart without premature release")
    void shouldPreserveAndRetainPermitsAcrossShutdownAndRestart() {
        Build b1 = Build.builder().id(501L).status(BuildStatus.BUILDING).build();
        Build b2 = Build.builder().id(502L).status(BuildStatus.QUEUED).build();
        Build b3 = Build.builder().id(503L).status(BuildStatus.UNCERTAIN).build();

        when(buildRepository.findByStatusIn(anySet())).thenReturn(List.of(b1, b2, b3));

        // 1. Simulate application restart
        int reconstructed = recoveryListener.reconstructActiveBuildReservations();

        assertThat(reconstructed).isEqualTo(3);
        assertThat(limiter.getUnconfirmedCount()).isEqualTo(3);
        assertThat(limiter.getAvailablePermits()).isEqualTo(0); // All 3 slots safely held!

        // 2. Duplicate restart event must NOT double-allocate permits or crash
        int duplicateReconstruct = recoveryListener.reconstructActiveBuildReservations();
        assertThat(duplicateReconstruct).isEqualTo(0); // None newly reserved
        assertThat(limiter.getUnconfirmedCount()).isEqualTo(3);
        assertThat(limiter.getAvailablePermits()).isEqualTo(0);

        // 3. New build cannot be admitted while unconfirmed permits are retained
        assertThat(limiter.isSlotAvailable()).isFalse();
        assertThatThrownBy(() -> limiter.acquireSlot(999L, Duration.ZERO))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Build concurrency quota exhausted");

        // 4. Permit is released ONLY upon authoritative confirmation
        limiter.recoverUnconfirmedSlot(501L, "Confirmed completed SUCCESS");
        assertThat(limiter.getUnconfirmedCount()).isEqualTo(2);
        assertThat(limiter.getAvailablePermits()).isEqualTo(1); // 1 slot freed

        // 5. Build 503 is UNCERTAIN - remains unconfirmed until explicit recovery
        assertThat(limiter.isBuildTracked(503L)).isTrue();
    }
}

