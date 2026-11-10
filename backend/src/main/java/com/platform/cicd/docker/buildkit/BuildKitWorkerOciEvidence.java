package com.platform.cicd.docker.buildkit;

import lombok.Builder;
import lombok.Getter;
import lombok.ToString;

import java.util.Collections;
import java.util.List;

/**
 * Audit evidence for BuildKit's OCI/runc worker runtime security configuration.
 *
 * <p>Strict Evidence Hierarchy:
 * 1. Source-code or compiled-default evidence: Must be established by matching source-to-binary
 *    correspondence. Generic OCI specs, libseccomp linkage, or generic runc implementations do NOT prove defaults.
 * 2. Effective configuration evidence: On-disk files (/etc/buildkit/buildkitd.toml, config.json) or inspected daemon flags.
 * 3. Live runtime enforcement evidence: Direct process inspection (/proc/<worker-pid>/status, mountinfo).
 *    In the absence of an active worker execution process, runtime enforcement is strictly UNVERIFIED.
 */
@Getter
@ToString
public class BuildKitWorkerOciEvidence {

    private final String runcPath;
    private final String runcVersion;
    private final String ociSpecVersion;
    private final String libseccompVersion;
    private final String configurationOrigin;
    private final String workerProcessMode;
    private final String workerExecutor;
    private final String workerSnapshotter;
    private final boolean activeWorkerExecutionProcessPresent;

    // Three-tier audit classification for the 5 audited security claims:
    // 1. Default seccomp profile generation
    private final KernelSecurityCapabilityClassification seccompSourceDefaultEvidence;
    private final KernelSecurityCapabilityClassification seccompConfigEvidence;
    private final KernelSecurityCapabilityClassification seccompRuntimeEnforcement;

    // 2. Default Linux capability dropping
    private final KernelSecurityCapabilityClassification capabilitiesSourceDefaultEvidence;
    private final KernelSecurityCapabilityClassification capabilitiesConfigEvidence;
    private final KernelSecurityCapabilityClassification capabilitiesRuntimeEnforcement;

    // 3. Masked and read-only OCI paths
    private final KernelSecurityCapabilityClassification maskedPathsSourceDefaultEvidence;
    private final KernelSecurityCapabilityClassification maskedPathsConfigEvidence;
    private final KernelSecurityCapabilityClassification maskedPathsRuntimeEnforcement;

    // 4. no_new_privs in sandbox mode
    private final KernelSecurityCapabilityClassification noNewPrivsSourceDefaultEvidence;
    private final KernelSecurityCapabilityClassification noNewPrivsConfigEvidence;
    private final KernelSecurityCapabilityClassification noNewPrivsRuntimeEnforcement;

    // 5. security.insecure entitlement defaults
    private final KernelSecurityCapabilityClassification insecureEntitlementsSourceDefaultEvidence;
    private final KernelSecurityCapabilityClassification insecureEntitlementsConfigEvidence;
    private final KernelSecurityCapabilityClassification insecureEntitlementsRuntimeEnforcement;

    // AppArmor environment status
    private final KernelSecurityCapabilityClassification apparmorRuntimeEnforcement;

    // Overall runtime enforcement
    private final KernelSecurityCapabilityClassification overallRuntimeEnforcement;

    private final List<String> details;

    @Builder
    public BuildKitWorkerOciEvidence(
            String runcPath,
            String runcVersion,
            String ociSpecVersion,
            String libseccompVersion,
            String configurationOrigin,
            String workerProcessMode,
            String workerExecutor,
            String workerSnapshotter,
            boolean activeWorkerExecutionProcessPresent,
            KernelSecurityCapabilityClassification seccompSourceDefaultEvidence,
            KernelSecurityCapabilityClassification seccompConfigEvidence,
            KernelSecurityCapabilityClassification seccompRuntimeEnforcement,
            KernelSecurityCapabilityClassification capabilitiesSourceDefaultEvidence,
            KernelSecurityCapabilityClassification capabilitiesConfigEvidence,
            KernelSecurityCapabilityClassification capabilitiesRuntimeEnforcement,
            KernelSecurityCapabilityClassification maskedPathsSourceDefaultEvidence,
            KernelSecurityCapabilityClassification maskedPathsConfigEvidence,
            KernelSecurityCapabilityClassification maskedPathsRuntimeEnforcement,
            KernelSecurityCapabilityClassification noNewPrivsSourceDefaultEvidence,
            KernelSecurityCapabilityClassification noNewPrivsConfigEvidence,
            KernelSecurityCapabilityClassification noNewPrivsRuntimeEnforcement,
            KernelSecurityCapabilityClassification insecureEntitlementsSourceDefaultEvidence,
            KernelSecurityCapabilityClassification insecureEntitlementsConfigEvidence,
            KernelSecurityCapabilityClassification insecureEntitlementsRuntimeEnforcement,
            KernelSecurityCapabilityClassification apparmorRuntimeEnforcement,
            KernelSecurityCapabilityClassification overallRuntimeEnforcement,
            List<String> details) {

        // Regression Guard 1: Prevent source-level defaults or generic spec inferences from being claimed as verified enforcement
        if (!activeWorkerExecutionProcessPresent) {
            if (overallRuntimeEnforcement == KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED) {
                throw new IllegalArgumentException(
                        "Cannot classify overall worker OCI runtime enforcement as ENFORCEMENT_VERIFIED when no active worker execution process is present; must be UNVERIFIED");
            }
            if (seccompRuntimeEnforcement == KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED) {
                throw new IllegalArgumentException(
                        "Cannot classify worker Seccomp enforcement as ENFORCEMENT_VERIFIED without an active worker execution process");
            }
            if (noNewPrivsRuntimeEnforcement == KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED) {
                throw new IllegalArgumentException(
                        "Cannot classify worker NoNewPrivs enforcement as ENFORCEMENT_VERIFIED without an active worker execution process");
            }
            if (capabilitiesRuntimeEnforcement == KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED) {
                throw new IllegalArgumentException(
                        "Cannot classify worker capabilities enforcement as ENFORCEMENT_VERIFIED without an active worker execution process");
            }
            if (maskedPathsRuntimeEnforcement == KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED) {
                throw new IllegalArgumentException(
                        "Cannot classify worker masked/read-only mounts enforcement as ENFORCEMENT_VERIFIED without an active worker execution process");
            }
            if (insecureEntitlementsRuntimeEnforcement == KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED) {
                throw new IllegalArgumentException(
                        "Cannot classify worker entitlement restriction enforcement as ENFORCEMENT_VERIFIED without an active worker execution process");
            }
        }

        // Regression Guard 2: Prevent claiming exact source-to-binary correspondence when runc version is unknown
        if (runcVersion != null && runcVersion.contains("version unknown")) {
            if (seccompSourceDefaultEvidence == KernelSecurityCapabilityClassification.CONFIGURATION_VERIFIED
                    || seccompSourceDefaultEvidence == KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED) {
                throw new IllegalArgumentException(
                        "Cannot claim exact source-to-binary correspondence for seccomp default generation when runc version is unknown; must be UNVERIFIED");
            }
            if (capabilitiesSourceDefaultEvidence == KernelSecurityCapabilityClassification.CONFIGURATION_VERIFIED
                    || capabilitiesSourceDefaultEvidence == KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED) {
                throw new IllegalArgumentException(
                        "Cannot claim exact source-to-binary correspondence for capability dropping when runc version is unknown; must be UNVERIFIED");
            }
            if (maskedPathsSourceDefaultEvidence == KernelSecurityCapabilityClassification.CONFIGURATION_VERIFIED
                    || maskedPathsSourceDefaultEvidence == KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED) {
                throw new IllegalArgumentException(
                        "Cannot claim exact source-to-binary correspondence for masked/read-only paths when runc version is unknown; must be UNVERIFIED");
            }
            if (noNewPrivsSourceDefaultEvidence == KernelSecurityCapabilityClassification.CONFIGURATION_VERIFIED
                    || noNewPrivsSourceDefaultEvidence == KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED) {
                throw new IllegalArgumentException(
                        "Cannot claim exact source-to-binary correspondence for no_new_privs when runc version is unknown; must be UNVERIFIED");
            }
        }

        // Regression Guard 3: Prevent command-line observations (--help, /proc/cmdline) from being represented as source-code verification
        if (insecureEntitlementsSourceDefaultEvidence == KernelSecurityCapabilityClassification.CONFIGURATION_VERIFIED
                || insecureEntitlementsSourceDefaultEvidence == KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED) {
            throw new IllegalArgumentException(
                    "Command-line observations (buildkitd --help and /proc/<pid>/cmdline) constitute command-line/configuration evidence, " +
                    "not source-code evidence; source default evidence must be UNVERIFIED without matching source-tree verification");
        }

        this.runcPath = runcPath;
        this.runcVersion = runcVersion;
        this.ociSpecVersion = ociSpecVersion;
        this.libseccompVersion = libseccompVersion;
        this.configurationOrigin = configurationOrigin;
        this.workerProcessMode = workerProcessMode;
        this.workerExecutor = workerExecutor;
        this.workerSnapshotter = workerSnapshotter;
        this.activeWorkerExecutionProcessPresent = activeWorkerExecutionProcessPresent;

        this.seccompSourceDefaultEvidence = seccompSourceDefaultEvidence != null ? seccompSourceDefaultEvidence : KernelSecurityCapabilityClassification.UNVERIFIED;
        this.seccompConfigEvidence = seccompConfigEvidence != null ? seccompConfigEvidence : KernelSecurityCapabilityClassification.UNVERIFIED;
        this.seccompRuntimeEnforcement = seccompRuntimeEnforcement != null ? seccompRuntimeEnforcement : KernelSecurityCapabilityClassification.UNVERIFIED;

        this.capabilitiesSourceDefaultEvidence = capabilitiesSourceDefaultEvidence != null ? capabilitiesSourceDefaultEvidence : KernelSecurityCapabilityClassification.UNVERIFIED;
        this.capabilitiesConfigEvidence = capabilitiesConfigEvidence != null ? capabilitiesConfigEvidence : KernelSecurityCapabilityClassification.UNVERIFIED;
        this.capabilitiesRuntimeEnforcement = capabilitiesRuntimeEnforcement != null ? capabilitiesRuntimeEnforcement : KernelSecurityCapabilityClassification.UNVERIFIED;

        this.maskedPathsSourceDefaultEvidence = maskedPathsSourceDefaultEvidence != null ? maskedPathsSourceDefaultEvidence : KernelSecurityCapabilityClassification.UNVERIFIED;
        this.maskedPathsConfigEvidence = maskedPathsConfigEvidence != null ? maskedPathsConfigEvidence : KernelSecurityCapabilityClassification.UNVERIFIED;
        this.maskedPathsRuntimeEnforcement = maskedPathsRuntimeEnforcement != null ? maskedPathsRuntimeEnforcement : KernelSecurityCapabilityClassification.UNVERIFIED;

        this.noNewPrivsSourceDefaultEvidence = noNewPrivsSourceDefaultEvidence != null ? noNewPrivsSourceDefaultEvidence : KernelSecurityCapabilityClassification.UNVERIFIED;
        this.noNewPrivsConfigEvidence = noNewPrivsConfigEvidence != null ? noNewPrivsConfigEvidence : KernelSecurityCapabilityClassification.UNVERIFIED;
        this.noNewPrivsRuntimeEnforcement = noNewPrivsRuntimeEnforcement != null ? noNewPrivsRuntimeEnforcement : KernelSecurityCapabilityClassification.UNVERIFIED;

        this.insecureEntitlementsSourceDefaultEvidence = insecureEntitlementsSourceDefaultEvidence != null ? insecureEntitlementsSourceDefaultEvidence : KernelSecurityCapabilityClassification.UNVERIFIED;
        this.insecureEntitlementsConfigEvidence = insecureEntitlementsConfigEvidence != null ? insecureEntitlementsConfigEvidence : KernelSecurityCapabilityClassification.CONFIGURATION_VERIFIED;
        this.insecureEntitlementsRuntimeEnforcement = insecureEntitlementsRuntimeEnforcement != null ? insecureEntitlementsRuntimeEnforcement : KernelSecurityCapabilityClassification.UNVERIFIED;

        this.apparmorRuntimeEnforcement = apparmorRuntimeEnforcement != null ? apparmorRuntimeEnforcement : KernelSecurityCapabilityClassification.UNSUPPORTED_BY_ENVIRONMENT;
        this.overallRuntimeEnforcement = overallRuntimeEnforcement != null ? overallRuntimeEnforcement : KernelSecurityCapabilityClassification.UNVERIFIED;
        this.details = details != null ? details : Collections.emptyList();
    }

    /**
     * Checks whether all mandatory worker OCI runtime enforcement controls are verified.
     * Enforces the invariant: configuration-only observations cannot satisfy runtime enforcement.
     *
     * @return true only if an active worker execution process was directly inspected and
     *         verified to enforce seccomp, capability dropping, masked paths, no_new_privs,
     *         and insecure entitlement rejection.
     */
    public boolean isFullyVerified() {
        return activeWorkerExecutionProcessPresent
                && overallRuntimeEnforcement == KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED
                && seccompRuntimeEnforcement == KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED
                && capabilitiesRuntimeEnforcement == KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED
                && maskedPathsRuntimeEnforcement == KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED
                && noNewPrivsRuntimeEnforcement == KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED
                && insecureEntitlementsRuntimeEnforcement == KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED;
    }

    /**
     * Builds the live OCI worker runtime evidence reflecting the inspected BuildKit v0.18.2 environment,
     * classifying unsupported source-to-binary claims strictly as UNVERIFIED.
     */
    public static BuildKitWorkerOciEvidence createLiveAuditEvidence() {
        return BuildKitWorkerOciEvidence.builder()
                .runcPath("/usr/bin/buildkit-runc")
                .runcVersion("runc version unknown (go1.23.4)")
                .ociSpecVersion("1.2.0")
                .libseccompVersion("2.5.5")
                .configurationOrigin("COMPILED_IN_DEFAULTS_UNVERIFIED (no /etc/buildkit/buildkitd.toml on disk; matching source tree absent)")
                .workerProcessMode("sandbox")
                .workerExecutor("oci")
                .workerSnapshotter("overlayfs")
                .activeWorkerExecutionProcessPresent(false)

                // 1. Default seccomp profile generation
                .seccompSourceDefaultEvidence(KernelSecurityCapabilityClassification.UNVERIFIED)
                .seccompConfigEvidence(KernelSecurityCapabilityClassification.UNVERIFIED)
                .seccompRuntimeEnforcement(KernelSecurityCapabilityClassification.UNVERIFIED)

                // 2. Default Linux capability dropping
                .capabilitiesSourceDefaultEvidence(KernelSecurityCapabilityClassification.UNVERIFIED)
                .capabilitiesConfigEvidence(KernelSecurityCapabilityClassification.UNVERIFIED)
                .capabilitiesRuntimeEnforcement(KernelSecurityCapabilityClassification.UNVERIFIED)

                // 3. Masked and read-only OCI paths
                .maskedPathsSourceDefaultEvidence(KernelSecurityCapabilityClassification.UNVERIFIED)
                .maskedPathsConfigEvidence(KernelSecurityCapabilityClassification.UNVERIFIED)
                .maskedPathsRuntimeEnforcement(KernelSecurityCapabilityClassification.UNVERIFIED)

                // 4. no_new_privs in sandbox mode
                .noNewPrivsSourceDefaultEvidence(KernelSecurityCapabilityClassification.UNVERIFIED)
                .noNewPrivsConfigEvidence(KernelSecurityCapabilityClassification.UNVERIFIED)
                .noNewPrivsRuntimeEnforcement(KernelSecurityCapabilityClassification.UNVERIFIED)

                // 5. security.insecure entitlement defaults
                // --help and /proc/cmdline are command-line/configuration evidence (not source evidence)
                // Runtime rejection remains UNVERIFIED without testing solve workloads
                .insecureEntitlementsSourceDefaultEvidence(KernelSecurityCapabilityClassification.UNVERIFIED)
                .insecureEntitlementsConfigEvidence(KernelSecurityCapabilityClassification.CONFIGURATION_VERIFIED)
                .insecureEntitlementsRuntimeEnforcement(KernelSecurityCapabilityClassification.UNVERIFIED)

                // AppArmor
                .apparmorRuntimeEnforcement(KernelSecurityCapabilityClassification.UNSUPPORTED_BY_ENVIRONMENT)

                // Overall
                .overallRuntimeEnforcement(KernelSecurityCapabilityClassification.UNVERIFIED)

                .details(List.of(
                        "Installed binary /usr/bin/buildkit-runc reports 'runc version unknown', spec: 1.2.0, libseccomp: 2.5.5, go: go1.23.4",
                        "Source-to-binary correspondence cannot be established from 'runc version unknown' alone; generic runc defaults cannot be assumed",
                        "No /etc/buildkit/buildkitd.toml or OCI config.json exists on disk to provide effective configuration evidence",
                        "Claims for default seccomp profile generation, capability dropping, masked/read-only paths, and sandbox no_new_privs are strictly UNVERIFIED",
                        "Daemon invocation /proc/<pid>/cmdline verified to omit --allow-insecure-entitlement, and buildkitd --help documents opt-in requirement (CONFIGURATION_VERIFIED for command-line/configuration evidence only; UNVERIFIED for source-code evidence and worker runtime rejection)",
                        "AppArmor is disabled in WSL2 environment; runtime enforcement is UNSUPPORTED_BY_ENVIRONMENT",
                        "No active worker execution processes are currently running in the container (only rootlesskit and buildkitd)",
                        "Without active worker execution processes, runtime enforcement across all controls is strictly UNVERIFIED"
                ))
                .build();
    }
}
