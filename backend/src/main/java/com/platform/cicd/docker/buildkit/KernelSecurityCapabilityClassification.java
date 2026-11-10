package com.platform.cicd.docker.buildkit;

/**
 * Explicit classifications for WSL2 kernel security capabilities,
 * BuildKit infrastructure security, and worker/user workload security.
 */
public enum KernelSecurityCapabilityClassification {
    /**
     * Capability is active, enabled in the kernel, and actively enforcing security boundaries
     * with verifiable process-level or kernel-level evidence.
     */
    ENFORCEMENT_VERIFIED,

    /**
     * Configuration setting or kernel parameter is verified by static configuration inspection
     * or build/kernel flags (e.g. CONFIG_USER_NS=y).
     */
    CONFIGURATION_VERIFIED,

    /**
     * Kernel capability is compiled in and available in the kernel (e.g. CONFIG_SECCOMP_FILTER=y),
     * but is not actively enforced on the target container/process (e.g. seccomp=unconfined).
     */
    CAPABILITY_AVAILABLE_NOT_ENFORCED,

    /**
     * Capability is not available or disabled by the underlying host/WSL2 environment
     * with verified affirmative evidence of absence (e.g. AppArmor compiled in via
     * CONFIG_SECURITY_APPARMOR=y but confirmed disabled at boot/runtime via
     * /sys/module/apparmor/parameters/enabled: N and /sys/kernel/security/apparmor absent).
     */
    UNSUPPORTED_BY_ENVIRONMENT,

    /**
     * Capability, securityfs interface, or runtime enforcement cannot be verified
     * due to unavailable diagnostic evidence (e.g. /sys/kernel/security/lsm absent indicates
     * the securityfs inspection interface is unavailable, not that all LSMs are unsupported)
     * or without executing active build workloads or probing active child processes.
     */
    UNVERIFIED
}

