package com.platform.cicd.docker.resource;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ExecCreateCmd;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.ExecStartCmd;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.TopContainerCmd;
import com.github.dockerjava.api.command.TopContainerResponse;
import com.platform.cicd.docker.DockerService;
import com.platform.cicd.docker.buildkit.BuildKitProperties;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Collections;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BuildExecutionSupervisorTest {

    private BuildConcurrencyLimiter concurrencyLimiter;
    private BuildKitProperties buildKitProperties;
    private DockerService dockerService;
    private DockerClient dockerClient;
    private BuildExecutionSupervisor supervisor;

    @BeforeEach
    void setUp() {
        concurrencyLimiter = new BuildConcurrencyLimiter(3);
        buildKitProperties = new BuildKitProperties();
        buildKitProperties.setTimeoutSeconds(900);
        buildKitProperties.setContainerName("cicd-buildkit-rootless");

        dockerService = mock(DockerService.class);
        dockerClient = mock(DockerClient.class);
        when(dockerService.isConnected()).thenReturn(true);

        supervisor = new BuildExecutionSupervisor(
                concurrencyLimiter, buildKitProperties, dockerService, dockerClient);
    }

    @Test
    @DisplayName("Should register and track execution session")
    void shouldRegisterAndTrackSession() {
        BuildExecutionSession session = supervisor.registerSession(101L, 1L, 10L, "cnt-1");
        assertThat(session).isNotNull();
        assertThat(session.getBuildId()).isEqualTo(101L);
        assertThat(session.isTimedOut()).isFalse();
        assertThat(supervisor.getActiveSessionCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Should confirm worker termination when container is stopped")
    void shouldConfirmTerminationWhenContainerStopped() {
        concurrencyLimiter.acquireSlot(101L, Duration.ZERO);
        supervisor.registerSession(101L, 1L, 10L, "cnt-1");

        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspectResp = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);

        when(dockerClient.inspectContainerCmd("cnt-1")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspectResp);
        when(inspectResp.getState()).thenReturn(state);
        when(state.getRunning()).thenReturn(false);

        WorkerTerminationResult result = supervisor.terminateAndVerifyWorker(101L, Duration.ofMillis(100));

        assertThat(result.isConfirmedTerminated()).isTrue();
        assertThat(result.canSafelyCleanWorkspace()).isTrue();
        assertThat(result.canSafelyReleaseConcurrencySlot()).isTrue();
        assertThat(concurrencyLimiter.getActiveCount()).isEqualTo(0);
        assertThat(concurrencyLimiter.getUnconfirmedCount()).isEqualTo(0);
    }

    @Test
    @DisplayName("Should confirm worker termination when registered worker processes have exited")
    void shouldConfirmTerminationWhenNoWorkerProcessesFound() {
        concurrencyLimiter.acquireSlot(101L, Duration.ZERO);
        BuildExecutionSession session = supervisor.registerSession(101L, 1L, 10L, "cnt-1");
        session.registerProcessId(88); // Session has verified registered PID

        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspectResp = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);

        when(dockerClient.inspectContainerCmd("cnt-1")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspectResp);
        when(inspectResp.getState()).thenReturn(state);
        when(state.getRunning()).thenReturn(true);

        TopContainerCmd topCmd = mock(TopContainerCmd.class);
        TopContainerResponse topResp = mock(TopContainerResponse.class);
        when(dockerClient.topContainerCmd("cnt-1")).thenReturn(topCmd);
        when(topCmd.exec()).thenReturn(topResp);
        // Only daemon processes running (PID 88 is gone!)
        when(topResp.getProcesses()).thenReturn(new String[][]{
                {"user", "1", "0", "rootlesskit"},
                {"user", "33", "1", "buildkitd"}
        });

        WorkerTerminationResult result = supervisor.terminateAndVerifyWorker(101L, Duration.ofMillis(100));

        assertThat(result.isConfirmedTerminated()).isTrue();
        assertThat(result.getStatus()).isEqualTo("CONFIRMED_TERMINATED");
        assertThat(concurrencyLimiter.getActiveCount()).isEqualTo(0);
    }

    @Test
    @DisplayName("Regression: Retain unconfirmed when container is running and no registered process IDs exist (rejecting approximate matching)")
    void shouldRetainUnconfirmedWhenContainerRunningAndNoRegisteredProcessIds() {
        concurrencyLimiter.acquireSlot(101L, Duration.ZERO);
        supervisor.registerSession(101L, 1L, 10L, "cnt-1");
        // No process IDs registered for this session

        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspectResp = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);

        when(dockerClient.inspectContainerCmd("cnt-1")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspectResp);
        when(inspectResp.getState()).thenReturn(state);
        when(state.getRunning()).thenReturn(true);

        TopContainerCmd topCmd = mock(TopContainerCmd.class);
        TopContainerResponse topResp = mock(TopContainerResponse.class);
        when(dockerClient.topContainerCmd("cnt-1")).thenReturn(topCmd);
        when(topCmd.exec()).thenReturn(topResp);
        // Only daemon processes running (approximate regex matching finds nothing)
        when(topResp.getProcesses()).thenReturn(new String[][]{
                {"user", "1", "0", "rootlesskit"},
                {"user", "33", "1", "buildkitd"}
        });

        WorkerTerminationResult result = supervisor.terminateAndVerifyWorker(101L, Duration.ofMillis(100));

        // Invariant: Approximate matching or global inactivity cannot prove worker termination!
        assertThat(result.isConfirmedTerminated()).isFalse();
        assertThat(result.getStatus()).isEqualTo("TERMINATION_UNCONFIRMED");
        assertThat(result.getDetails()).contains("approximate process matching or global worker inactivity cannot prove solve termination");
        assertThat(concurrencyLimiter.getUnconfirmedCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Should preserve workspace and retain slot when worker processes fail to terminate")
    void shouldPreserveWorkspaceAndRetainSlotWhenWorkerCannotBeTerminated() {
        concurrencyLimiter.acquireSlot(101L, Duration.ZERO);
        BuildExecutionSession session = supervisor.registerSession(101L, 1L, 10L, "cnt-1");
        session.registerProcessId(99);

        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspectResp = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);

        when(dockerClient.inspectContainerCmd("cnt-1")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspectResp);
        when(inspectResp.getState()).thenReturn(state);
        when(state.getRunning()).thenReturn(true);

        TopContainerCmd topCmd = mock(TopContainerCmd.class);
        TopContainerResponse topResp = mock(TopContainerResponse.class);
        when(dockerClient.topContainerCmd("cnt-1")).thenReturn(topCmd);
        when(topCmd.exec()).thenReturn(topResp);
        // Stubborn verified worker process that refuses to terminate
        when(topResp.getProcesses()).thenReturn(new String[][]{
                {"user", "99", "33", "runc --buildId 101 builds/101_" + session.getBuildExecutionToken() + "/workspace"}
        });

        ExecCreateCmd execCreateCmd = mock(ExecCreateCmd.class);
        ExecCreateCmdResponse execCreateResp = mock(ExecCreateCmdResponse.class);
        when(dockerClient.execCreateCmd(anyString())).thenReturn(execCreateCmd);
        when(execCreateCmd.withCmd(any(String[].class))).thenReturn(execCreateCmd);
        when(execCreateCmd.withAttachStdout(true)).thenReturn(execCreateCmd);
        when(execCreateCmd.withAttachStderr(true)).thenReturn(execCreateCmd);
        when(execCreateCmd.exec()).thenReturn(execCreateResp);
        when(execCreateResp.getId()).thenReturn("exec-1");

        ExecStartCmd execStartCmd = mock(ExecStartCmd.class);
        when(dockerClient.execStartCmd("exec-1")).thenReturn(execStartCmd);
        when(execStartCmd.exec(any())).thenReturn(mock(com.github.dockerjava.core.command.ExecStartResultCallback.class));

        WorkerTerminationResult result = supervisor.terminateAndVerifyWorker(101L, Duration.ofMillis(50));

        // CRITICAL INVARIANT VERIFICATION:
        assertThat(result.isConfirmedTerminated()).isFalse();
        assertThat(result.canSafelyCleanWorkspace()).isFalse();
        assertThat(result.canSafelyReleaseConcurrencySlot()).isFalse();
        assertThat(result.getStatus()).isEqualTo("TERMINATION_UNCONFIRMED");

        // Concurrency slot must be retained, not released to free pool
        assertThat(concurrencyLimiter.getUnconfirmedCount()).isEqualTo(1);
        assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(2); // 3 - 1 = 2
        assertThat(concurrencyLimiter.getUnconfirmedBuilds()).containsKey(101L);
    }

    @Test
    @DisplayName("Should strictly differentiate overlapping build numbers and never match adjacent build IDs")
    void shouldDifferentiateOverlappingBuildIds() {
        TopContainerCmd topCmd = mock(TopContainerCmd.class);
        TopContainerResponse topResp = mock(TopContainerResponse.class);
        when(dockerClient.topContainerCmd("cnt-1")).thenReturn(topCmd);
        when(topCmd.exec()).thenReturn(topResp);

        when(topResp.getProcesses()).thenReturn(new String[][]{
                {"user", "10", "1", "/run/user/1000/workspaces/builds/1/workspace"},
                {"user", "20", "1", "/run/user/1000/workspaces/builds/10/workspace"},
                {"user", "30", "1", "/run/user/1000/workspaces/builds/101/workspace"},
                {"user", "40", "1", "/run/user/1000/workspaces/builds/1_session_token_xyz/workspace"}
        });

        // Query for Build 1: must match ONLY PID 10 and PID 40; NEVER PID 20 or PID 30!
        var pidsForBuild1 = supervisor.findWorkerPidsForBuild("cnt-1", 1L);
        assertThat(pidsForBuild1).containsExactlyInAnyOrder(10, 40);

        // Query for Build 10: must match ONLY PID 20; NEVER PID 10, 30, or 40!
        var pidsForBuild10 = supervisor.findWorkerPidsForBuild("cnt-1", 10L);
        assertThat(pidsForBuild10).containsExactly(20);

        // Query for Build 101: must match ONLY PID 30
        var pidsForBuild101 = supervisor.findWorkerPidsForBuild("cnt-1", 101L);
        assertThat(pidsForBuild101).containsExactly(30);
    }

    @Test
    @DisplayName("Should strictly protect daemon processes from being signaled")
    void shouldProtectDaemonProcesses() {
        assertThat(BuildExecutionSupervisor.isProtectedDaemonProcess(1, "rootlesskit buildkitd")).isTrue();
        assertThat(BuildExecutionSupervisor.isProtectedDaemonProcess(14, "/proc/self/exe buildkitd")).isTrue();
        assertThat(BuildExecutionSupervisor.isProtectedDaemonProcess(33, "buildkitd")).isTrue();
        assertThat(BuildExecutionSupervisor.isProtectedDaemonProcess(55, "containerd-shim")).isTrue();
        assertThat(BuildExecutionSupervisor.isProtectedDaemonProcess(2, "kthreadd")).isTrue();

        // Worker processes are not protected
        assertThat(BuildExecutionSupervisor.isProtectedDaemonProcess(105, "runc --root /run/user/1000/runc runc-executor-workspace")).isFalse();
    }

    @Test
    @DisplayName("Should refuse to signal and preserve workspace when process ownership is ambiguous")
    void shouldRefuseToSignalWhenProcessOwnershipAmbiguous() {
        concurrencyLimiter.acquireSlot(101L, Duration.ZERO);
        supervisor.registerSession(101L, 1L, 10L, "cnt-1");

        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspectResp = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);

        when(dockerClient.inspectContainerCmd("cnt-1")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspectResp);
        when(inspectResp.getState()).thenReturn(state);
        when(state.getRunning()).thenReturn(true);

        TopContainerCmd topCmd = mock(TopContainerCmd.class);
        TopContainerResponse topResp = mock(TopContainerResponse.class);
        when(dockerClient.topContainerCmd("cnt-1")).thenReturn(topCmd);
        when(topCmd.exec()).thenReturn(topResp);

        // Ambiguous command referencing both builds/101 and builds/202
        when(topResp.getProcesses()).thenReturn(new String[][]{
                {"user", "88", "1", "cp -r /home/user/workspaces/users/1/repos/1/builds/101/src /home/user/workspaces/users/2/repos/2/builds/202/dest"}
        });

        WorkerTerminationResult result = supervisor.terminateAndVerifyWorker(101L, Duration.ofMillis(50));

        // Must refuse to signal ambiguous process and preserve workspace & slot!
        assertThat(result.isConfirmedTerminated()).isFalse();
        assertThat(result.canSafelyCleanWorkspace()).isFalse();
        assertThat(result.canSafelyReleaseConcurrencySlot()).isFalse();
        assertThat(result.getDetails()).contains("Ambiguous process ownership");
        assertThat(concurrencyLimiter.getUnconfirmedCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Should detect overlapping execution interval for concurrent build that finished before classification")
    void shouldDetectOverlappingExecutionIntervalForFinishedBuild() {
        // Build 101 registered
        BuildExecutionSession session101 = supervisor.registerSession(101L, 1L, 10L, "cnt-1");
        // Build 102 runs concurrently and ends
        BuildExecutionSession session102 = supervisor.registerSession(102L, 1L, 10L, "cnt-1");
        session102.markEnded();

        java.time.Instant start101 = session101.getStartTime().minusSeconds(1);
        java.time.Instant end101 = java.time.Instant.now().plusSeconds(60);

        // Check overlap from perspective of Build 101 over [start101, end101]
        boolean overlapped = supervisor.hasOverlappingExecutionInterval(101L, start101, end101);
        assertThat(overlapped).isTrue();

        // Non-overlapping window in the distant past before both builds
        java.time.Instant tPast1 = start101.minusSeconds(100);
        java.time.Instant tPast2 = start101.minusSeconds(50);
        boolean noOverlap = supervisor.hasOverlappingExecutionInterval(101L, tPast1, tPast2);
        assertThat(noOverlap).isFalse();
    }

    @Test
    @DisplayName("Should refuse to signal worker when 128-bit execution token does not match")
    void shouldRefuseToSignalWhenExecutionTokenDoesNotMatch() {
        concurrencyLimiter.acquireSlot(101L, Duration.ZERO);
        BuildExecutionSession session = supervisor.registerSession(101L, 1L, 10L, "cnt-1");
        // session has a randomly generated 128-bit execution token (32 hex chars)
        assertThat(session.getBuildExecutionToken()).isNotEmpty();

        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspectResp = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);

        when(dockerClient.inspectContainerCmd("cnt-1")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspectResp);
        when(inspectResp.getState()).thenReturn(state);
        when(state.getRunning()).thenReturn(true);

        TopContainerCmd topCmd = mock(TopContainerCmd.class);
        TopContainerResponse topResp = mock(TopContainerResponse.class);
        when(dockerClient.topContainerCmd("cnt-1")).thenReturn(topCmd);
        when(topCmd.exec()).thenReturn(topResp);

        // Worker process references builds/101 but has WRONG or MISSING execution token!
        when(topResp.getProcesses()).thenReturn(new String[][]{
                {"user", "77", "1", "/usr/bin/runc run --bundle /workspaces/users/1/repos/10/builds/101_foreign_token_abcd"}
        });

        WorkerTerminationResult result = supervisor.terminateAndVerifyWorker(101L, Duration.ofMillis(50));

        assertThat(result.isConfirmedTerminated()).isFalse();
        assertThat(result.getStatus()).isEqualTo("TERMINATION_UNCONFIRMED");
        assertThat(result.getDetails()).contains("Ambiguous process ownership");
        assertThat(concurrencyLimiter.getUnconfirmedCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Should execute BuildKit solve cancellation via buildctl debug ctl --delete targeting exact solveRef")
    void shouldExecuteBuildKitSolveCancellationWhenSolveRefRegistered() {
        BuildExecutionSession session = supervisor.registerSession(101L, 1L, 10L, "cnt-1");
        session.setSolveRef("solve-ref-abc-123");

        ExecCreateCmd execCreateCmd = mock(ExecCreateCmd.class);
        ExecCreateCmdResponse execCreateResp = mock(ExecCreateCmdResponse.class);
        when(dockerClient.execCreateCmd("cnt-1")).thenReturn(execCreateCmd);
        when(execCreateCmd.withCmd(any(String[].class))).thenReturn(execCreateCmd);
        when(execCreateCmd.withAttachStdout(true)).thenReturn(execCreateCmd);
        when(execCreateCmd.withAttachStderr(true)).thenReturn(execCreateCmd);
        when(execCreateCmd.exec()).thenReturn(execCreateResp);
        when(execCreateResp.getId()).thenReturn("exec-cancel-1");

        ExecStartCmd execStartCmd = mock(ExecStartCmd.class);
        when(dockerClient.execStartCmd("exec-cancel-1")).thenReturn(execStartCmd);
        when(execStartCmd.exec(any())).thenReturn(mock(com.github.dockerjava.core.command.ExecStartResultCallback.class));

        boolean cancelled = supervisor.cancelBuildKitSolve("cnt-1", "solve-ref-abc-123");
        assertThat(cancelled).isTrue();
        org.mockito.Mockito.verify(execCreateCmd).withCmd("buildctl", "debug", "ctl", "--delete", "solve-ref-abc-123");
    }

    @Test
    @DisplayName("Should refuse to signal worker processes based only on command-line matching when not registered")
    void shouldRefuseToSignalProcessesMatchedOnlyByCommandLine() {
        concurrencyLimiter.acquireSlot(101L, Duration.ZERO);
        BuildExecutionSession session = supervisor.registerSession(101L, 1L, 10L, "cnt-1");
        // NOTE: PID 99 is intentionally NOT registered in session.getRegisteredProcessIds()!

        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspectResp = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);

        when(dockerClient.inspectContainerCmd("cnt-1")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspectResp);
        when(inspectResp.getState()).thenReturn(state);
        when(state.getRunning()).thenReturn(true);

        TopContainerCmd topCmd = mock(TopContainerCmd.class);
        TopContainerResponse topResp = mock(TopContainerResponse.class);
        when(dockerClient.topContainerCmd("cnt-1")).thenReturn(topCmd);
        when(topCmd.exec()).thenReturn(topResp);
        // Process matches command-line regex and execution token, but has NO registered process ownership!
        when(topResp.getProcesses()).thenReturn(new String[][]{
                {"user", "99", "33", "runc --buildId 101 builds/101_" + session.getBuildExecutionToken() + "/workspace"}
        });

        WorkerTerminationResult result = supervisor.terminateAndVerifyWorker(101L, Duration.ofMillis(50));

        // Must strictly refuse to signal based only on command-line matching!
        assertThat(result.isConfirmedTerminated()).isFalse();
        assertThat(result.getStatus()).isEqualTo("TERMINATION_UNCONFIRMED");
        assertThat(result.getDetails()).contains("matched based only on command-line string inspection without registered process ownership");
        assertThat(result.getDetails()).contains("Signaling processes based only on command-line matching is prohibited");
        assertThat(concurrencyLimiter.getUnconfirmedCount()).isEqualTo(1);
        assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(2);
    }

    @Test
    @DisplayName("Regression: Cancellation of the exact active Solve request")
    void shouldCancelExactActiveSolveRequest() {
        concurrencyLimiter.acquireSlot(101L, Duration.ZERO);
        BuildExecutionSession session = supervisor.registerSession(101L, 1L, 10L, "cnt-1");

        java.util.concurrent.atomic.AtomicBoolean hookInvoked = new java.util.concurrent.atomic.AtomicBoolean(false);
        com.platform.cicd.docker.buildkit.DefaultBuildKitSolveHandle handle =
                new com.platform.cicd.docker.buildkit.DefaultBuildKitSolveHandle(
                        101L, "solve-u1-r10-b101-exact", "client-sess-101",
                        timeout -> {
                            hookInvoked.set(true);
                            return true;
                        });
        session.setSolveHandle(handle);
        session.registerProcessId(88); // Verified registered PID ownership

        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspectResp = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
        when(dockerClient.inspectContainerCmd("cnt-1")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspectResp);
        when(inspectResp.getState()).thenReturn(state);
        when(state.getRunning()).thenReturn(true);

        TopContainerCmd topCmd = mock(TopContainerCmd.class);
        TopContainerResponse topResp = mock(TopContainerResponse.class);
        when(dockerClient.topContainerCmd("cnt-1")).thenReturn(topCmd);
        when(topCmd.exec()).thenReturn(topResp);
        when(topResp.getProcesses()).thenReturn(new String[][]{}); // No workers

        WorkerTerminationResult result = supervisor.terminateAndVerifyWorker(101L, Duration.ofMillis(100));

        assertThat(hookInvoked.get()).isTrue();
        assertThat(handle.isClientTerminated()).isTrue();
        assertThat(result.isConfirmedTerminated()).isTrue();
        assertThat(result.canSafelyCleanWorkspace()).isTrue();
        assertThat(result.canSafelyReleaseConcurrencySlot()).isTrue();
    }

    @Test
    @DisplayName("Regression: Cancellation of one build without affecting another concurrent build")
    void shouldCancelOneBuildWithoutAffectingConcurrentBuild() {
        concurrencyLimiter.acquireSlot(101L, Duration.ZERO);
        concurrencyLimiter.acquireSlot(102L, Duration.ZERO);

        BuildExecutionSession session101 = supervisor.registerSession(101L, 1L, 10L, "cnt-1");
        BuildExecutionSession session102 = supervisor.registerSession(102L, 1L, 10L, "cnt-1");

        com.platform.cicd.docker.buildkit.DefaultBuildKitSolveHandle handle101 =
                new com.platform.cicd.docker.buildkit.DefaultBuildKitSolveHandle(
                        101L, "solve-u1-r10-b101", "sess-101", timeout -> true);
        com.platform.cicd.docker.buildkit.DefaultBuildKitSolveHandle handle102 =
                new com.platform.cicd.docker.buildkit.DefaultBuildKitSolveHandle(
                        102L, "solve-u1-r10-b102", "sess-102", timeout -> true);

        session101.setSolveHandle(handle101);
        session102.setSolveHandle(handle102);
        session101.registerProcessId(88); // Build 101 has verified registered PID ownership

        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspectResp = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
        when(dockerClient.inspectContainerCmd("cnt-1")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspectResp);
        when(inspectResp.getState()).thenReturn(state);
        when(state.getRunning()).thenReturn(true);

        TopContainerCmd topCmd = mock(TopContainerCmd.class);
        TopContainerResponse topResp = mock(TopContainerResponse.class);
        when(dockerClient.topContainerCmd("cnt-1")).thenReturn(topCmd);
        when(topCmd.exec()).thenReturn(topResp);
        when(topResp.getProcesses()).thenReturn(new String[][]{});

        // Cancel ONLY Build 101
        WorkerTerminationResult result = supervisor.terminateAndVerifyWorker(101L, Duration.ofMillis(100));

        assertThat(result.isConfirmedTerminated()).isTrue();
        assertThat(handle101.isClientTerminated()).isTrue();

        // Build 102 must remain completely unaffected and active!
        assertThat(handle102.isClientTerminated()).isFalse();
        assertThat(session102.isWorkerTerminated()).isFalse();
        assertThat(supervisor.getSession(102L)).isNotNull();
        assertThat(concurrencyLimiter.isBuildActive(102L)).isTrue();
    }

    @Test
    @DisplayName("Regression: Client termination with worker termination still unconfirmed preserves workspace and slot")
    void shouldPreserveWorkspaceAndSlotWhenClientTerminatedButWorkerUnconfirmed() {
        concurrencyLimiter.acquireSlot(101L, Duration.ZERO);
        BuildExecutionSession session = supervisor.registerSession(101L, 1L, 10L, "cnt-1");

        com.platform.cicd.docker.buildkit.DefaultBuildKitSolveHandle handle =
                new com.platform.cicd.docker.buildkit.DefaultBuildKitSolveHandle(
                        101L, "solve-u1-r10-b101", "sess-101", timeout -> true);
        session.setSolveHandle(handle);

        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspectResp = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
        when(dockerClient.inspectContainerCmd("cnt-1")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspectResp);
        when(inspectResp.getState()).thenReturn(state);
        when(state.getRunning()).thenReturn(true);

        TopContainerCmd topCmd = mock(TopContainerCmd.class);
        TopContainerResponse topResp = mock(TopContainerResponse.class);
        when(dockerClient.topContainerCmd("cnt-1")).thenReturn(topCmd);
        when(topCmd.exec()).thenReturn(topResp);
        // Worker process still alive and unregistered!
        when(topResp.getProcesses()).thenReturn(new String[][]{
                {"user", "88", "1", "/usr/bin/runc run --bundle /workspaces/users/1/repos/10/builds/101_" + session.getBuildExecutionToken()}
        });

        WorkerTerminationResult result = supervisor.terminateAndVerifyWorker(101L, Duration.ofMillis(50));

        // Solve client is terminated, BUT worker is unconfirmed stopped!
        assertThat(handle.isClientTerminated()).isTrue();
        assertThat(result.isConfirmedTerminated()).isFalse();
        assertThat(result.canSafelyCleanWorkspace()).isFalse();
        assertThat(result.canSafelyReleaseConcurrencySlot()).isFalse();
        assertThat(concurrencyLimiter.getUnconfirmedCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Regression: Cancellation timeout and failed cancellation")
    void shouldHandleCancellationTimeoutAndFailedCancellation() {
        concurrencyLimiter.acquireSlot(101L, Duration.ZERO);
        BuildExecutionSession session = supervisor.registerSession(101L, 1L, 10L, "cnt-1");

        // Client cancel function returns false (simulating timeout or transport failure)
        com.platform.cicd.docker.buildkit.DefaultBuildKitSolveHandle handle =
                new com.platform.cicd.docker.buildkit.DefaultBuildKitSolveHandle(
                        101L, "solve-u1-r10-b101", "sess-101", timeout -> false);
        session.setSolveHandle(handle);

        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspectResp = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
        when(dockerClient.inspectContainerCmd("cnt-1")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspectResp);
        when(inspectResp.getState()).thenReturn(state);
        when(state.getRunning()).thenReturn(true);

        WorkerTerminationResult result = supervisor.terminateAndVerifyWorker(101L, Duration.ofMillis(50));

        assertThat(handle.isClientTerminated()).isFalse();
        assertThat(result.isConfirmedTerminated()).isFalse();
        assertThat(result.getStatus()).isEqualTo("TERMINATION_UNCONFIRMED");
        assertThat(result.getDetails()).contains("Solve client termination unconfirmed");
        assertThat(result.canSafelyCleanWorkspace()).isFalse();
        assertThat(result.canSafelyReleaseConcurrencySlot()).isFalse();
        assertThat(concurrencyLimiter.getUnconfirmedCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Regression: Successful cancellation followed by safe workspace cleanup and slot release")
    void shouldCleanWorkspaceAndReleaseSlotOnSuccessfulCancellation() {
        concurrencyLimiter.acquireSlot(101L, Duration.ZERO);
        BuildExecutionSession session = supervisor.registerSession(101L, 1L, 10L, "cnt-1");

        com.platform.cicd.docker.buildkit.DefaultBuildKitSolveHandle handle =
                new com.platform.cicd.docker.buildkit.DefaultBuildKitSolveHandle(
                        101L, "solve-u1-r10-b101-clean", "sess-101", timeout -> true);
        session.setSolveHandle(handle);
        session.registerProcessId(88); // Verified registered PID ownership

        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspectResp = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
        when(dockerClient.inspectContainerCmd("cnt-1")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspectResp);
        when(inspectResp.getState()).thenReturn(state);
        when(state.getRunning()).thenReturn(true);

        TopContainerCmd topCmd = mock(TopContainerCmd.class);
        TopContainerResponse topResp = mock(TopContainerResponse.class);
        when(dockerClient.topContainerCmd("cnt-1")).thenReturn(topCmd);
        when(topCmd.exec()).thenReturn(topResp);
        when(topResp.getProcesses()).thenReturn(new String[][]{}); // Clean stoppage

        WorkerTerminationResult result = supervisor.terminateAndVerifyWorker(101L, Duration.ofMillis(100));

        assertThat(result.isConfirmedTerminated()).isTrue();
        assertThat(result.canSafelyCleanWorkspace()).isTrue();
        assertThat(result.canSafelyReleaseConcurrencySlot()).isTrue();
        assertThat(concurrencyLimiter.getActiveCount()).isEqualTo(0);
        assertThat(concurrencyLimiter.getUnconfirmedCount()).isEqualTo(0);
        assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(3);
    }

    @Test
    @DisplayName("Regression: Uncertain cancellation preserving both workspace and slot")
    void shouldPreserveWorkspaceAndSlotOnUncertainCancellation() {
        concurrencyLimiter.acquireSlot(101L, Duration.ZERO);
        BuildExecutionSession session = supervisor.registerSession(101L, 1L, 10L, "cnt-1");

        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspectResp = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
        when(dockerClient.inspectContainerCmd("cnt-1")).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspectResp);
        when(inspectResp.getState()).thenReturn(state);
        when(state.getRunning()).thenReturn(true);

        TopContainerCmd topCmd = mock(TopContainerCmd.class);
        TopContainerResponse topResp = mock(TopContainerResponse.class);
        when(dockerClient.topContainerCmd("cnt-1")).thenReturn(topCmd);
        when(topCmd.exec()).thenReturn(topResp);
        // Ambiguous cross-build reference
        when(topResp.getProcesses()).thenReturn(new String[][]{
                {"user", "88", "1", "cp /workspaces/users/1/repos/1/builds/101/a /workspaces/users/2/repos/2/builds/202/b"}
        });

        WorkerTerminationResult result = supervisor.terminateAndVerifyWorker(101L, Duration.ofMillis(50));

        assertThat(result.isConfirmedTerminated()).isFalse();
        assertThat(result.canSafelyCleanWorkspace()).isFalse();
        assertThat(result.canSafelyReleaseConcurrencySlot()).isFalse();
        assertThat(concurrencyLimiter.getUnconfirmedCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("Regression: Build-record deletion never being interpreted as solve termination")
    void shouldNeverInterpretBuildRecordDeletionAsSolveTermination() {
        concurrencyLimiter.acquireSlot(101L, Duration.ZERO);
        BuildExecutionSession session = supervisor.registerSession(101L, 1L, 10L, "cnt-1");
        session.setSolveRef("solve-ref-test-record");

        ExecCreateCmd execCreateCmd = mock(ExecCreateCmd.class);
        ExecCreateCmdResponse execCreateResp = mock(ExecCreateCmdResponse.class);
        when(dockerClient.execCreateCmd("cnt-1")).thenReturn(execCreateCmd);
        when(execCreateCmd.withCmd(any(String[].class))).thenReturn(execCreateCmd);
        when(execCreateCmd.withAttachStdout(true)).thenReturn(execCreateCmd);
        when(execCreateCmd.withAttachStderr(true)).thenReturn(execCreateCmd);
        when(execCreateCmd.exec()).thenReturn(execCreateResp);
        when(execCreateResp.getId()).thenReturn("exec-purge-1");

        ExecStartCmd execStartCmd = mock(ExecStartCmd.class);
        when(dockerClient.execStartCmd("exec-purge-1")).thenReturn(execStartCmd);
        when(execStartCmd.exec(any())).thenReturn(mock(com.github.dockerjava.core.command.ExecStartResultCallback.class));

        // Purging record lease alone returns true for the CLI command dispatch
        boolean recordPurged = supervisor.purgeBuildRecordLease("cnt-1", "solve-ref-test-record");
        assertThat(recordPurged).isTrue();

        // INVARIANT: Purging the record lease DOES NOT terminate the worker or release concurrency slot!
        assertThat(session.isWorkerTerminated()).isFalse();
        assertThat(concurrencyLimiter.getActiveCount()).isEqualTo(1);
        assertThat(concurrencyLimiter.getAvailablePermits()).isEqualTo(2); // Still held!
    }
}

