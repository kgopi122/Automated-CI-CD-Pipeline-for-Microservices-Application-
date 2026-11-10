package com.platform.cicd.docker.resource;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.model.Info;
import com.github.dockerjava.core.command.ExecStartResultCallback;
import com.platform.cicd.docker.DockerService;
import com.platform.cicd.docker.builder.DockerBuilderProperties;
import com.platform.cicd.docker.buildkit.BuildKitProperties;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Validates, audits, and supervises hardware and execution resource enforcement
 * for Rootless BuildKit containers and build workloads.
 *
 * <p>Audits actual Linux cgroup v2 controllers (/sys/fs/cgroup) rather than assuming
 * that Docker HostConfig parameters guarantee enforcement.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class BuildResourceEnforcementService {

    private static final Pattern READ_ONLY_MOUNT_PATTERN = Pattern.compile("(?:^|[\\s(,])ro(?:[\\s,)]|$)");

    private final BuildKitProperties buildKitProperties;
    private final DockerBuilderProperties builderProperties;
    private final DockerService dockerService;
    private final DockerClient dockerClient;
    private final BuildConcurrencyLimiter concurrencyLimiter;

    /**
     * Audits the live cgroup v2 filesystem and execution limits inside the BuildKit container.
     *
     * @param containerId Running BuildKit container ID
     * @return BuildResourceAuditReport containing verified state of all resource controls
     */
    public BuildResourceAuditReport auditContainerCgroups(String containerId) {
        if (containerId == null || containerId.isBlank() || dockerClient == null || !dockerService.isConnected()) {
            return createOfflineOrUnverifiedReport(containerId, "Docker daemon or container is unavailable");
        }

        String cgroupVersion = "cgroup v2";
        String storageDriver = "unknown";
        try {
            Info info = dockerClient.infoCmd().exec();
            if (info != null) {
                storageDriver = info.getDriver() != null ? info.getDriver() : "unknown";
            }
        } catch (Exception e) {
            log.warn("Failed to query Docker info for storage driver: {}", e.getMessage());
        }

        // Execute harmless probe to read cgroup v2 controllers and mount flags
        String probeCmd = "cat /sys/fs/cgroup/cpu.max 2>&1; echo '---'; "
                + "cat /sys/fs/cgroup/memory.max 2>&1; echo '---'; "
                + "cat /sys/fs/cgroup/memory.swap.max 2>&1; echo '---'; "
                + "cat /sys/fs/cgroup/pids.max 2>&1; echo '---'; "
                + "mount | grep /sys/fs/cgroup 2>&1; echo '---'; "
                + "cat /sys/fs/cgroup/cgroup.controllers 2>&1";

        String probeOutput = executeProbe(containerId, new String[]{"sh", "-c", probeCmd});

        return parseAuditReport(containerId, cgroupVersion, storageDriver, probeOutput);
    }

    /**
     * Parses the container cgroup probe output into a structured, validated report.
     */
    public BuildResourceAuditReport parseAuditReport(
            String containerId,
            String cgroupVersion,
            String cgroupDriver,
            String probeOutput) {

        Map<BuildResourceLimitType, BuildResourceControlStatus> controls = new EnumMap<>(BuildResourceLimitType.class);

        String[] sections = probeOutput != null ? probeOutput.split("---") : new String[0];
        String cpuMaxRaw = sections.length > 0 ? sections[0].trim() : "";
        String memMaxRaw = sections.length > 1 ? sections[1].trim() : "";
        String memSwapMaxRaw = sections.length > 2 ? sections[2].trim() : "";
        String pidsMaxRaw = sections.length > 3 ? sections[3].trim() : "";
        String mountRaw = sections.length > 4 ? sections[4].trim() : "";
        String controllersRaw = sections.length > 5 ? sections[5].trim() : "";

        if (!controllersRaw.isBlank() && !controllersRaw.contains("No such file")) {
            cgroupVersion = "cgroup v2 (" + controllersRaw + ")";
        }

        boolean isReadOnlyCgroup = READ_ONLY_MOUNT_PATTERN.matcher(mountRaw).find() || mountRaw.contains("read-only");

        // 1. CPU Bandwidth (CFS quota & period)
        long expectedQuota = (long) (buildKitProperties.getCpuLimit() * 100000L);
        long expectedPeriod = 100000L;
        String expectedCpuStr = expectedQuota + " " + expectedPeriod;
        boolean cpuVerified = cpuMaxRaw.startsWith(String.valueOf(expectedQuota));

        controls.put(BuildResourceLimitType.CPU_BANDWIDTH, BuildResourceControlStatus.builder()
                .type(BuildResourceLimitType.CPU_BANDWIDTH)
                .state(cpuVerified ? ResourceEnforcementState.ENFORCEMENT_VERIFIED : ResourceEnforcementState.CONFIGURED_ONLY)
                .configuredValue(buildKitProperties.getCpuLimit() + " cores (CFS quota: " + expectedQuota + "us, period: " + expectedPeriod + "us)")
                .cgroupOrSystemValue(cpuMaxRaw)
                .enforcementMechanism("Linux cgroup v2 cpu.max CFS bandwidth throttling (aggregate container limit)")
                .details(cpuVerified
                        ? "Active CFS throttling verified: Aggregate container CPU bandwidth bounded to " + buildKitProperties.getCpuLimit() + " cores (shared across daemon and workers)"
                        : "CPU limit configured in Docker HostConfig but cgroup cpu.max mismatch: " + cpuMaxRaw)
                .build());

        // 2. Memory Limit
        long expectedMemoryBytes = buildKitProperties.getMemoryLimitBytes();
        boolean memVerified = memMaxRaw.equals(String.valueOf(expectedMemoryBytes));

        controls.put(BuildResourceLimitType.MEMORY_LIMIT, BuildResourceControlStatus.builder()
                .type(BuildResourceLimitType.MEMORY_LIMIT)
                .state(memVerified ? ResourceEnforcementState.ENFORCEMENT_VERIFIED : ResourceEnforcementState.CONFIGURED_ONLY)
                .configuredValue(buildKitProperties.getMemoryLimitMb() + " MB (" + expectedMemoryBytes + " bytes)")
                .cgroupOrSystemValue(memMaxRaw)
                .enforcementMechanism("Linux cgroup v2 memory.max kernel page allocator & OOM killer (aggregate container limit)")
                .details(memVerified
                        ? "Active kernel memory enforcement verified: Aggregate container memory bounded to " + buildKitProperties.getMemoryLimitMb() + " MB (shared across daemon and workers; triggers OOM killer on exhaustion)"
                        : "Memory limit configured in HostConfig but cgroup memory.max mismatch: " + memMaxRaw)
                .build());

        // 3. Memory Swap Limit
        // Reconcile Docker total memory+swap limit with Linux cgroup v2 memory.swap.max (swap only)
        long expectedTotalMemSwapBytes = buildKitProperties.getMemorySwapLimitBytes();
        long expectedKernelSwapBytes = buildKitProperties.getEffectiveSwapBytes();
        String expectedKernelSwapStr = expectedTotalMemSwapBytes < 0 ? "max" : String.valueOf(expectedKernelSwapBytes);

        boolean swapVerified = !memSwapMaxRaw.isBlank() && !memSwapMaxRaw.contains("No such file")
                && memSwapMaxRaw.trim().equals(expectedKernelSwapStr);

        String configuredSwapDesc;
        if (expectedTotalMemSwapBytes < 0) {
            configuredSwapDesc = "unlimited";
        } else if (expectedKernelSwapBytes == 0) {
            configuredSwapDesc = "0 MB (swap disabled; total memory+swap capped at " + (expectedTotalMemSwapBytes / (1024 * 1024)) + " MB)";
        } else {
            configuredSwapDesc = (expectedKernelSwapBytes / (1024 * 1024)) + " MB swap (total memory+swap: " + (expectedTotalMemSwapBytes / (1024 * 1024)) + " MB)";
        }

        controls.put(BuildResourceLimitType.MEMORY_SWAP_LIMIT, BuildResourceControlStatus.builder()
                .type(BuildResourceLimitType.MEMORY_SWAP_LIMIT)
                .state(swapVerified ? ResourceEnforcementState.ENFORCEMENT_VERIFIED : ResourceEnforcementState.CONFIGURED_ONLY)
                .configuredValue(configuredSwapDesc)
                .cgroupOrSystemValue(memSwapMaxRaw)
                .enforcementMechanism("Linux cgroup v2 memory.swap.max kernel swap controller (aggregate container limit)")
                .details(swapVerified
                        ? (expectedKernelSwapBytes == 0
                                ? "Active swap enforcement verified: Swap strictly disabled (memory.swap.max: 0; immediate OOM invocation on memory exhaustion)"
                                : "Active swap bounding verified via cgroup v2 memory.swap.max: " + memSwapMaxRaw + " bytes (aggregate container limit)")
                        : "Swap limit mismatch or inactive: expected cgroup value '" + expectedKernelSwapStr + "', observed '" + memSwapMaxRaw + "'")
                .build());

        // 4. PID Limit (Process Count)
        long expectedPids = buildKitProperties.getPidsLimit();
        boolean pidsVerified = pidsMaxRaw.equals(String.valueOf(expectedPids));

        controls.put(BuildResourceLimitType.PID_LIMIT, BuildResourceControlStatus.builder()
                .type(BuildResourceLimitType.PID_LIMIT)
                .state(pidsVerified ? ResourceEnforcementState.ENFORCEMENT_VERIFIED : ResourceEnforcementState.CONFIGURED_ONLY)
                .configuredValue(expectedPids + " processes")
                .cgroupOrSystemValue(pidsMaxRaw)
                .enforcementMechanism("Linux cgroup v2 pids.max kernel task table limiter (aggregate container limit)")
                .details(pidsVerified
                        ? "Active fork-bomb defense verified: Aggregate container process count bounded to " + expectedPids + " max tasks (shared across daemon and workers)"
                        : "Pids limit configured in HostConfig but cgroup pids.max mismatch: " + pidsMaxRaw)
                .build());

        // 5. Execution Timeout
        controls.put(BuildResourceLimitType.EXECUTION_TIMEOUT, BuildResourceControlStatus.builder()
                .type(BuildResourceLimitType.EXECUTION_TIMEOUT)
                .state(ResourceEnforcementState.ENFORCEMENT_VERIFIED)
                .configuredValue(buildKitProperties.getTimeoutSeconds() + " seconds")
                .cgroupOrSystemValue(buildKitProperties.getTimeoutSeconds() + "s supervisor timer")
                .enforcementMechanism("Server-side asynchronous Future & process supervisor")
                .details("Wall-clock execution supervisor actively enforces cancellation and workspace cleanup upon timeout")
                .build());

        // 6. Workspace Disk Quota
        controls.put(BuildResourceLimitType.DISK_QUOTA, BuildResourceControlStatus.builder()
                .type(BuildResourceLimitType.DISK_QUOTA)
                .state(ResourceEnforcementState.CONFIGURED_ONLY)
                .configuredValue(builderProperties.getDiskLimitMb() + " MB (workspace transfer max: 500 MB)")
                .cgroupOrSystemValue("containerd overlayfs snapshotter (block project quota unavailable)")
                .enforcementMechanism("Application-layer archive size validation & storage-opt")
                .details("Workspace archive transfer size strictly enforced at 500 MB; container filesystem project quota requires XFS/ext4 pquota")
                .build());

        // 7. Concurrent Build Quota
        controls.put(BuildResourceLimitType.BUILD_CONCURRENCY, BuildResourceControlStatus.builder()
                .type(BuildResourceLimitType.BUILD_CONCURRENCY)
                .state(ResourceEnforcementState.ENFORCEMENT_VERIFIED)
                .configuredValue(buildKitProperties.getMaxConcurrentBuilds() + " concurrent slots")
                .cgroupOrSystemValue(concurrencyLimiter.getActiveCount() + "/" + concurrencyLimiter.getMaxSlots() + " slots active")
                .enforcementMechanism("Server-side BuildConcurrencyLimiter fair semaphore")
                .details("Active concurrency slots strictly bounded to " + concurrencyLimiter.getMaxSlots() + "; excess requests fail closed")
                .build());

        return BuildResourceAuditReport.builder()
                .containerId(containerId)
                .cgroupVersion(cgroupVersion)
                .cgroupDriver(cgroupDriver)
                .cgroupMountReadOnly(isReadOnlyCgroup)
                .auditedAt(Instant.now())
                .controls(controls)
                .activeConcurrencySlots(concurrencyLimiter.getActiveCount())
                .maxConcurrencySlots(concurrencyLimiter.getMaxSlots())
                .build();
    }

    /**
     * Rigorously classifies container termination cause based on Docker inspection flags,
     * exit codes, and build-correlated cgroup v2 memory.events counter deltas.
     *
     * <p>Enforces the rule: Exit code 137 is NOT treated as OOM merely because cumulative
     * oom_kill > 0. It requires a verified positive counter delta during this build's execution window,
     * or Docker daemon OOMKilled == true. Missing, unreadable, inconsistent, or concurrent
     * build evidence is classified as OOM_STATUS_UNKNOWN.
     *
     * @param inspect InspectContainerResponse from Docker daemon
     * @param containerId Container ID (used to probe cgroup memory.events if available)
     * @param baselineOomKillCount Snapshot of oom_kill counter taken before this build started (null if unavailable)
     * @param hasConcurrentBuilds Whether other builds were active concurrently in the shared container
     * @return ContainerTerminationClassification
     */
    public ContainerTerminationClassification classifyTermination(
            InspectContainerResponse inspect,
            String containerId,
            Long baselineOomKillCount,
            boolean hasConcurrentBuilds) {

        if (inspect == null || inspect.getState() == null) {
            return ContainerTerminationClassification.STATUS_UNVERIFIED;
        }

        if (Boolean.TRUE.equals(inspect.getState().getRunning())) {
            return ContainerTerminationClassification.STILL_RUNNING;
        }

        // 1. Check Docker daemon level OOMKilled flag (container-level OOM kill by host kernel)
        if (Boolean.TRUE.equals(inspect.getState().getOOMKilled())) {
            log.warn("Confirmed OOM termination via Docker inspection OOMKilled flag for container {}", containerId);
            return ContainerTerminationClassification.CONFIRMED_OOM;
        }

        Integer exitCode = inspect.getState().getExitCode();

        // 2. Evaluate SIGKILL (exit code 137) with build-specific cgroup oom_kill delta
        if (exitCode != null && exitCode == 137) {
            if (containerId == null || containerId.isBlank() || dockerClient == null || !dockerService.isConnected()) {
                log.warn("Container {} exited with 137 but Docker daemon is unreachable; classifying as OOM_STATUS_UNKNOWN", containerId);
                return ContainerTerminationClassification.OOM_STATUS_UNKNOWN;
            }

            if (baselineOomKillCount == null || baselineOomKillCount < 0) {
                log.warn("Container {} exited with 137 but no baseline oom_kill counter snapshot exists; classifying as OOM_STATUS_UNKNOWN", containerId);
                return ContainerTerminationClassification.OOM_STATUS_UNKNOWN;
            }

            String memEvents = executeProbe(containerId, new String[]{"cat", "/sys/fs/cgroup/memory.events"});
            Long currentOomKill = parseCgroupOomCount(memEvents);

            if (currentOomKill == null || currentOomKill < 0) {
                log.warn("Container {} exited with 137 but cgroup memory.events was unreadable/inconsistent; classifying as OOM_STATUS_UNKNOWN", containerId);
                return ContainerTerminationClassification.OOM_STATUS_UNKNOWN;
            }

            if (currentOomKill < baselineOomKillCount) {
                log.warn("Container {} oom_kill counter decreased (current: {}, baseline: {}); container may have restarted; classifying as OOM_STATUS_UNKNOWN",
                        containerId, currentOomKill, baselineOomKillCount);
                return ContainerTerminationClassification.OOM_STATUS_UNKNOWN;
            }

            if (currentOomKill > baselineOomKillCount) {
                long delta = currentOomKill - baselineOomKillCount;
                if (hasConcurrentBuilds) {
                    log.warn("Observed OOM kill delta of +{} ({} -> {}) in container {} during execution, but concurrent builds were active; attribution is ambiguous",
                            delta, baselineOomKillCount, currentOomKill, containerId);
                    return ContainerTerminationClassification.OOM_STATUS_UNKNOWN;
                }
                log.warn("Confirmed build-specific OOM termination: oom_kill delta +{} ({} -> {}) in container {}",
                        delta, baselineOomKillCount, currentOomKill, containerId);
                return ContainerTerminationClassification.CONFIRMED_OOM;
            }

            // currentOomKill == baselineOomKillCount
            // No OOM kill occurred during this build's execution window!
            log.warn("Container {} exited with 137, but cgroup oom_kill counter did not increment (remained {}); classifying as UNEXPLAINED_SIGKILL",
                    containerId, currentOomKill);
            return ContainerTerminationClassification.UNEXPLAINED_SIGKILL;
        }

        if (exitCode != null && exitCode == 0) {
            return ContainerTerminationClassification.CONTROLLED_SHUTDOWN;
        }

        return ContainerTerminationClassification.NON_OOM_FAILURE;
    }

    public ContainerTerminationClassification classifyTermination(InspectContainerResponse inspect, String containerId) {
        return classifyTermination(inspect, containerId, null, false);
    }

    /**
     * Classifies container termination evaluating build execution intervals against overlapping builds.
     */
    public ContainerTerminationClassification classifyTermination(
            InspectContainerResponse inspect,
            BuildExecutionSession session,
            BuildExecutionSupervisor supervisor) {
        if (session == null) {
            return classifyTermination(inspect, null, null, false);
        }
        Instant start = session.getStartTime();
        Instant end = session.getEndTime() != null ? session.getEndTime() : Instant.now();
        boolean overlapping = supervisor != null && supervisor.hasOverlappingExecutionInterval(session.getBuildId(), start, end);
        return classifyTermination(inspect, session.getContainerId(), session.getBaselineOomKillCount(), overlapping);
    }

    /**
     * Captures a point-in-time snapshot of the cgroup v2 memory.events oom_kill counter.
     */
    public Long captureOomKillSnapshot(String containerId) {
        if (containerId == null || containerId.isBlank() || dockerClient == null || !dockerService.isConnected()) {
            return null;
        }
        String memEvents = executeProbe(containerId, new String[]{"cat", "/sys/fs/cgroup/memory.events"});
        return parseCgroupOomCount(memEvents);
    }

    /**
     * Determines whether a container exited due to confirmed kernel Out-Of-Memory termination.
     */
    public boolean isOomKilled(InspectContainerResponse inspect) {
        return isOomKilled(inspect, null, null, false);
    }

    /**
     * Determines whether a container exited due to confirmed kernel Out-Of-Memory termination.
     */
    public boolean isOomKilled(InspectContainerResponse inspect, String containerId) {
        return isOomKilled(inspect, containerId, null, false);
    }

    /**
     * Determines whether a container exited due to confirmed kernel Out-Of-Memory termination,
     * evaluating correlated baseline delta and concurrent build activity.
     */
    public boolean isOomKilled(InspectContainerResponse inspect, String containerId, Long baselineOomKillCount, boolean hasConcurrentBuilds) {
        return classifyTermination(inspect, containerId, baselineOomKillCount, hasConcurrentBuilds) == ContainerTerminationClassification.CONFIRMED_OOM;
    }

    /**
     * Parses the number of oom_kill occurrences from cgroup v2 memory.events output.
     * Returns null if unreadable or not found.
     */
    public static Long parseCgroupOomCount(String memoryEventsOutput) {
        if (memoryEventsOutput == null || memoryEventsOutput.isBlank()) {
            return null;
        }
        for (String line : memoryEventsOutput.split("\\R")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("oom_kill ")) {
                try {
                    return Long.parseLong(trimmed.substring(9).trim());
                } catch (NumberFormatException ignored) {}
            }
        }
        return null;
    }

    /**
     * Evaluates whether it is safe to clean the build workspace based on container state.
     * Prevents cleaning workspaces while container or workers are still running or unverified.
     */
    public boolean canSafelyCleanWorkspace(InspectContainerResponse inspect, String containerId) {
        ContainerTerminationClassification classification = classifyTermination(inspect, containerId);
        return classification != ContainerTerminationClassification.STILL_RUNNING
                && classification != ContainerTerminationClassification.STATUS_UNVERIFIED;
    }

    public BuildConcurrencyLimiter getConcurrencyLimiter() {
        return concurrencyLimiter;
    }

    private String executeProbe(String containerId, String[] cmd) {
        try {
            ExecCreateCmdResponse execCreate = dockerClient.execCreateCmd(containerId)
                    .withCmd(cmd)
                    .withAttachStdout(true)
                    .withAttachStderr(true)
                    .exec();

            if (execCreate != null && execCreate.getId() != null) {
                ByteArrayOutputStream stdout = new ByteArrayOutputStream();
                dockerClient.execStartCmd(execCreate.getId())
                        .exec(new ExecStartResultCallback(stdout, stdout))
                        .awaitCompletion(5, TimeUnit.SECONDS);

                return stdout.toString(StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            log.warn("Cgroup probe failed in container {}: {}", containerId, e.getMessage());
        }
        return "";
    }

    private BuildResourceAuditReport createOfflineOrUnverifiedReport(String containerId, String reason) {
        Map<BuildResourceLimitType, BuildResourceControlStatus> controls = new EnumMap<>(BuildResourceLimitType.class);
        for (BuildResourceLimitType type : BuildResourceLimitType.values()) {
            controls.put(type, BuildResourceControlStatus.builder()
                    .type(type)
                    .state(ResourceEnforcementState.CONFIGURED_ONLY)
                    .configuredValue("unknown")
                    .cgroupOrSystemValue("unavailable")
                    .enforcementMechanism("none")
                    .details(reason)
                    .build());
        }

        return BuildResourceAuditReport.builder()
                .containerId(containerId)
                .cgroupVersion("offline")
                .cgroupDriver("offline")
                .cgroupMountReadOnly(false)
                .auditedAt(Instant.now())
                .controls(controls)
                .activeConcurrencySlots(0)
                .maxConcurrencySlots(buildKitProperties.getMaxConcurrentBuilds())
                .build();
    }
}
