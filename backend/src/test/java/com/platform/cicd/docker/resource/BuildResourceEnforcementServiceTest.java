package com.platform.cicd.docker.resource;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.platform.cicd.docker.DockerService;
import com.platform.cicd.docker.builder.DockerBuilderProperties;
import com.platform.cicd.docker.buildkit.BuildKitProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BuildResourceEnforcementServiceTest {

    private BuildKitProperties buildKitProperties;
    private DockerBuilderProperties builderProperties;
    private DockerService dockerService;
    private DockerClient dockerClient;
    private BuildConcurrencyLimiter concurrencyLimiter;
    private BuildResourceEnforcementService enforcementService;

    @BeforeEach
    void setUp() {
        buildKitProperties = new BuildKitProperties();
        buildKitProperties.setCpuLimit(2.0);
        buildKitProperties.setMemoryLimitMb(2048);
        buildKitProperties.setMemorySwapLimitMb(2048);
        buildKitProperties.setPidsLimit(512);
        buildKitProperties.setTimeoutSeconds(900);
        buildKitProperties.setMaxConcurrentBuilds(3);

        builderProperties = new DockerBuilderProperties();
        builderProperties.setDiskLimitMb(10240);

        dockerService = mock(DockerService.class);
        dockerClient = mock(DockerClient.class);
        concurrencyLimiter = new BuildConcurrencyLimiter(3);

        enforcementService = new BuildResourceEnforcementService(
                buildKitProperties, builderProperties, dockerService, dockerClient, concurrencyLimiter);
    }

    @Test
    @DisplayName("Should verify active cgroup v2 limits when kernel cgroup files match configured bounds")
    void shouldVerifyActiveCgroupLimits() {
        String mockProbeOutput = "200000 100000\n"
                + "---\n"
                + "2147483648\n"
                + "---\n"
                + "0\n" // cgroup v2 memory.swap.max: 0 (swap disabled)
                + "---\n"
                + "512\n"
                + "---\n"
                + "cgroup on /sys/fs/cgroup type cgroup2 (ro,nosuid,nodev,noexec,relatime)\n";

        BuildResourceAuditReport report = enforcementService.parseAuditReport(
                "cnt-123", "cgroup v2", "cgroupfs", mockProbeOutput);

        assertThat(report.getContainerId()).isEqualTo("cnt-123");
        assertThat(report.getCgroupVersion()).isEqualTo("cgroup v2");
        assertThat(report.isCgroupMountReadOnly()).isTrue();
        assertThat(report.isAllMandatoryControlsEnforced()).isTrue();

        BuildResourceControlStatus cpu = report.getControl(BuildResourceLimitType.CPU_BANDWIDTH);
        assertThat(cpu.getState()).isEqualTo(ResourceEnforcementState.ENFORCEMENT_VERIFIED);
        assertThat(cpu.getCgroupOrSystemValue()).isEqualTo("200000 100000");

        BuildResourceControlStatus mem = report.getControl(BuildResourceLimitType.MEMORY_LIMIT);
        assertThat(mem.getState()).isEqualTo(ResourceEnforcementState.ENFORCEMENT_VERIFIED);
        assertThat(mem.getCgroupOrSystemValue()).isEqualTo("2147483648");

        BuildResourceControlStatus swap = report.getControl(BuildResourceLimitType.MEMORY_SWAP_LIMIT);
        assertThat(swap.getState()).isEqualTo(ResourceEnforcementState.ENFORCEMENT_VERIFIED);
        assertThat(swap.getCgroupOrSystemValue()).isEqualTo("0");
        assertThat(swap.getConfiguredValue()).contains("0 MB (swap disabled");

        BuildResourceControlStatus pids = report.getControl(BuildResourceLimitType.PID_LIMIT);
        assertThat(pids.getState()).isEqualTo(ResourceEnforcementState.ENFORCEMENT_VERIFIED);
        assertThat(pids.getCgroupOrSystemValue()).isEqualTo("512");

        BuildResourceControlStatus timeout = report.getControl(BuildResourceLimitType.EXECUTION_TIMEOUT);
        assertThat(timeout.getState()).isEqualTo(ResourceEnforcementState.ENFORCEMENT_VERIFIED);

        BuildResourceControlStatus disk = report.getControl(BuildResourceLimitType.DISK_QUOTA);
        assertThat(disk.getState()).isEqualTo(ResourceEnforcementState.CONFIGURED_ONLY);

        BuildResourceControlStatus concurrency = report.getControl(BuildResourceLimitType.BUILD_CONCURRENCY);
        assertThat(concurrency.getState()).isEqualTo(ResourceEnforcementState.ENFORCEMENT_VERIFIED);
    }

    @Test
    @DisplayName("Should flag limits as CONFIGURED_ONLY when cgroup v2 values mismatch")
    void shouldFlagConfiguredOnlyWhenCgroupsMismatch() {
        String mockProbeOutput = "max 100000\n" // Unconstrained CPU
                + "---\n"
                + "max\n"           // Unconstrained Memory
                + "---\n"
                + "max\n"           // Unconstrained Swap
                + "---\n"
                + "max\n"           // Unconstrained PIDs
                + "---\n"
                + "cgroup on /sys/fs/cgroup type cgroup2 (rw,nosuid,nodev,noexec,relatime)\n";

        BuildResourceAuditReport report = enforcementService.parseAuditReport(
                "cnt-123", "cgroup v2", "cgroupfs", mockProbeOutput);

        assertThat(report.isCgroupMountReadOnly()).isFalse();
        assertThat(report.isAllMandatoryControlsEnforced()).isFalse();

        assertThat(report.getControl(BuildResourceLimitType.CPU_BANDWIDTH).getState())
                .isEqualTo(ResourceEnforcementState.CONFIGURED_ONLY);
        assertThat(report.getControl(BuildResourceLimitType.MEMORY_LIMIT).getState())
                .isEqualTo(ResourceEnforcementState.CONFIGURED_ONLY);
        assertThat(report.getControl(BuildResourceLimitType.MEMORY_SWAP_LIMIT).getState())
                .isEqualTo(ResourceEnforcementState.CONFIGURED_ONLY);
        assertThat(report.getControl(BuildResourceLimitType.PID_LIMIT).getState())
                .isEqualTo(ResourceEnforcementState.CONFIGURED_ONLY);
    }

    @Test
    @DisplayName("Should detect confirmed OOM termination when OOMKilled flag is true")
    void shouldDetectConfirmedOomTermination() {
        InspectContainerResponse oomInspect = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
        when(oomInspect.getState()).thenReturn(state);
        when(state.getRunning()).thenReturn(false);
        when(state.getOOMKilled()).thenReturn(true);
        when(state.getExitCode()).thenReturn(137);

        assertThat(enforcementService.classifyTermination(oomInspect, null, null, false))
                .isEqualTo(ContainerTerminationClassification.CONFIRMED_OOM);
        assertThat(enforcementService.isOomKilled(oomInspect)).isTrue();
        assertThat(enforcementService.canSafelyCleanWorkspace(oomInspect, null)).isTrue();
    }

    @Test
    @DisplayName("Should classify as OOM_STATUS_UNKNOWN when exit code is 137 but baseline is missing or daemon disconnected")
    void shouldClassifyAsOomStatusUnknownWhenBaselineMissing() {
        InspectContainerResponse sigkillInspect = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
        when(sigkillInspect.getState()).thenReturn(state);
        when(state.getRunning()).thenReturn(false);
        when(state.getOOMKilled()).thenReturn(false);
        when(state.getExitCode()).thenReturn(137);

        // Missing baseline (null)
        assertThat(enforcementService.classifyTermination(sigkillInspect, "cnt-1", null, false))
                .isEqualTo(ContainerTerminationClassification.OOM_STATUS_UNKNOWN);

        // Missing containerId
        assertThat(enforcementService.classifyTermination(sigkillInspect, null, 0L, false))
                .isEqualTo(ContainerTerminationClassification.OOM_STATUS_UNKNOWN);
    }

    @Test
    @DisplayName("Should prevent workspace cleanup while container is still running")
    void shouldPreventWorkspaceCleanupWhileContainerRunning() {
        InspectContainerResponse runningInspect = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
        when(runningInspect.getState()).thenReturn(state);
        when(state.getRunning()).thenReturn(true);

        assertThat(enforcementService.classifyTermination(runningInspect, null))
                .isEqualTo(ContainerTerminationClassification.STILL_RUNNING);
        assertThat(enforcementService.canSafelyCleanWorkspace(runningInspect, null)).isFalse();
    }

    @Test
    @DisplayName("Should parse cgroup v2 memory.events oom_kill count")
    void shouldParseCgroupOomCount() {
        String memEvents = "low 0\n"
                + "high 0\n"
                + "max 5\n"
                + "oom 2\n"
                + "oom_kill 2\n"
                + "oom_group_kill 0\n";

        assertThat(BuildResourceEnforcementService.parseCgroupOomCount(memEvents)).isEqualTo(2L);
        assertThat(BuildResourceEnforcementService.parseCgroupOomCount("oom_kill 0")).isEqualTo(0L);
        assertThat(BuildResourceEnforcementService.parseCgroupOomCount("")).isNull();
        assertThat(BuildResourceEnforcementService.parseCgroupOomCount(null)).isNull();
    }
}

