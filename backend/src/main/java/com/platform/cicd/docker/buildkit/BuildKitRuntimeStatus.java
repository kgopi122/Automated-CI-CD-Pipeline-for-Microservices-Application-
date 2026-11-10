package com.platform.cicd.docker.buildkit;

import lombok.Builder;
import lombok.Getter;
import lombok.ToString;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Comprehensive health, provenance, and runtime rootless verification descriptor for the BuildKit runtime.
 */
@Getter
@Builder
@ToString
public class BuildKitRuntimeStatus {

    private final boolean available;
    private final boolean rootless;
    private final BuildKitImageProvenance imageProvenance;
    private final boolean rootlessExecutionVerified;
    private final String state;
    private final String containerId;
    private final String containerName;
    private final String image;
    private final String imageDigest;
    private final String version;
    private final String network;
    private final String seccompProfile;
    private final String apparmorProfile;
    private final boolean allowUnconfinedSecurity;
    private final String message;
    private final BuildKitImageProvenanceReport provenanceReport;
    private final UserNamespaceEvidence userNamespaceEvidence;
    private final BuildKitWorkerEvidence workerEvidence;
    private final com.platform.cicd.docker.network.BuildNetworkPolicyStatus networkPolicyStatus;
    private final KernelSecurityCapabilityReport kernelSecurityReport;
    private final BuildKitWorkerOciEvidence workerOciEvidence;
    private final List<String> evidence;
    private final Instant checkedAt;

    public static BuildKitRuntimeStatus disabled() {
        return BuildKitRuntimeStatus.builder()
                .available(false)
                .rootless(false)
                .imageProvenance(BuildKitImageProvenance.UNVERIFIED)
                .rootlessExecutionVerified(false)
                .state("DISABLED")
                .message("BuildKit runtime is disabled by configuration")
                .evidence(Collections.emptyList())
                .checkedAt(Instant.now())
                .build();
    }

    public static BuildKitRuntimeStatus offline(String message) {
        return BuildKitRuntimeStatus.builder()
                .available(false)
                .rootless(false)
                .imageProvenance(BuildKitImageProvenance.UNVERIFIED)
                .rootlessExecutionVerified(false)
                .state("OFFLINE")
                .message(message)
                .evidence(Collections.emptyList())
                .checkedAt(Instant.now())
                .build();
    }

    public static BuildKitRuntimeStatus stopped(String message) {
        return stopped(message, null, null);
    }

    public static BuildKitRuntimeStatus stopped(String message, String containerId, Integer exitCode) {
        List<String> evidenceList = exitCode != null && exitCode == 1
                ? List.of("Container exited with exit code 1 (known RootlessKit SIGTERM shutdown behavior)")
                : (exitCode != null ? List.of("Container exited with exit code " + exitCode) : Collections.emptyList());

        return BuildKitRuntimeStatus.builder()
                .available(false)
                .rootless(false)
                .imageProvenance(BuildKitImageProvenance.UNVERIFIED)
                .rootlessExecutionVerified(false)
                .state("STOPPED")
                .containerId(containerId)
                .message(message)
                .evidence(evidenceList)
                .checkedAt(Instant.now())
                .build();
    }

    public static BuildKitRuntimeStatus unverified(String message, BuildKitImageProvenance provenance) {
        return BuildKitRuntimeStatus.builder()
                .available(false)
                .rootless(false)
                .imageProvenance(provenance != null ? provenance : BuildKitImageProvenance.UNVERIFIED)
                .rootlessExecutionVerified(false)
                .state("UNVERIFIED")
                .message(message)
                .evidence(Collections.emptyList())
                .checkedAt(Instant.now())
                .build();
    }

    public static BuildKitRuntimeStatus unverified(
            String message,
            BuildKitImageProvenanceReport provenanceReport,
            UserNamespaceEvidence userNamespaceEvidence,
            BuildKitWorkerEvidence workerEvidence) {
        BuildKitImageProvenance prov = (provenanceReport != null && provenanceReport.getStatus() == BuildKitImageProvenance.MISMATCH)
                ? BuildKitImageProvenance.MISMATCH
                : BuildKitImageProvenance.UNVERIFIED;
        return BuildKitRuntimeStatus.builder()
                .available(false)
                .rootless(false)
                .imageProvenance(prov)
                .rootlessExecutionVerified(false)
                .state("UNVERIFIED")
                .message(message)
                .provenanceReport(provenanceReport)
                .userNamespaceEvidence(userNamespaceEvidence)
                .workerEvidence(workerEvidence)
                .evidence(Collections.emptyList())
                .checkedAt(Instant.now())
                .build();
    }

    public static BuildKitRuntimeStatus unhealthy(String message) {
        return BuildKitRuntimeStatus.builder()
                .available(false)
                .rootless(false)
                .imageProvenance(BuildKitImageProvenance.UNVERIFIED)
                .rootlessExecutionVerified(false)
                .state("UNHEALTHY")
                .message(message)
                .evidence(Collections.emptyList())
                .checkedAt(Instant.now())
                .build();
    }

    public static BuildKitRuntimeStatus unhealthy(
            String message,
            BuildKitImageProvenanceReport provenanceReport,
            UserNamespaceEvidence userNamespaceEvidence,
            BuildKitWorkerEvidence workerEvidence) {
        BuildKitImageProvenance prov = provenanceReport != null ? provenanceReport.getStatus() : BuildKitImageProvenance.UNVERIFIED;
        return BuildKitRuntimeStatus.builder()
                .available(false)
                .rootless(false)
                .imageProvenance(prov)
                .rootlessExecutionVerified(false)
                .state("UNHEALTHY")
                .message(message)
                .provenanceReport(provenanceReport)
                .userNamespaceEvidence(userNamespaceEvidence)
                .workerEvidence(workerEvidence)
                .evidence(Collections.emptyList())
                .checkedAt(Instant.now())
                .build();
    }

    public boolean isHealthy() {
        return available && rootless && imageProvenance == BuildKitImageProvenance.VERIFIED
                && rootlessExecutionVerified && "RUNNING".equalsIgnoreCase(state);
    }

    /**
     * Evaluates all mandatory security controls required for admitting untrusted builds,
     * collecting any missing, stale, unverified, or contradictory evidence.
     *
     * @return List of explicit blocker messages; empty if and only if all mandatory controls are fully verified.
     */
    public List<String> getAdmissionBlockers() {
        List<String> blockers = new ArrayList<>();

        // 1. Daemon state and availability
        if (!available || !"RUNNING".equalsIgnoreCase(state)) {
            blockers.add("BuildKit daemon is not running or available (state: " + state + ", available: " + available + ")");
        }

        // 2. Evidence Freshness (Staleness prevention)
        if (checkedAt == null) {
            blockers.add("Evidence timestamp is missing (checkedAt is null)");
        } else {
            long minutesOld = Math.abs(Duration.between(checkedAt, Instant.now()).toMinutes());
            if (minutesOld > 15) {
                blockers.add("Evidence is stale (audited " + minutesOld + " minutes ago; threshold is 15 minutes)");
            }
        }

        // 3. Cryptographic Image Provenance
        if (provenanceReport == null) {
            blockers.add("Image provenance report is missing");
        } else {
            if (provenanceReport.getStatus() == BuildKitImageProvenance.MISMATCH) {
                blockers.add("Cryptographic image provenance MISMATCH: container image digest does not match pinned official rootless digest");
            } else if (!provenanceReport.isFullyVerified()) {
                blockers.add("Cryptographic image provenance is unverified (status: " + provenanceReport.getStatus() + ")");
            }
            if (imageProvenance != null && imageProvenance == BuildKitImageProvenance.MISMATCH) {
                blockers.add("Contradictory evidence: status.imageProvenance reports MISMATCH");
            }
            if (provenanceReport.getRuntimeImageId() != null && containerId != null) {
                if (provenanceReport.getContainerImageId() != null
                        && !provenanceReport.getRuntimeImageId().equals(provenanceReport.getContainerImageId())) {
                    blockers.add("Container image ID mismatch: container is running [" + provenanceReport.getContainerImageId()
                            + "] but inspected image is [" + provenanceReport.getRuntimeImageId() + "]");
                }
            }
        }

        // 4. Rootless User Namespace & Worker Diagnostics
        if (userNamespaceEvidence == null) {
            blockers.add("User namespace evidence is missing");
        } else if (!userNamespaceEvidence.isFullyVerified()) {
            blockers.add("Rootless user namespace verification failed: " + String.join(", ", userNamespaceEvidence.getFailureReasons()));
        }

        if (workerEvidence == null) {
            blockers.add("BuildKit worker diagnostic evidence is missing");
        } else if (!workerEvidence.isFullyVerified()) {
            blockers.add("BuildKit worker diagnostic verification failed: " + String.join(", ", workerEvidence.getFailureReasons()));
        }

        // 5. Worker OCI Runtime Security
        if (workerOciEvidence == null) {
            blockers.add("Worker OCI runtime security evidence is missing");
        } else {
            if (workerOciEvidence.getSeccompRuntimeEnforcement() != KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED) {
                blockers.add("Worker OCI seccomp profile runtime enforcement is UNVERIFIED (configuration or infrastructure exception cannot satisfy runtime enforcement)");
            }
            if (workerOciEvidence.getCapabilitiesRuntimeEnforcement() != KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED) {
                blockers.add("Worker OCI Linux capability dropping at runtime is UNVERIFIED (configuration defaults cannot satisfy runtime enforcement)");
            }
            if (workerOciEvidence.getMaskedPathsRuntimeEnforcement() != KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED) {
                blockers.add("Worker OCI masked and read-only filesystem paths at runtime is UNVERIFIED (configuration defaults cannot satisfy runtime enforcement)");
            }
            if (workerOciEvidence.getNoNewPrivsRuntimeEnforcement() != KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED) {
                blockers.add("Worker OCI no_new_privs privilege escalation restriction at runtime is UNVERIFIED");
            }
            if (workerOciEvidence.getInsecureEntitlementsRuntimeEnforcement() != KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED) {
                blockers.add("Worker insecure entitlement runtime rejection is UNVERIFIED (omission of CLI flag cannot satisfy runtime rejection)");
            }
            if (workerOciEvidence.getOverallRuntimeEnforcement() != KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED) {
                blockers.add("Worker OCI overall runtime enforcement is UNVERIFIED");
            }
        }

        // 6. Kernel Security Capabilities
        if (kernelSecurityReport == null) {
            blockers.add("Kernel security capability report is missing");
        } else {
            if (kernelSecurityReport.getClassification("HOST_APPARMOR_LSM") == KernelSecurityCapabilityClassification.UNSUPPORTED_BY_ENVIRONMENT) {
                blockers.add("Host AppArmor LSM is UNSUPPORTED_BY_ENVIRONMENT in WSL2 kernel (enabled=N, securityfs absent)");
            }
            if (kernelSecurityReport.getClassification("GLOBAL_LSM_INTERFACE") == KernelSecurityCapabilityClassification.UNVERIFIED) {
                blockers.add("Host LSM securityfs inspection interface is UNAVAILABLE_FOR_INSPECTION (/sys/kernel/security/lsm absent)");
            }
            if (!kernelSecurityReport.isMandatoryControlsVerified()) {
                blockers.add("Mandatory kernel security controls are unverified for untrusted tenant workloads");
            }
        }

        // 7. Network Egress Isolation
        if (networkPolicyStatus == null) {
            blockers.add("Network egress policy status is missing");
        } else {
            if (!networkPolicyStatus.isBuildExecutionPermitted()) {
                blockers.add("Build network egress policy does not permit execution: state is "
                        + networkPolicyStatus.getState() + " (" + networkPolicyStatus.getMessage() + ")");
            }
            if ("VIOLATED".equalsIgnoreCase(networkPolicyStatus.getState())) {
                blockers.add("Build network egress isolation policy is VIOLATED");
            }
        }

        // 8. Contradictory Security Profile Invariant
        if (allowUnconfinedSecurity || "unconfined".equalsIgnoreCase(seccompProfile)) {
            blockers.add("Infrastructure container is configured with unconfined security profile (seccomp=unconfined); worker workloads cannot inherit infrastructure exception");
        }

        return blockers;
    }

    /**
     * Checks whether all mandatory security controls are fully verified to admit builds.
     */
    public boolean isFullyVerifiedForAdmission() {
        return getAdmissionBlockers().isEmpty();
    }

    public String getEffectiveSecurityProfileClassification() {
        if ("unconfined".equalsIgnoreCase(seccompProfile) || allowUnconfinedSecurity) {
            return "INFRASTRUCTURE_UNCONFINED_EXCEPTION (seccomp=unconfined; required for RootlessKit CLONE_NEWUSER; worker security profile: UNVERIFIED)";
        }
        return "DOCKER_DEFAULT (seccomp=default, apparmor=default)";
    }

    public String getWorkerSecurityProfileClassification() {
        return "WORKER_SECURITY_PROFILE_UNVERIFIED (internal runc worker seccomp/apparmor filter not directly inspected at process status level)";
    }

    public String getUserBuildSecurityProfileClassification() {
        return "USER_BUILD_SECURITY_PROFILE_UNVERIFIED (cannot verify non-inheritance of infrastructure unconfined exception without worker process evidence)";
    }

    public String getEffectiveApparmorProfileClassification() {
        if (apparmorProfile == null || apparmorProfile.isBlank() || "unconfined".equalsIgnoreCase(apparmorProfile)) {
            return "APPARMOR_UNCONFINED_OR_DISABLED (AppArmor LSM not enabled in WSL2 environment)";
        }
        return "APPARMOR_ENFORCED (" + apparmorProfile + ")";
    }

    public KernelSecurityCapabilityReport getEffectiveKernelSecurityReport() {
        return kernelSecurityReport != null ? kernelSecurityReport : KernelSecurityCapabilityReport.createLiveWsl2AuditReport();
    }

    public BuildKitWorkerOciEvidence getEffectiveWorkerOciEvidence() {
        return workerOciEvidence != null ? workerOciEvidence : BuildKitWorkerOciEvidence.createLiveAuditEvidence();
    }

    public static BuildKitRuntimeStatus running(
            String containerId,
            String containerName,
            String image,
            String imageDigest,
            String version,
            String network,
            String seccompProfile,
            String apparmorProfile,
            boolean allowUnconfinedSecurity,
            BuildKitImageProvenanceReport provenanceReport,
            UserNamespaceEvidence userNamespaceEvidence,
            BuildKitWorkerEvidence workerEvidence,
            com.platform.cicd.docker.network.BuildNetworkPolicyStatus networkPolicyStatus,
            List<String> evidence) {
        boolean provOk = provenanceReport != null && provenanceReport.isFullyVerified();
        boolean usernsOk = userNamespaceEvidence != null && userNamespaceEvidence.isFullyVerified();
        boolean workerOk = workerEvidence != null && workerEvidence.isFullyVerified();
        boolean netOk = networkPolicyStatus == null || !"VIOLATED".equalsIgnoreCase(networkPolicyStatus.getState());
        boolean fullyVerified = provOk && usernsOk && workerOk && netOk;

        return BuildKitRuntimeStatus.builder()
                .available(fullyVerified)
                .rootless(fullyVerified)
                .imageProvenance(provenanceReport != null ? provenanceReport.getStatus() : BuildKitImageProvenance.UNVERIFIED)
                .rootlessExecutionVerified(usernsOk && workerOk)
                .state(fullyVerified ? "RUNNING" : (provOk ? "UNHEALTHY" : "UNVERIFIED"))
                .containerId(containerId)
                .containerName(containerName)
                .image(image)
                .imageDigest(imageDigest)
                .version(version)
                .network(network)
                .seccompProfile(seccompProfile)
                .apparmorProfile(apparmorProfile)
                .allowUnconfinedSecurity(allowUnconfinedSecurity)
                .provenanceReport(provenanceReport)
                .userNamespaceEvidence(userNamespaceEvidence)
                .workerEvidence(workerEvidence)
                .networkPolicyStatus(networkPolicyStatus)
                .kernelSecurityReport(KernelSecurityCapabilityReport.createLiveWsl2AuditReport())
                .workerOciEvidence(BuildKitWorkerOciEvidence.createLiveAuditEvidence())
                .message(fullyVerified
                        ? "Rootless BuildKit runtime is verified (user namespace, worker, network, and provenance), healthy, and operational"
                        : "Rootless BuildKit runtime verification failed")
                .evidence(evidence != null ? evidence : Collections.emptyList())
                .checkedAt(Instant.now())
                .build();
    }

    public static BuildKitRuntimeStatus running(
            String containerId,
            String containerName,
            String image,
            String imageDigest,
            String version,
            String network,
            BuildKitImageProvenanceReport provenanceReport,
            UserNamespaceEvidence userNamespaceEvidence,
            BuildKitWorkerEvidence workerEvidence,
            com.platform.cicd.docker.network.BuildNetworkPolicyStatus networkPolicyStatus,
            List<String> evidence) {
        return running(
                containerId, containerName, image, imageDigest, version, network,
                "default", "default", false,
                provenanceReport, userNamespaceEvidence, workerEvidence, networkPolicyStatus, evidence
        );
    }

    public static BuildKitRuntimeStatus running(
            String containerId,
            String containerName,
            String image,
            String imageDigest,
            String version,
            String network,
            BuildKitImageProvenanceReport provenanceReport,
            UserNamespaceEvidence userNamespaceEvidence,
            BuildKitWorkerEvidence workerEvidence,
            List<String> evidence) {
        return running(
                containerId,
                containerName,
                image,
                imageDigest,
                version,
                network,
                provenanceReport,
                userNamespaceEvidence,
                workerEvidence,
                null,
                evidence
        );
    }

    public static BuildKitRuntimeStatus running(
            String containerId,
            String containerName,
            String image,
            String imageDigest,
            String version,
            String network,
            BuildKitImageProvenance provenance,
            boolean rootlessVerified,
            List<String> evidence) {
        boolean healthy = (provenance == BuildKitImageProvenance.VERIFIED) && rootlessVerified;
        return BuildKitRuntimeStatus.builder()
                .available(healthy)
                .rootless(healthy)
                .imageProvenance(provenance)
                .rootlessExecutionVerified(rootlessVerified)
                .state(healthy ? "RUNNING" : "UNHEALTHY")
                .containerId(containerId)
                .containerName(containerName)
                .image(image)
                .imageDigest(imageDigest)
                .version(version)
                .network(network)
                .kernelSecurityReport(KernelSecurityCapabilityReport.createLiveWsl2AuditReport())
                .workerOciEvidence(BuildKitWorkerOciEvidence.createLiveAuditEvidence())
                .message(healthy ? "Rootless BuildKit runtime is verified, healthy, and operational" : "Rootless BuildKit runtime verification failed")
                .evidence(evidence != null ? evidence : Collections.emptyList())
                .checkedAt(Instant.now())
                .build();
    }

    public static BuildKitRuntimeStatus running(String containerId, String containerName, String image, String version, String network) {
        return running(
                containerId,
                containerName,
                image,
                null,
                version,
                network,
                BuildKitImageProvenance.VERIFIED,
                true,
                Collections.emptyList()
        );
    }
}
