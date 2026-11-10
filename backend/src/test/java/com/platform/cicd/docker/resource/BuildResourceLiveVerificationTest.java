package com.platform.cicd.docker.resource;

import com.github.dockerjava.api.DockerClient;
import com.platform.cicd.docker.DockerConfiguration;
import com.platform.cicd.docker.DockerProperties;
import com.platform.cicd.docker.DockerService;
import com.platform.cicd.docker.builder.DockerBuilderProperties;
import com.platform.cicd.docker.buildkit.BuildKitProperties;
import com.platform.cicd.docker.buildkit.BuildKitRuntimeManager;
import com.platform.cicd.docker.buildkit.BuildKitRuntimeStatus;
import com.platform.cicd.docker.buildkit.grpc.BuildKitAuthenticatedGrpcProxy;
import com.platform.cicd.docker.buildkit.grpc.BuildKitControlServiceGrpc;
import com.platform.cicd.docker.buildkit.grpc.BuildKitGrpcSolveClient;
import io.grpc.ManagedChannel;
import moby.buildkit.v1.DiskUsageResponse;
import moby.buildkit.v1.InfoResponse;
import com.platform.cicd.docker.network.BuildNetworkEgressProperties;
import com.platform.cicd.docker.network.BuildNetworkEgressValidator;
import com.platform.cicd.docker.network.BuildNetworkManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Live verification test for cgroup v2 resource enforcement against the
 * running Rootless BuildKit daemon container on Docker Desktop WSL2.
 */
class BuildResourceLiveVerificationTest {

    private static final Logger log = LoggerFactory.getLogger(BuildResourceLiveVerificationTest.class);

    private DockerClient dockerClient;
    private DockerService dockerService;
    private BuildKitProperties buildKitProperties;
    private DockerBuilderProperties builderProperties;
    private BuildKitRuntimeManager runtimeManager;
    private BuildResourceEnforcementService enforcementService;
    private BuildConcurrencyLimiter concurrencyLimiter;
    private boolean isDockerAvailable;

    @BeforeEach
    void setUp() {
        DockerProperties dockerProperties = new DockerProperties();
        dockerProperties.setEnabled(true);
        dockerProperties.setConnectTimeoutMs(3000);
        dockerProperties.setResponseTimeoutMs(10000);

        try {
            DockerConfiguration dockerConfig = new DockerConfiguration(dockerProperties);
            this.dockerClient = dockerConfig.dockerClient();
            this.dockerService = new DockerService(dockerClient, dockerProperties);
            this.isDockerAvailable = dockerService.isConnected();
        } catch (Exception e) {
            log.warn("DockerClient could not connect to local Docker Engine: {}", e.getMessage());
            this.dockerService = new DockerService(null, dockerProperties);
            this.isDockerAvailable = false;
        }

        buildKitProperties = new BuildKitProperties();
        buildKitProperties.setEnabled(true);
        buildKitProperties.setRootless(true);
        buildKitProperties.setImage("moby/buildkit:v0.18.2-rootless");
        buildKitProperties.setImageDigest("sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593");
        buildKitProperties.setContainerName("cicd-buildkit-rootless");
        buildKitProperties.setNetwork("cicd-build-net");
        buildKitProperties.setSeccompProfile("unconfined");
        buildKitProperties.setAllowUnconfinedSecurity(true);
        buildKitProperties.setCpuLimit(2.0);
        buildKitProperties.setMemoryLimitMb(2048);
        buildKitProperties.setMemorySwapLimitMb(2048);
        buildKitProperties.setPidsLimit(512);
        buildKitProperties.setTimeoutSeconds(900);
        buildKitProperties.setMaxConcurrentBuilds(3);

        builderProperties = new DockerBuilderProperties();
        builderProperties.setCpuLimit(2.0);
        builderProperties.setMemoryLimitMb(2048);
        builderProperties.setMemorySwapLimitMb(2048);
        builderProperties.setPidsLimit(512);
        builderProperties.setDiskLimitMb(10240);

        BuildNetworkEgressProperties egressProperties = new BuildNetworkEgressProperties();
        egressProperties.setNetworkName("cicd-build-net");
        egressProperties.setAllowIncompleteControlsInDev(true);
        BuildNetworkEgressValidator egressValidator = new BuildNetworkEgressValidator(egressProperties);
        BuildNetworkManager networkManager = new BuildNetworkManager(egressProperties, dockerService, dockerClient, egressValidator);

        runtimeManager = new BuildKitRuntimeManager(dockerClient, dockerService, buildKitProperties, networkManager);

        concurrencyLimiter = new BuildConcurrencyLimiter(3);
        enforcementService = new BuildResourceEnforcementService(
                buildKitProperties, builderProperties, dockerService, dockerClient, concurrencyLimiter);
    }

    @AfterEach
    void tearDown() {
        if (runtimeManager != null && isDockerAvailable) {
            try {
                runtimeManager.stopRuntime();
            } catch (Exception ignored) {
            }
        }
    }

    @Test
    @DisplayName("Live Resource Enforcement: Audit cgroup v2 controllers and verify kernel limits inside BuildKit container")
    void shouldAuditLiveCgroupsAndVerifyEnforcement() throws Exception {
        assumeTrue(isDockerAvailable, "Docker daemon must be connected for live resource enforcement audit");

        // 1. Ensure Rootless BuildKit runtime container is running
        BuildKitRuntimeStatus status = runtimeManager.ensureRuntimeStarted();
        assertThat(status.getState()).isEqualTo("RUNNING");
        String containerId = status.getContainerId();
        assertThat(containerId).isNotNull();

        // 2. Perform live cgroup v2 audit inside the container
        BuildResourceAuditReport report = enforcementService.auditContainerCgroups(containerId);
        log.info("Live Resource Audit Report: containerId={}, cgroupVersion={}, cgroupDriver={}, readOnlyMount={}",
                report.getContainerId(), report.getCgroupVersion(), report.getCgroupDriver(), report.isCgroupMountReadOnly());

        for (BuildResourceControlStatus control : report.getControls().values()) {
            log.info("  - Control [{}]: state={}, cgroupValue='{}', details={}",
                    control.getType(), control.getState(), control.getCgroupOrSystemValue(), control.getDetails());
        }

        // 3. Verify cgroup v2 architecture properties
        assertThat(report.getCgroupVersion()).contains("cgroup v2");
        assertThat(report.isCgroupMountReadOnly()).isTrue();

        // 4. Verify that CPU bandwidth (CFS quota), memory, PIDs, timeout, and concurrency are ENFORCEMENT_VERIFIED
        BuildResourceControlStatus cpuControl = report.getControl(BuildResourceLimitType.CPU_BANDWIDTH);
        assertThat(cpuControl.getState()).isEqualTo(ResourceEnforcementState.ENFORCEMENT_VERIFIED);
        assertThat(cpuControl.getCgroupOrSystemValue()).startsWith("200000 100000");

        BuildResourceControlStatus memControl = report.getControl(BuildResourceLimitType.MEMORY_LIMIT);
        assertThat(memControl.getState()).isEqualTo(ResourceEnforcementState.ENFORCEMENT_VERIFIED);
        assertThat(memControl.getCgroupOrSystemValue()).isEqualTo("2147483648");

        BuildResourceControlStatus swapControl = report.getControl(BuildResourceLimitType.MEMORY_SWAP_LIMIT);
        assertThat(swapControl.getState()).isEqualTo(ResourceEnforcementState.ENFORCEMENT_VERIFIED);
        assertThat(swapControl.getCgroupOrSystemValue()).isEqualTo("0");
        assertThat(swapControl.getConfiguredValue()).contains("0 MB (swap disabled");
        assertThat(swapControl.getDetails()).contains("Swap strictly disabled");

        BuildResourceControlStatus pidsControl = report.getControl(BuildResourceLimitType.PID_LIMIT);
        assertThat(pidsControl.getState()).isEqualTo(ResourceEnforcementState.ENFORCEMENT_VERIFIED);
        assertThat(pidsControl.getCgroupOrSystemValue()).isEqualTo("512");

        BuildResourceControlStatus timeoutControl = report.getControl(BuildResourceLimitType.EXECUTION_TIMEOUT);
        assertThat(timeoutControl.getState()).isEqualTo(ResourceEnforcementState.ENFORCEMENT_VERIFIED);

        BuildResourceControlStatus concurrencyControl = report.getControl(BuildResourceLimitType.BUILD_CONCURRENCY);
        assertThat(concurrencyControl.getState()).isEqualTo(ResourceEnforcementState.ENFORCEMENT_VERIFIED);

        BuildResourceControlStatus diskControl = report.getControl(BuildResourceLimitType.DISK_QUOTA);
        assertThat(diskControl.getState()).isEqualTo(ResourceEnforcementState.CONFIGURED_ONLY);

        // 5. Test concurrency slot acquisition, unconfirmed retention, and recovery
        concurrencyLimiter.acquireSlot(9999L, Duration.ofSeconds(1));
        assertThat(concurrencyLimiter.getActiveCount()).isEqualTo(1);
        concurrencyLimiter.retainSlotUnconfirmed(9999L, "Testing unconfirmed retention");
        assertThat(concurrencyLimiter.getUnconfirmedCount()).isEqualTo(1);
        concurrencyLimiter.recoverUnconfirmedSlot(9999L, "Verified clean in test");
        assertThat(concurrencyLimiter.getUnconfirmedCount()).isEqualTo(0);

        // 6. Live verification of cgroup v2 process membership and memory.events
        String cgroupProcs = runtimeManager.executeContainerProbe(containerId, new String[]{"cat", "/sys/fs/cgroup/cgroup.procs"});
        log.info("Live cgroup.procs in BuildKit container: {}", cgroupProcs.replace("\n", " "));
        assertThat(cgroupProcs).contains("1"); // RootlessKit (PID 1) is in container cgroup root

        String memEvents = runtimeManager.executeContainerProbe(containerId, new String[]{"cat", "/sys/fs/cgroup/memory.events"});
        log.info("Live memory.events in BuildKit container:\n{}", memEvents);
        assertThat(memEvents).contains("oom_kill");
        assertThat(BuildResourceEnforcementService.parseCgroupOomCount(memEvents)).isGreaterThanOrEqualTo(0L);

        // 7. Verify supervisor worker process detection finds no rogue workers on idle container
        BuildExecutionSupervisor supervisor = new BuildExecutionSupervisor(
                concurrencyLimiter, buildKitProperties, dockerService, dockerClient);
        var workers = supervisor.findWorkerPidsForBuild(containerId, 9999L);
        assertThat(workers).isEmpty();

        // 8. Live Solve Client Cancellation & Worker Termination Audit (Step 10.7.1.4.1)
        com.platform.cicd.docker.buildkit.DefaultBuildKitSolveClient solveClient =
                new com.platform.cicd.docker.buildkit.DefaultBuildKitSolveClient();
        try {
            concurrencyLimiter.acquireSlot(8888L, Duration.ofSeconds(1));
            BuildExecutionSession session8888 = supervisor.registerSession(8888L, 1L, 10L, containerId);

            java.util.concurrent.CountDownLatch taskStarted = new java.util.concurrent.CountDownLatch(1);
            var solveHandle = solveClient.submitSolve(session8888, () -> {
                taskStarted.countDown();
                try {
                    Thread.sleep(10000); // Harmless in-flight task simulation
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });

            boolean started = taskStarted.await(3, java.util.concurrent.TimeUnit.SECONDS);
            assertThat(started).isTrue();
            assertThat(solveClient.isSolveActive(8888L)).isTrue();
            boolean clientCancelled = solveClient.cancelSolve(8888L, Duration.ofSeconds(2));
            assertThat(clientCancelled).isTrue();
            assertThat(solveHandle.isClientTerminated()).isTrue();
            assertThat(solveClient.isSolveActive(8888L)).isFalse();

            // When supervisor verifies termination on a live running shared container without registered PIDs,
            // it MUST reject approximate matching and retain TERMINATION_UNCONFIRMED!
            WorkerTerminationResult termResult = supervisor.terminateAndVerifyWorker(8888L, Duration.ofMillis(100));
            assertThat(termResult.isConfirmedTerminated()).isFalse();
            assertThat(termResult.getStatus()).isEqualTo("TERMINATION_UNCONFIRMED");
            assertThat(termResult.canSafelyCleanWorkspace()).isFalse();
            assertThat(concurrencyLimiter.getUnconfirmedCount()).isEqualTo(1);

            concurrencyLimiter.recoverUnconfirmedSlot(8888L, "Live audit completed");
            assertThat(concurrencyLimiter.getUnconfirmedCount()).isEqualTo(0);

            // 9. Live Protocol Handshake and Transport Inspection (Step 10.7.1.4.3)
            // Harmless probe of BuildKit daemon diagnostic interface via Control/Info
            String buildkitInfo = runtimeManager.executeContainerProbe(containerId, new String[]{"buildctl", "debug", "info"});
            log.info("Live BuildKit debug info (moby.buildkit.v1.Control/Info): {}", buildkitInfo.trim());
            assertThat(buildkitInfo).contains("v0.18.2");

            // Harmless probe of BuildKit daemon disk usage via Control/DiskUsage
            String diskUsageInfo = runtimeManager.executeContainerProbe(containerId, new String[]{"buildctl", "du"});
            log.info("Live BuildKit disk usage (moby.buildkit.v1.Control/DiskUsage):\n{}", diskUsageInfo.trim());
            assertThat(diskUsageInfo).contains("Total:");

            // Verify actual daemon socket and transport configuration
            String socketProbe = runtimeManager.executeContainerProbe(containerId, new String[]{"sh", "-c", "ls -l /run/user/1000/buildkit/buildkitd.sock"});
            log.info("Live BuildKit daemon socket probe: {}", socketProbe.trim());
            assertThat(socketProbe).contains("buildkitd.sock");

            // Protobuf binary wire compatibility verification
            moby.buildkit.v1.SolveRequest sampleRequest = moby.buildkit.v1.SolveRequest.newBuilder()
                    .setRef("solve-live-audit")
                    .setSession("sess-live-audit")
                    .setFrontend("dockerfile.v0")
                    .build();
            byte[] rawWireBytes = sampleRequest.toByteArray();
            assertThat(rawWireBytes).isNotEmpty();
            assertThat(rawWireBytes[0]).isEqualTo((byte) 0x0A); // Tag 1 (Ref), length-delimited
            moby.buildkit.v1.SolveRequest parsedFromWire = moby.buildkit.v1.SolveRequest.parseFrom(rawWireBytes);
            assertThat(parsedFromWire.getRef()).isEqualTo("solve-live-audit");
            assertThat(parsedFromWire.getSession()).isEqualTo("sess-live-audit");

            // 10. Actual Java gRPC Communication via Authenticated Loopback Proxy (Step 10.7.1.4.4)
            // Starts dedicated authenticated proxy on 127.0.0.1, requiring token authentication
            BuildKitAuthenticatedGrpcProxy grpcProxy = new BuildKitAuthenticatedGrpcProxy(dockerClient, buildKitProperties);
            int proxyPort = grpcProxy.start(0);
            assertThat(proxyPort).isGreaterThan(0);
            log.info("Live Authenticated gRPC Proxy started on 127.0.0.1:{}", proxyPort);

            ManagedChannel authChannel = grpcProxy.createAuthenticatedChannel();
            BuildKitGrpcSolveClient liveGrpcClient = new BuildKitGrpcSolveClient(authChannel);

            try {
                // Execute harmless read-only Control/Info RPC from Java application
                InfoResponse infoResp = liveGrpcClient.getDaemonInfo(Duration.ofSeconds(5));
                assertThat(infoResp).isNotNull();
                assertThat(infoResp.getBuildkitVersion().getPackage()).isEqualTo("github.com/moby/buildkit");
                assertThat(infoResp.getBuildkitVersion().getVersion()).isEqualTo("v0.18.2");
                assertThat(infoResp.getBuildkitVersion().getRevision()).isEqualTo("e4da654b1251f91e914fab18eba33743aefd7080");

                log.info("Live Java-side gRPC Control/Info RPC verified: endpoint=127.0.0.1:{}, method={}, package={}, version={}, revision={}",
                        proxyPort, BuildKitControlServiceGrpc.METHOD_INFO.getFullMethodName(),
                        infoResp.getBuildkitVersion().getPackage(),
                        infoResp.getBuildkitVersion().getVersion(),
                        infoResp.getBuildkitVersion().getRevision());

                // Execute harmless read-only Control/DiskUsage RPC from Java application
                DiskUsageResponse duResp = liveGrpcClient.getDiskUsage(Duration.ofSeconds(5));
                assertThat(duResp).isNotNull();
                log.info("Live Java-side gRPC Control/DiskUsage RPC verified: endpoint=127.0.0.1:{}, method={}, recordCount={}",
                        proxyPort, BuildKitControlServiceGrpc.METHOD_DISK_USAGE.getFullMethodName(),
                        duResp.getRecordCount());

                // Test unauthenticated access rejection
                ManagedChannel unauthChannel = grpcProxy.createUnauthenticatedChannel();
                BuildKitGrpcSolveClient unauthClient = new BuildKitGrpcSolveClient(unauthChannel);
                try {
                    unauthClient.getDaemonInfo(Duration.ofSeconds(2));
                    org.junit.jupiter.api.Assertions.fail("Expected unauthenticated call to fail");
                } catch (Exception e) {
                    assertThat(e).hasMessageContaining("UNAUTHENTICATED");
                    log.info("Verified unauthenticated gRPC connection rejection: {}", e.getMessage());
                } finally {
                    unauthChannel.shutdownNow();
                }
            } finally {
                authChannel.shutdownNow();
                grpcProxy.stop();
            }
        } finally {
            solveClient.shutdown();
        }

        log.info("Live cgroup v2 enforcement audit completed successfully: all mandatory hardware limits verified");
    }
}
