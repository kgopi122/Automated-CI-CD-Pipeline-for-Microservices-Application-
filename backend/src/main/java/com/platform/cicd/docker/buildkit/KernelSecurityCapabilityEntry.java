package com.platform.cicd.docker.buildkit;

import lombok.Builder;
import lombok.Getter;
import lombok.ToString;

/**
 * An individual kernel security capability entry with its explicit classification and evidence source.
 */
@Getter
@ToString
public class KernelSecurityCapabilityEntry {

    private final String capability;
    private final KernelSecurityCapabilityClassification classification;
    private final String evidenceSource;
    private final String details;

    @Builder
    public KernelSecurityCapabilityEntry(String capability,
                                         KernelSecurityCapabilityClassification classification,
                                         String evidenceSource,
                                         String details) {
        if (capability != null && classification != null) {
            // Regression guard: Do not infer all LSMs unsupported solely from missing /sys/kernel/security/lsm
            if (("GLOBAL_LSM_INTERFACE".equalsIgnoreCase(capability) || "WSL2_LSM_CONFIG".equalsIgnoreCase(capability))
                    && classification == KernelSecurityCapabilityClassification.UNSUPPORTED_BY_ENVIRONMENT
                    && evidenceSource != null
                    && evidenceSource.contains("/sys/kernel/security/lsm")
                    && !evidenceSource.contains("parameters/enabled")) {
                throw new IllegalArgumentException(
                        "Cannot classify global LSM as UNSUPPORTED_BY_ENVIRONMENT solely from missing /sys/kernel/security/lsm; " +
                        "absence of securityfs node indicates inspection interface is unavailable (UNVERIFIED), not that all LSMs are unsupported");
            }

            // Regression guard: Do not claim worker runtime enforcement without direct process inspection
            if (("WORKER_RUNTIME_SECCOMP_ENFORCEMENT".equalsIgnoreCase(capability) || "BUILDKIT_WORKER_RUNTIME_ENFORCEMENT".equalsIgnoreCase(capability))
                    && classification == KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED
                    && (evidenceSource == null || !evidenceSource.contains("Sampling: verified active bitmask"))) {
                throw new IllegalArgumentException(
                        "Cannot classify worker runtime seccomp enforcement as ENFORCEMENT_VERIFIED without direct process-level inspection");
            }
        }
        this.capability = capability;
        this.classification = classification;
        this.evidenceSource = evidenceSource;
        this.details = details;
    }
}

