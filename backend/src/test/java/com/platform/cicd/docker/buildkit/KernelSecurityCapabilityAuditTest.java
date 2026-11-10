package com.platform.cicd.docker.buildkit;

import com.platform.cicd.docker.resource.BuildAdmissionGate;
import com.platform.cicd.docker.resource.BuildAdmissionState;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Step 10.7.1.4.9 Verification Tests:
 * WSL2 Kernel Security Capabilities, BuildKit Worker Security Configuration,
 * Evidence Classification, and Fail-Closed Admission.
 */
class KernelSecurityCapabilityAuditTest {

    @Test
    @DisplayName("1. Should classify missing kernel security capability evidence as UNVERIFIED")
    void shouldDetectMissingKernelSecurityCapabilityEvidence() {
        KernelSecurityCapabilityReport report = KernelSecurityCapabilityReport.builder()
                .entries(List.of())
                .mandatoryControlsVerified(false)
                .summary("Empty report")
                .build();

        // Querying non-existent capability returns UNVERIFIED
        KernelSecurityCapabilityClassification classification = report.getClassification("NON_EXISTENT_SECURITY_MODULE");
        assertThat(classification).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);
        assertThat(report.findEntry("NON_EXISTENT_SECURITY_MODULE")).isEmpty();
    }

    @Test
    @DisplayName("2. Should accurately classify global LSM as UNVERIFIED when securityfs interface is unavailable")
    void shouldClassifyGlobalLsmAsUnverifiedWhenSecurityfsInterfaceIsUnavailable() {
        KernelSecurityCapabilityReport liveReport = KernelSecurityCapabilityReport.createLiveWsl2AuditReport();

        // Querying global LSM via canonical key or documentation alias
        KernelSecurityCapabilityEntry globalLsm = liveReport.findEntry("GLOBAL_LSM_INTERFACE").orElseThrow();
        assertThat(globalLsm.getClassification()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);
        assertThat(globalLsm.getClassification()).isNotEqualTo(KernelSecurityCapabilityClassification.UNSUPPORTED_BY_ENVIRONMENT);
        assertThat(globalLsm.getEvidenceSource()).contains("/sys/kernel/security/lsm: absent");
        assertThat(globalLsm.getDetails()).contains("securityfs inspection interface is unavailable");
        assertThat(globalLsm.getDetails()).contains("does not prove all LSMs are unsupported");

        // Alias resolution
        KernelSecurityCapabilityEntry aliasEntry = liveReport.findEntry("WSL2_LSM_CONFIG").orElseThrow();
        assertThat(aliasEntry.getClassification()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);
    }

    @Test
    @DisplayName("3. Should accurately distinguish AppArmor verified absence of enforcement versus enabled")
    void shouldAccuratelyDistinguishAppArmorUnavailableVersusEnabled() {
        KernelSecurityCapabilityReport liveReport = KernelSecurityCapabilityReport.createLiveWsl2AuditReport();

        // In WSL2, AppArmor is compiled into kernel (CONFIG_SECURITY_APPARMOR=y) but confirmed disabled
        // at runtime via /sys/module/apparmor/parameters/enabled: N and /sys/kernel/security/apparmor: absent
        // -> affirmative evidence of verified absence of enforcement = UNSUPPORTED_BY_ENVIRONMENT
        KernelSecurityCapabilityEntry hostAppArmor = liveReport.findEntry("HOST_APPARMOR_LSM").orElseThrow();
        assertThat(hostAppArmor.getClassification()).isEqualTo(KernelSecurityCapabilityClassification.UNSUPPORTED_BY_ENVIRONMENT);
        assertThat(hostAppArmor.getEvidenceSource()).contains("CONFIG_SECURITY_APPARMOR=y");
        assertThat(hostAppArmor.getEvidenceSource()).contains("/sys/module/apparmor/parameters/enabled: N");
        assertThat(hostAppArmor.getEvidenceSource()).contains("/sys/kernel/security/apparmor: absent");
        assertThat(hostAppArmor.getDetails()).contains("verified absence of enforcement");

        KernelSecurityCapabilityEntry workerAppArmor = liveReport.findEntry("WORKER_APPARMOR_ENFORCEMENT").orElseThrow();
        assertThat(workerAppArmor.getClassification()).isEqualTo(KernelSecurityCapabilityClassification.UNSUPPORTED_BY_ENVIRONMENT);
        assertThat(workerAppArmor.getDetails()).contains("cannot load or enforce AppArmor profiles");

        // Hypothetical environment with AppArmor enabled
        KernelSecurityCapabilityEntry enabledEntry = KernelSecurityCapabilityEntry.builder()
                .capability("HOST_APPARMOR_LSM")
                .classification(KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED)
                .evidenceSource("/sys/module/apparmor/parameters/enabled: Y")
                .details("AppArmor active and enforcing")
                .build();
        assertThat(enabledEntry.getClassification()).isEqualTo(KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED);
    }

    @Test
    @DisplayName("4. Should prevent inferring all LSMs unsupported solely from missing securityfs file")
    void shouldPreventInferringAllLsmsUnsupportedSolelyFromMissingSecurityfsFile() {
        // Attempting to claim all LSMs are UNSUPPORTED_BY_ENVIRONMENT solely from missing /sys/kernel/security/lsm
        // violates the rule that missing inspection evidence != verified absence of enforcement
        assertThatThrownBy(() -> KernelSecurityCapabilityEntry.builder()
                .capability("GLOBAL_LSM_INTERFACE")
                .classification(KernelSecurityCapabilityClassification.UNSUPPORTED_BY_ENVIRONMENT)
                .evidenceSource("/sys/kernel/security/lsm absent")
                .details("Claiming all LSMs unsupported")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cannot classify global LSM as UNSUPPORTED_BY_ENVIRONMENT solely from missing /sys/kernel/security/lsm");

        // Same regression protection under documentation key WSL2_LSM_CONFIG
        assertThatThrownBy(() -> KernelSecurityCapabilityEntry.builder()
                .capability("WSL2_LSM_CONFIG")
                .classification(KernelSecurityCapabilityClassification.UNSUPPORTED_BY_ENVIRONMENT)
                .evidenceSource("/sys/kernel/security/lsm does not exist")
                .details("Claiming all LSMs unsupported")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("absence of securityfs node indicates inspection interface is unavailable (UNVERIFIED)");

        // Attempting to claim worker runtime enforcement without direct process inspection also fails
        assertThatThrownBy(() -> KernelSecurityCapabilityEntry.builder()
                .capability("WORKER_RUNTIME_SECCOMP_ENFORCEMENT")
                .classification(KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED)
                .evidenceSource("Static container inspect")
                .details("Unproven worker claim")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Cannot classify worker runtime seccomp enforcement as ENFORCEMENT_VERIFIED");
    }

    @Test
    @DisplayName("5. Should distinguish kernel Seccomp availability from unverified worker runtime enforcement")
    void shouldDistinguishSeccompAvailableFromWorkerEnforcementUnverified() {
        KernelSecurityCapabilityReport liveReport = KernelSecurityCapabilityReport.createLiveWsl2AuditReport();

        // Host kernel has CONFIG_SECCOMP=y, but infrastructure container is unconfined -> CAPABILITY_AVAILABLE_NOT_ENFORCED
        KernelSecurityCapabilityEntry hostSeccomp = liveReport.findEntry("HOST_SECCOMP_SUPPORT").orElseThrow();
        assertThat(hostSeccomp.getClassification()).isEqualTo(KernelSecurityCapabilityClassification.CAPABILITY_AVAILABLE_NOT_ENFORCED);
        assertThat(hostSeccomp.getDetails()).contains("seccomp=unconfined");

        // Worker runc OCI executor has seccomp capability -> CAPABILITY_AVAILABLE_NOT_ENFORCED
        KernelSecurityCapabilityEntry workerCap = liveReport.findEntry("WORKER_SECCOMP_CAPABILITY").orElseThrow();
        assertThat(workerCap.getClassification()).isEqualTo(KernelSecurityCapabilityClassification.CAPABILITY_AVAILABLE_NOT_ENFORCED);

        // Worker runtime process enforcement is UNVERIFIED without executing a build
        KernelSecurityCapabilityEntry workerRuntime = liveReport.findEntry("WORKER_RUNTIME_SECCOMP_ENFORCEMENT").orElseThrow();
        assertThat(workerRuntime.getClassification()).isEqualTo(KernelSecurityCapabilityClassification.UNVERIFIED);
        assertThat(workerRuntime.getEvidenceSource()).contains("not inspected without active build execution");
    }

    @Test
    @DisplayName("6. Should classify worker security configuration as unverified when diagnostic is unavailable")
    void shouldHandleWorkerSecurityConfigurationUnavailable() {
        BuildKitWorkerEvidence missingEvidence = BuildKitWorkerEvidence.unverified("Worker diagnostic socket unready");

        assertThat(missingEvidence.isFullyVerified()).isFalse();
        assertThat(missingEvidence.getWorkerId()).isNull();
        assertThat(missingEvidence.getExecutor()).isNull();
    }

    @Test
    @DisplayName("7. Should reject incorrect claims of worker-level enforcement when running with unconfined infrastructure")
    void shouldRejectIncorrectClaimsOfWorkerLevelEnforcement() {
        BuildKitRuntimeStatus status = BuildKitRuntimeStatus.builder()
                .seccompProfile("unconfined")
                .allowUnconfinedSecurity(true)
                .build();

        // Must explicitly report UNVERIFIED for worker and user build security profiles
        assertThat(status.getWorkerSecurityProfileClassification())
                .isEqualTo("WORKER_SECURITY_PROFILE_UNVERIFIED (internal runc worker seccomp/apparmor filter not directly inspected at process status level)");

        assertThat(status.getUserBuildSecurityProfileClassification())
                .isEqualTo("USER_BUILD_SECURITY_PROFILE_UNVERIFIED (cannot verify non-inheritance of infrastructure unconfined exception without worker process evidence)");
    }

    @Test
    @DisplayName("8. Should enforce fail-closed admission when mandatory security controls are unverified")
    void shouldEnforceFailClosedAdmissionWhenMandatoryControlsAreUnverified() {
        KernelSecurityCapabilityReport auditReport = KernelSecurityCapabilityReport.createLiveWsl2AuditReport();

        // Mandatory controls are not verified without executing builds
        assertThat(auditReport.isMandatoryControlsVerified()).isFalse();

        // The admission gate must lock fail-closed when mandatory controls are unverified
        BuildAdmissionGate gate = new BuildAdmissionGate();
        gate.lock("BuildKit worker runtime security enforcement is unverified; untrusted builds are prohibited");

        assertThat(gate.getState()).isEqualTo(BuildAdmissionState.LOCKED);
        assertThat(gate.isAdmittingBuilds()).isFalse();
        assertThatThrownBy(() -> gate.checkAdmission("untrusted-user-build-1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("LOCKED")
                .hasMessageContaining("untrusted builds are prohibited");
    }
}

