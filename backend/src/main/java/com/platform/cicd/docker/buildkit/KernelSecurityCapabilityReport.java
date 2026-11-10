package com.platform.cicd.docker.buildkit;

import lombok.Builder;
import lombok.Getter;
import lombok.ToString;

import java.util.Collections;
import java.util.List;
import java.util.Optional;

/**
 * Audit report documenting WSL2 Linux kernel security capabilities,
 * BuildKit infrastructure security, and worker/user workload security.
 */
@Getter
@Builder
@ToString
public class KernelSecurityCapabilityReport {

    private final List<KernelSecurityCapabilityEntry> entries;
    private final boolean mandatoryControlsVerified;
    private final String summary;

    public Optional<KernelSecurityCapabilityEntry> findEntry(String capabilityName) {
        if (entries == null || capabilityName == null) {
            return Optional.empty();
        }
        return entries.stream()
                .filter(e -> matchesCapability(e.getCapability(), capabilityName))
                .findFirst();
    }

    private static boolean matchesCapability(String entryCap, String queryCap) {
        if (entryCap.equalsIgnoreCase(queryCap)) {
            return true;
        }
        // Support alias matching between documentation keys and canonical keys
        if (isAlias(entryCap, queryCap, "GLOBAL_LSM_INTERFACE", "WSL2_LSM_CONFIG")) return true;
        if (isAlias(entryCap, queryCap, "HOST_APPARMOR_LSM", "WSL2_APPARMOR_SUPPORT")) return true;
        if (isAlias(entryCap, queryCap, "HOST_SECCOMP_SUPPORT", "WSL2_SECCOMP_SUPPORT")) return true;
        if (isAlias(entryCap, queryCap, "USER_NAMESPACE_SUPPORT", "WSL2_USER_NAMESPACES")) return true;
        if (isAlias(entryCap, queryCap, "CGROUP_V2_SUPPORT", "WSL2_CGROUP_V2")) return true;
        if (isAlias(entryCap, queryCap, "WORKER_SECCOMP_CAPABILITY", "BUILDKIT_WORKER_SECCOMP")) return true;
        if (isAlias(entryCap, queryCap, "WORKER_RUNTIME_SECCOMP_ENFORCEMENT", "BUILDKIT_WORKER_RUNTIME_ENFORCEMENT")) return true;
        return false;
    }

    private static boolean isAlias(String a, String b, String alias1, String alias2) {
        return (a.equalsIgnoreCase(alias1) && b.equalsIgnoreCase(alias2))
                || (a.equalsIgnoreCase(alias2) && b.equalsIgnoreCase(alias1));
    }

    public KernelSecurityCapabilityClassification getClassification(String capabilityName) {
        return findEntry(capabilityName)
                .map(KernelSecurityCapabilityEntry::getClassification)
                .orElse(KernelSecurityCapabilityClassification.UNVERIFIED);
    }

    /**
     * Builds the standard audit report reflecting the live Docker Desktop WSL2 Linux environment.
     */
    public static KernelSecurityCapabilityReport createLiveWsl2AuditReport() {
        List<KernelSecurityCapabilityEntry> reportEntries = List.of(
                KernelSecurityCapabilityEntry.builder()
                        .capability("WSL2_KERNEL_VERSION")
                        .classification(KernelSecurityCapabilityClassification.CONFIGURATION_VERIFIED)
                        .evidenceSource("uname -a / /proc/version")
                        .details("Linux docker-desktop 6.6.87.2-microsoft-standard-WSL2 #1 SMP PREEMPT_DYNAMIC Thu Jun 5 18:30:46 UTC 2025 x86_64")
                        .build(),
                KernelSecurityCapabilityEntry.builder()
                        .capability("GLOBAL_LSM_INTERFACE")
                        .classification(KernelSecurityCapabilityClassification.UNVERIFIED)
                        .evidenceSource("/sys/kernel/security/lsm: absent (securityfs inspection interface unavailable)")
                        .details("Absence of /sys/kernel/security/lsm indicates securityfs inspection interface is unavailable; active LSM list cannot be inferred from missing securityfs node alone (does not prove all LSMs are unsupported)")
                        .build(),
                KernelSecurityCapabilityEntry.builder()
                        .capability("USER_NAMESPACE_SUPPORT")
                        .classification(KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED)
                        .evidenceSource("/proc/config.gz (CONFIG_USER_NS=y) & /proc/sys/user/max_user_namespaces (30325)")
                        .details("Unprivileged user namespaces natively supported and active; RootlessKit runs under guest UID 1000")
                        .build(),
                KernelSecurityCapabilityEntry.builder()
                        .capability("CGROUP_V2_SUPPORT")
                        .classification(KernelSecurityCapabilityClassification.ENFORCEMENT_VERIFIED)
                        .evidenceSource("/sys/fs/cgroup/cgroup.controllers & mount cgroup2")
                        .details("Cgroup v2 unified hierarchy active with controllers: cpuset cpu io memory hugetlb pids rdma")
                        .build(),
                KernelSecurityCapabilityEntry.builder()
                        .capability("HOST_APPARMOR_LSM")
                        .classification(KernelSecurityCapabilityClassification.UNSUPPORTED_BY_ENVIRONMENT)
                        .evidenceSource("/proc/config.gz (CONFIG_SECURITY_APPARMOR=y), /sys/module/apparmor/parameters/enabled: N, /sys/kernel/security/apparmor: absent")
                        .details("AppArmor is compiled into kernel (CONFIG_SECURITY_APPARMOR=y) but confirmed disabled at boot/runtime (/sys/module/apparmor/parameters/enabled = N, /sys/kernel/security/apparmor absent); verified absence of enforcement")
                        .build(),
                KernelSecurityCapabilityEntry.builder()
                        .capability("WORKER_APPARMOR_ENFORCEMENT")
                        .classification(KernelSecurityCapabilityClassification.UNSUPPORTED_BY_ENVIRONMENT)
                        .evidenceSource("Host kernel lacks active AppArmor LSM (/sys/module/apparmor/parameters/enabled: N)")
                        .details("BuildKit worker cannot load or enforce AppArmor profiles in this environment")
                        .build(),
                KernelSecurityCapabilityEntry.builder()
                        .capability("HOST_SECCOMP_SUPPORT")
                        .classification(KernelSecurityCapabilityClassification.CAPABILITY_AVAILABLE_NOT_ENFORCED)
                        .evidenceSource("/proc/config.gz (CONFIG_SECCOMP=y, CONFIG_SECCOMP_FILTER=y) vs HostConfig.SecurityOpt")
                        .details("Seccomp BPF filter is supported by kernel, but infrastructure container is configured with seccomp=unconfined for RootlessKit CLONE_NEWUSER")
                        .build(),
                KernelSecurityCapabilityEntry.builder()
                        .capability("WORKER_SECCOMP_CAPABILITY")
                        .classification(KernelSecurityCapabilityClassification.CAPABILITY_AVAILABLE_NOT_ENFORCED)
                        .evidenceSource("buildctl debug workers -v (executor: oci, process-mode: sandbox)")
                        .details("BuildKit runc OCI executor supports applying internal seccomp profiles, but runtime enforcement is unverified without active build execution")
                        .build(),
                KernelSecurityCapabilityEntry.builder()
                        .capability("WORKER_RUNTIME_SECCOMP_ENFORCEMENT")
                        .classification(KernelSecurityCapabilityClassification.UNVERIFIED)
                        .evidenceSource("Process-level /proc/<pid>/status Seccomp bitmask not inspected without active build execution")
                        .details("Effective worker seccomp enforcement cannot be claimed without live build process sampling")
                        .build(),
                KernelSecurityCapabilityEntry.builder()
                        .capability("USER_WORKLOAD_NON_INHERITANCE")
                        .classification(KernelSecurityCapabilityClassification.UNVERIFIED)
                        .evidenceSource("Absence of process-level sampling of active user build steps")
                        .details("Cannot verify whether user builds inherit host infrastructure unconfined exception without direct process evidence")
                        .build()
        );

        // Mandatory worker security controls are UNVERIFIED without running builds; fail closed
        boolean mandatoryVerified = false;

        return KernelSecurityCapabilityReport.builder()
                .entries(reportEntries)
                .mandatoryControlsVerified(mandatoryVerified)
                .summary("WSL2 kernel security capabilities audited: User namespaces and cgroups v2 are verified; LSM securityfs interface is unavailable for inspection (UNVERIFIED); AppArmor is unsupported by environment (verified absence of enforcement: CONFIG_SECURITY_APPARMOR=y, enabled=N, securityfs absent); Host seccomp is available but not enforced on supervisor container; Worker runtime enforcement and non-inheritance are unverified.")
                .build();
    }
}

