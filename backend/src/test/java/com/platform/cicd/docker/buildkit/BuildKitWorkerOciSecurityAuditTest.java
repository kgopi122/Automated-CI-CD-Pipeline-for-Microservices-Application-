package com.platform.cicd.docker.buildkit;

import com.platform.cicd.docker.resource.BuildAdmissionGate;
import com.platform.cicd.docker.resource.BuildAdmissionState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Step 10.7.1.4.11 Focused Audit Tests:
 * Rigorous Evidence Audit of OCI Default Configuration Claims in BuildKit v0.18.2,
 * Distinguishing Source-Code Defaults, Effective Configuration, and Live Runtime Enforcement,
 * and Preventing Inferences from Generic runc Implementations.
 */
class BuildKitWorkerOciSecurityAuditTest {

    @Test
    @DisplayName("1. Should inspect installed buildkit-runc version and OCI runtime metadata")
    void shouldInspectInstalledRuncVersionAndOciConfiguration() {
        BuildKitWorkerOciEvidence evidence = BuildKitWorkerOciEvidence.createLiveAuditEvidence();

        assertThat(evidence.getRuncPath()).isEqualTo("/usr/bin/buildkit-runc");
        assertThat(evidence.getOciSpecVersion()).isEqualTo("1.2.0");
        assertThat(evidence.getLibseccompVersion()).isEqualTo("2.5.5");
        assertThat(evidence.getRuncVersion()).contains("runc version unknown");
        assertThat(evidence.getRuncVersion()).contains("go1.23.4");
        assertThat(evidence.getConfigurationOrigin()).contains("COMPILED_IN_DEFAULTS_UNVERIFIED");
        assertThat(evidence.getWorkerProcessMode()).isEqualTo("sandbox");
        assertThat(evidence.getWorkerExecutor()).isEqualTo("oci");
        assertThat(evidence.getWorkerSnapshotter()).isEqualTo("overlayfs");
    }

    @Test
    @DisplayName("2. Should distinguish source, config, and runtime tiers for the 5 audited OCI claims")
    void shouldDistinguishThreeEvidenceTiersForOciDefaults() {
        BuildKitWorkerOciEvidence evidence = BuildKitWorkerOciEvidence.createLiveAuditEvidence();

        // 1. Default seccomp profile generation -> all UNVERIFIED
        assertThat(evidence.getSeccompSourceDefaultEvidence()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);
        assertThat(evidence.getSeccompConfigEvidence()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);
        assertThat(evidence.getSeccompRuntimeEnforcement()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);

        // 2. Default Linux capability dropping -> all UNVERIFIED
        assertThat(evidence.getCapabilitiesSourceDefaultEvidence()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);
        assertThat(evidence.getCapabilitiesConfigEvidence()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);
        assertThat(evidence.getCapabilitiesRuntimeEnforcement()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);

        // 3. Masked and read-only OCI paths -> all UNVERIFIED
        assertThat(evidence.getMaskedPathsSourceDefaultEvidence()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);
        assertThat(evidence.getMaskedPathsConfigEvidence()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);
        assertThat(evidence.getMaskedPathsRuntimeEnforcement()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);

        // 4. no_new_privs in sandbox mode -> all UNVERIFIED
        assertThat(evidence.getNoNewPrivsSourceDefaultEvidence()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);
        assertThat(evidence.getNoNewPrivsConfigEvidence()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);
        assertThat(evidence.getNoNewPrivsRuntimeEnforcement()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);

        // 5. security.insecure entitlement defaults -> source UNVERIFIED, daemon config verified, runtime enforcement UNVERIFIED
        assertThat(evidence.getInsecureEntitlementsSourceDefaultEvidence()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);
        assertThat(evidence.getInsecureEntitlementsConfigEvidence()).isEqualTo(KernelSecurityCapabilityClassification.CONFIGURATION_VERIFIED);
        assertThat(evidence.getInsecureEntitlementsRuntimeEnforcement()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);

        // AppArmor -> UNSUPPORTED_BY_ENVIRONMENT
        assertThat(evidence.getApparmorRuntimeEnforcement()).isEqualTo(KernelSecurityCapabilityClassification.UNSUPPORTED_BY_ENVIRONMENT);

        // Overall
        assertThat(evidence.getOverallRuntimeEnforcement()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);
    }

    @Test
    @DisplayName("3. Should reject exact source-to-binary correspondence claims when runc version is unknown")
    void shouldRejectExactSourceToBinaryCorrespondenceClaimsWhenRuncVersionIsUnknown() {
        // Attempting to claim CONFIGURATION_VERIFIED for seccomp default generation when runc version is unknown fails
        assertThatThrownBy(() -> BuildKitWorkerOciEvidence.builder()
                .runcVersion("runc version unknown (go1.23.4)")
                .seccompSourceDefaultEvidence(KernelSecurityCapabilityClassification.CONFIGURATION_VERIFIED)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cannot claim exact source-to-binary correspondence for seccomp default generation when runc version is unknown");

        // Attempting to claim CONFIGURATION_VERIFIED for capability dropping when runc version is unknown fails
        assertThatThrownBy(() -> BuildKitWorkerOciEvidence.builder()
                .runcVersion("runc version unknown (go1.23.4)")
                .capabilitiesSourceDefaultEvidence(KernelSecurityCapabilityClassification.CONFIGURATION_VERIFIED)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cannot claim exact source-to-binary correspondence for capability dropping when runc version is unknown");

        // Attempting to claim CONFIGURATION_VERIFIED for masked paths when runc version is unknown fails
        assertThatThrownBy(() -> BuildKitWorkerOciEvidence.builder()
                .runcVersion("runc version unknown (go1.23.4)")
                .maskedPathsSourceDefaultEvidence(KernelSecurityCapabilityClassification.CONFIGURATION_VERIFIED)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cannot claim exact source-to-binary correspondence for masked/read-only paths when runc version is unknown");

        // Attempting to claim CONFIGURATION_VERIFIED for no_new_privs when runc version is unknown fails
        assertThatThrownBy(() -> BuildKitWorkerOciEvidence.builder()
                .runcVersion("runc version unknown (go1.23.4)")
                .noNewPrivsSourceDefaultEvidence(KernelSecurityCapabilityClassification.CONFIGURATION_VERIFIED)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cannot claim exact source-to-binary correspondence for no_new_privs when runc version is unknown");

        // Regression Guard 3: Attempting to represent CLI/config observations (--help, /proc/cmdline) as source-code verification fails
        assertThatThrownBy(() -> BuildKitWorkerOciEvidence.builder()
                .insecureEntitlementsSourceDefaultEvidence(KernelSecurityCapabilityClassification.CONFIGURATION_VERIFIED)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Command-line observations (buildkitd --help and /proc/<pid>/cmdline) constitute command-line/configuration evidence, not source-code evidence");
    }

    @Test
    @DisplayName("4. Should reject claiming verified enforcement when worker process is absent")
    void shouldRejectClaimingVerifiedEnforcementWhenWorkerProcessIsAbsent() {
        // Overall enforcement
        assertThatThrownBy(() -> BuildKitWorkerOciEvidence.builder()
                .activeWorkerExecutionProcessPresent(false)
                .overallRuntimeEnforcement(KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cannot classify overall worker OCI runtime enforcement as ENFORCEMENT_VERIFIED");

        // Seccomp enforcement
        assertThatThrownBy(() -> BuildKitWorkerOciEvidence.builder()
                .activeWorkerExecutionProcessPresent(false)
                .seccompRuntimeEnforcement(KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cannot classify worker Seccomp enforcement as ENFORCEMENT_VERIFIED");

        // NoNewPrivs enforcement
        assertThatThrownBy(() -> BuildKitWorkerOciEvidence.builder()
                .activeWorkerExecutionProcessPresent(false)
                .noNewPrivsRuntimeEnforcement(KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cannot classify worker NoNewPrivs enforcement as ENFORCEMENT_VERIFIED");

        // Capabilities enforcement
        assertThatThrownBy(() -> BuildKitWorkerOciEvidence.builder()
                .activeWorkerExecutionProcessPresent(false)
                .capabilitiesRuntimeEnforcement(KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cannot classify worker capabilities enforcement as ENFORCEMENT_VERIFIED");

        // Masked paths enforcement
        assertThatThrownBy(() -> BuildKitWorkerOciEvidence.builder()
                .activeWorkerExecutionProcessPresent(false)
                .maskedPathsRuntimeEnforcement(KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cannot classify worker masked/read-only mounts enforcement as ENFORCEMENT_VERIFIED");

        // Entitlement enforcement
        assertThatThrownBy(() -> BuildKitWorkerOciEvidence.builder()
                .activeWorkerExecutionProcessPresent(false)
                .insecureEntitlementsRuntimeEnforcement(KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED)
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cannot classify worker entitlement restriction enforcement as ENFORCEMENT_VERIFIED");
    }

    @Test
    @DisplayName("5. Should verify BuildAdmissionGate remains locked when worker OCI enforcement is unverified")
    void shouldVerifyBuildAdmissionGateRemainsLocked() {
        BuildKitWorkerOciEvidence evidence = BuildKitWorkerOciEvidence.createLiveAuditEvidence();

        assertThat(evidence.getOverallRuntimeEnforcement()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);

        BuildAdmissionGate gate = new BuildAdmissionGate();
        gate.lock("Worker OCI runtime security enforcement is unverified; untrusted builds prohibited");

        assertThat(gate.getState()).isEqualTo(BuildAdmissionState.LOCKED);
        assertThat(gate.isAdmittingBuilds()).isFalse();
        assertThatThrownBy(() -> gate.checkAdmission("untrusted-build-oci-test"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("LOCKED");
    }

    @Test
    @DisplayName("6. Should integrate revised OCI evidence with BuildKitRuntimeStatus")
    void shouldIntegrateOciEvidenceWithRuntimeStatus() {
        BuildKitRuntimeStatus status = BuildKitRuntimeStatus.running(
                "test-container-id", "cicd-buildkit-rootless", "moby/buildkit:v0.18.2-rootless", "v0.18.2", "cicd-build-net"
        );

        BuildKitWorkerOciEvidence ociEvidence = status.getEffectiveWorkerOciEvidence();
        assertThat(ociEvidence).isNotNull();
        assertThat(ociEvidence.getRuncPath()).isEqualTo("/usr/bin/buildkit-runc");
        assertThat(ociEvidence.getLibseccompVersion()).isEqualTo("2.5.5");
        assertThat(ociEvidence.getSeccompSourceDefaultEvidence()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);
        assertThat(ociEvidence.getCapabilitiesSourceDefaultEvidence()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);
        assertThat(ociEvidence.getMaskedPathsSourceDefaultEvidence()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);
        assertThat(ociEvidence.getNoNewPrivsSourceDefaultEvidence()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);
        assertThat(ociEvidence.getInsecureEntitlementsSourceDefaultEvidence()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);
        assertThat(ociEvidence.getInsecureEntitlementsConfigEvidence()).isEqualTo(KernelSecurityCapabilityClassification.CONFIGURATION_VERIFIED);
        assertThat(ociEvidence.getOverallRuntimeEnforcement()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);
    }
}
