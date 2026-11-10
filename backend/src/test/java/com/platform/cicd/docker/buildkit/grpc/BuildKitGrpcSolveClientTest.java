package com.platform.cicd.docker.buildkit.grpc;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.TopContainerCmd;
import com.github.dockerjava.api.command.TopContainerResponse;
import com.google.protobuf.InvalidProtocolBufferException;
import com.platform.cicd.docker.DockerService;
import com.platform.cicd.docker.buildkit.BuildKitProperties;
import com.platform.cicd.docker.buildkit.BuildKitSolveHandle;
import com.platform.cicd.docker.resource.*;
import io.grpc.*;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.ServerCalls;
import io.grpc.stub.StreamObserver;
import moby.buildkit.v1.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/**
 * Unit and integration tests for {@link BuildKitGrpcSolveClient} and official BuildKit Protobuf schemas.
 *
 * <p><strong>CRITICAL ARCHITECTURAL DISTINCTION:</strong>
 * This test suite uses official Protocol Buffers classes ({@link SolveRequest}, {@link SolveResponse},
 * {@link InfoRequest}, {@link InfoResponse}) derived from BuildKit v0.18.2 {@code control.proto}.
 *
 * <p>Tests verify protobuf wire serialization, method descriptor configuration, harmless
 * read-only RPC handshakes, client-side stream cancellation (HTTP/2 RST_STREAM semantics),
 * and isolation between concurrent Solve requests against {@code moby.buildkit.v1.Control/Solve}.
 *
 * <p>Testing client RPC cancellation does <em>NOT</em> prove daemon-side worker process
 * termination. As verified in Step 10.7.1.4.1 and Section 11 of the security architecture,
 * closing or cancelling a client gRPC RPC only stops graph dispatch; runc worker processes
 * already executing inside the BuildKit container require independent evidence before
 * termination can be confirmed.
 */
class BuildKitGrpcSolveClientTest {

    private String serverName;
    private Server inProcessServer;
    private ManagedChannel channel;
    private BuildKitGrpcSolveClient grpcClient;

    private final Map<String, ServerCallStreamObserver<SolveResponse>> activeServerObservers = new ConcurrentHashMap<>();
    private final Map<String, CountDownLatch> serverCancelLatches = new ConcurrentHashMap<>();
    private final Map<String, CountDownLatch> serverRequestLatches = new ConcurrentHashMap<>();

    @BeforeEach
    void setUp() throws IOException {
        serverName = InProcessServerBuilder.generateName();
        activeServerObservers.clear();
        serverCancelLatches.clear();
        serverRequestLatches.clear();

        // Implement moby.buildkit.v1.Control/Solve and Info on the fake in-process server
        ServerServiceDefinition controlService = ServerServiceDefinition.builder("moby.buildkit.v1.Control")
                .addMethod(BuildKitControlServiceGrpc.METHOD_SOLVE, ServerCalls.asyncUnaryCall(
                        (SolveRequest request, StreamObserver<SolveResponse> responseObserver) -> {
                            String ref = request.getRef();
                            ServerCallStreamObserver<SolveResponse> serverCallObserver =
                                    (ServerCallStreamObserver<SolveResponse>) responseObserver;

                            if (ref != null) {
                                activeServerObservers.put(ref, serverCallObserver);
                                CountDownLatch reqLatch = serverRequestLatches.get(ref);
                                if (reqLatch != null) {
                                    reqLatch.countDown();
                                }

                                serverCallObserver.setOnCancelHandler(() -> {
                                    CountDownLatch cancelLatch = serverCancelLatches.get(ref);
                                    if (cancelLatch != null) {
                                        cancelLatch.countDown();
                                    }
                                });
                            }
                        }
                ))
                .addMethod(BuildKitControlServiceGrpc.METHOD_INFO, ServerCalls.asyncUnaryCall(
                        (InfoRequest request, StreamObserver<InfoResponse> responseObserver) -> {
                            InfoResponse infoResponse = InfoResponse.newBuilder()
                                    .setBuildkitVersion(BuildkitVersion.newBuilder()
                                            .setPackage("github.com/moby/buildkit")
                                            .setVersion("v0.18.2")
                                            .setRevision("e4da654b1251f91e914fab18eba33743aefd7080")
                                            .build())
                                    .build();
                            responseObserver.onNext(infoResponse);
                            responseObserver.onCompleted();
                        }
                ))
                .addMethod(BuildKitControlServiceGrpc.METHOD_DISK_USAGE, ServerCalls.asyncUnaryCall(
                        (DiskUsageRequest request, StreamObserver<DiskUsageResponse> responseObserver) -> {
                            DiskUsageResponse duResponse = DiskUsageResponse.newBuilder()
                                    .addRecord(UsageRecord.newBuilder()
                                            .setID("rec-101")
                                            .setSize(1024L)
                                            .setDescription("cached layer")
                                            .build())
                                    .build();
                            responseObserver.onNext(duResponse);
                            responseObserver.onCompleted();
                        }
                ))
                .build();

        inProcessServer = InProcessServerBuilder.forName(serverName)
                .directExecutor()
                .addService(controlService)
                .build()
                .start();

        channel = InProcessChannelBuilder.forName(serverName)
                .directExecutor()
                .build();

        grpcClient = new BuildKitGrpcSolveClient(channel);
    }

    @AfterEach
    void tearDown() {
        if (channel != null) {
            channel.shutdownNow();
        }
        if (inProcessServer != null) {
            inProcessServer.shutdownNow();
        }
    }

    @Test
    @DisplayName("Protobuf Wire Serialization: Verify binary encoding and tag layout for SolveRequest")
    void shouldVerifyOfficialProtobufWireSerialization() throws Exception {
        SolveRequest request = SolveRequest.newBuilder()
                .setRef("solve-ref-101")
                .setSession("sess-token-101")
                .setFrontend("dockerfile.v0")
                .putFrontendAttrs("filename", "Dockerfile")
                .putFrontendAttrs("target", "prod")
                .addExporters(Exporter.newBuilder()
                        .setType("image")
                        .putAttrs("name", "local/test:latest")
                        .build())
                .build();

        byte[] serialized = request.toByteArray();
        assertThat(serialized).isNotEmpty();

        // Protobuf Tag validation:
        // Field 1 (Ref), wire type 2 (length-delimited): tag = (1 << 3) | 2 = 10 (0x0A)
        assertThat(serialized[0]).isEqualTo((byte) 0x0A);

        // Deserialize from protobuf binary wire bytes
        SolveRequest deserialized = SolveRequest.parseFrom(serialized);
        assertThat(deserialized.getRef()).isEqualTo("solve-ref-101");
        assertThat(deserialized.getSession()).isEqualTo("sess-token-101");
        assertThat(deserialized.getFrontend()).isEqualTo("dockerfile.v0");
        assertThat(deserialized.getFrontendAttrsMap()).containsEntry("filename", "Dockerfile");
        assertThat(deserialized.getFrontendAttrsMap()).containsEntry("target", "prod");
        assertThat(deserialized.getExportersCount()).isEqualTo(1);
        assertThat(deserialized.getExporters(0).getType()).isEqualTo("image");
    }

    @Test
    @DisplayName("Wire Incompatibility: Demonstrate that Jackson JSON is incompatible with protobuf wire parsing")
    void shouldDemonstrateJacksonJsonWireIncompatibility() {
        String jsonPayload = "{\"ref\":\"solve-ref-101\",\"session\":\"sess-token-101\"}";
        byte[] jsonBytes = jsonPayload.getBytes(StandardCharsets.UTF_8);

        // Protobuf expects binary tag 0x0A for field 1; JSON starts with '{' (0x7B)
        assertThatThrownBy(() -> SolveRequest.parseFrom(jsonBytes))
                .isInstanceOf(InvalidProtocolBufferException.class);
    }

    @Test
    @DisplayName("Harmless Read-Only RPC: Verify Info RPC protocol handshake")
    void shouldPerformHarmlessInfoRpcProtocolHandshake() throws Exception {
        InfoResponse info = grpcClient.getDaemonInfo(Duration.ofSeconds(2));
        assertThat(info).isNotNull();
        assertThat(info.getBuildkitVersion().getVersion()).isEqualTo("v0.18.2");
        assertThat(info.getBuildkitVersion().getPackage()).isEqualTo("github.com/moby/buildkit");
        assertThat(info.getBuildkitVersion().getRevision()).isEqualTo("e4da654b1251f91e914fab18eba33743aefd7080");
    }

    @Test
    @DisplayName("Harmless Read-Only RPC: Verify DiskUsage RPC protocol handshake")
    void shouldPerformHarmlessDiskUsageRpcProtocolHandshake() throws Exception {
        DiskUsageResponse du = grpcClient.getDiskUsage(Duration.ofSeconds(2));
        assertThat(du).isNotNull();
        assertThat(du.getRecordCount()).isEqualTo(1);
        assertThat(du.getRecord(0).getID()).isEqualTo("rec-101");
        assertThat(du.getRecord(0).getSize()).isEqualTo(1024L);
    }

    @Test
    @DisplayName("Protobuf Schema Completeness: Verify pb.Definition and all SolveRequest fields")
    void shouldVerifyPbDefinitionAndCompleteSolveRequestSchema() throws Exception {
        pb.Definition definition = pb.Definition.newBuilder()
                .addDef(com.google.protobuf.ByteString.copyFromUtf8("llb-op-bytes"))
                .putMetadata("op1", pb.OpMetadata.newBuilder().setDescription("compile step").build())
                .build();

        SolveRequest request = SolveRequest.newBuilder()
                .setRef("solve-def-101")
                .setDefinition(definition)
                .setSession("sess-def-101")
                .setFrontend("dockerfile.v0")
                .putFrontendAttrs("filename", "Dockerfile")
                .setCache(CacheOptions.newBuilder()
                        .addExports(CacheOptionsEntry.newBuilder().setType("inline").build())
                        .build())
                .putFrontendInputs("dockerfile", definition)
                .setInternal(false)
                .build();

        byte[] rawBytes = request.toByteArray();
        assertThat(rawBytes).isNotEmpty();

        SolveRequest parsed = SolveRequest.parseFrom(rawBytes);
        assertThat(parsed.getRef()).isEqualTo("solve-def-101");
        assertThat(parsed.hasDefinition()).isTrue();
        assertThat(parsed.getDefinition().getDef(0).toStringUtf8()).isEqualTo("llb-op-bytes");
        assertThat(parsed.getDefinition().getMetadataMap()).containsKey("op1");
        assertThat(parsed.getFrontendInputsMap()).containsKey("dockerfile");
        assertThat(parsed.getCache().getExports(0).getType()).isEqualTo("inline");
    }

    @Test
    @DisplayName("Should submit active moby.buildkit.v1.Control/Solve RPC and cancel in-flight request via gRPC context")
    void shouldSubmitAndCancelActiveSolveRpc() throws Exception {
        Long buildId = 101L;
        String solveRef = "solve-ref-101";
        serverRequestLatches.put(solveRef, new CountDownLatch(1));
        serverCancelLatches.put(solveRef, new CountDownLatch(1));

        BuildExecutionSession session = BuildExecutionSession.builder()
                .buildId(buildId)
                .userId(1L)
                .repositoryId(10L)
                .containerId("cnt-buildkit")
                .buildExecutionToken("token-101-uuid")
                .solveRef(solveRef)
                .startTime(Instant.now())
                .timeoutDuration(Duration.ofMinutes(15))
                .build();

        SolveRequest request = SolveRequest.newBuilder()
                .setRef(solveRef)
                .setSession("sess-token-101-uuid")
                .setFrontend("dockerfile.v0")
                .build();

        AtomicBoolean clientObserverError = new AtomicBoolean(false);
        AtomicReference<Throwable> observedError = new AtomicReference<>();
        CountDownLatch clientCloseLatch = new CountDownLatch(1);

        BuildKitSolveHandle handle = grpcClient.submitSolveRpc(session, request, new StreamObserver<>() {
            @Override
            public void onNext(SolveResponse value) {
            }

            @Override
            public void onError(Throwable t) {
                clientObserverError.set(true);
                observedError.set(t);
                clientCloseLatch.countDown();
            }

            @Override
            public void onCompleted() {
                clientCloseLatch.countDown();
            }
        });

        assertThat(handle).isNotNull();
        assertThat(handle.getBuildId()).isEqualTo(buildId);
        assertThat(handle.getSolveRef()).isEqualTo(solveRef);
        assertThat(session.getSolveHandle()).isSameAs(handle);

        // Verify request reached server
        assertThat(serverRequestLatches.get(solveRef).await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(grpcClient.isRpcActive(buildId)).isTrue();
        assertThat(handle.isClientTerminated()).isFalse();

        // Dispatch genuine gRPC solve cancellation
        boolean cancelled = grpcClient.cancelSolve(buildId, Duration.ofSeconds(2));

        assertThat(cancelled).isTrue();
        assertThat(handle.isClientTerminated()).isTrue();
        assertThat(grpcClient.isRpcActive(buildId)).isFalse();

        // Verify server-side cancellation handler was invoked via gRPC RST_STREAM
        assertThat(serverCancelLatches.get(solveRef).await(2, TimeUnit.SECONDS)).isTrue();

        // Verify client-side observer observed Status.CANCELLED
        assertThat(clientCloseLatch.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(clientObserverError.get()).isTrue();
        assertThat(observedError.get()).isInstanceOf(StatusRuntimeException.class);
        StatusRuntimeException sre = (StatusRuntimeException) observedError.get();
        assertThat(sre.getStatus().getCode()).isEqualTo(Status.Code.CANCELLED);
    }

    @Test
    @DisplayName("Should cancel one RPC without cancelling or affecting a concurrent RPC")
    void shouldCancelOneRpcWithoutAffectingConcurrentRpc() throws Exception {
        Long buildId1 = 101L;
        Long buildId2 = 102L;
        String solveRef1 = "solve-101";
        String solveRef2 = "solve-102";

        serverRequestLatches.put(solveRef1, new CountDownLatch(1));
        serverRequestLatches.put(solveRef2, new CountDownLatch(1));
        serverCancelLatches.put(solveRef1, new CountDownLatch(1));
        serverCancelLatches.put(solveRef2, new CountDownLatch(1));

        BuildExecutionSession session1 = BuildExecutionSession.builder()
                .buildId(buildId1)
                .userId(1L)
                .repositoryId(10L)
                .containerId("cnt-buildkit")
                .buildExecutionToken("token-101")
                .solveRef(solveRef1)
                .startTime(Instant.now())
                .timeoutDuration(Duration.ofMinutes(15))
                .build();

        BuildExecutionSession session2 = BuildExecutionSession.builder()
                .buildId(buildId2)
                .userId(2L)
                .repositoryId(20L)
                .containerId("cnt-buildkit")
                .buildExecutionToken("token-102")
                .solveRef(solveRef2)
                .startTime(Instant.now())
                .timeoutDuration(Duration.ofMinutes(15))
                .build();

        SolveRequest req1 = SolveRequest.newBuilder().setRef(solveRef1).setSession("sess-101").build();
        SolveRequest req2 = SolveRequest.newBuilder().setRef(solveRef2).setSession("sess-102").build();

        AtomicBoolean b1Cancelled = new AtomicBoolean(false);
        AtomicBoolean b2Completed = new AtomicBoolean(false);

        BuildKitSolveHandle handle1 = grpcClient.submitSolveRpc(session1, req1, new StreamObserver<>() {
            @Override
            public void onNext(SolveResponse value) {}
            @Override
            public void onError(Throwable t) {
                if (t instanceof StatusRuntimeException sre && sre.getStatus().getCode() == Status.Code.CANCELLED) {
                    b1Cancelled.set(true);
                }
            }
            @Override
            public void onCompleted() {}
        });

        BuildKitSolveHandle handle2 = grpcClient.submitSolveRpc(session2, req2, new StreamObserver<>() {
            @Override
            public void onNext(SolveResponse value) {}
            @Override
            public void onError(Throwable t) {}
            @Override
            public void onCompleted() {
                b2Completed.set(true);
            }
        });

        // Await both reaching server
        assertThat(serverRequestLatches.get(solveRef1).await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(serverRequestLatches.get(solveRef2).await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(grpcClient.getActiveRpcCount()).isEqualTo(2);

        // Cancel ONLY build 101
        boolean cancelled1 = grpcClient.cancelSolve(buildId1, Duration.ofSeconds(2));
        assertThat(cancelled1).isTrue();
        assertThat(serverCancelLatches.get(solveRef1).await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(handle1.isClientTerminated()).isTrue();
        assertThat(b1Cancelled.get()).isTrue();

        // Build 102 MUST remain completely active and unaffected!
        assertThat(grpcClient.isRpcActive(buildId2)).isTrue();
        assertThat(handle2.isClientTerminated()).isFalse();
        assertThat(serverCancelLatches.get(solveRef2).getCount()).isEqualTo(1); // Cancel was NOT called for build 102

        // Complete build 102 cleanly from server
        ServerCallStreamObserver<SolveResponse> obs2 = activeServerObservers.get(solveRef2);
        assertThat(obs2).isNotNull();
        obs2.onNext(SolveResponse.newBuilder().putExporterResponse("digest", "sha256:abc").build());
        obs2.onCompleted();

        // Verify build 102 completed cleanly
        assertThat(b2Completed.get()).isTrue();
        assertThat(handle2.isClientTerminated()).isTrue();
        assertThat(grpcClient.getActiveRpcCount()).isEqualTo(0);
    }

    @Test
    @DisplayName("RPC cancellation timeout in supervisor preserves workspace and concurrency slot")
    void shouldPreserveWorkspaceAndSlotWhenSolveClientTimesOut() {
        BuildConcurrencyLimiter limiter = new BuildConcurrencyLimiter(1);
        BuildKitProperties properties = new BuildKitProperties();
        properties.setContainerName("cnt-buildkit");
        DockerService dockerService = mock(DockerService.class);
        DockerClient dockerClient = mock(DockerClient.class);
        when(dockerService.isConnected()).thenReturn(true);

        BuildExecutionSupervisor supervisor = new BuildExecutionSupervisor(limiter, properties, dockerService, dockerClient);

        Long buildId = 104L;
        String containerId = "cnt-buildkit";
        limiter.acquireSlot(buildId, Duration.ZERO);

        BuildExecutionSession session = supervisor.registerSession(buildId, 1L, 10L, containerId);

        // Inspect container mock
        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspectResp = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
        when(dockerClient.inspectContainerCmd(containerId)).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspectResp);
        when(inspectResp.getState()).thenReturn(state);
        when(state.getRunning()).thenReturn(true);

        // Handle that refuses to terminate within timeout (simulating hung client)
        BuildKitSolveHandle hungHandle = new com.platform.cicd.docker.buildkit.DefaultBuildKitSolveHandle(
                buildId,
                "solve-104",
                "sess-token-104",
                timeout -> false // Failed to terminate within timeout
        );
        session.setSolveHandle(hungHandle);

        WorkerTerminationResult result = supervisor.terminateAndVerifyWorker(buildId, Duration.ofMillis(50));

        assertThat(result.isConfirmedTerminated()).isFalse();
        assertThat(result.canSafelyCleanWorkspace()).isFalse();
        assertThat(result.canSafelyReleaseConcurrencySlot()).isFalse();
        assertThat(result.getDetails()).contains("Solve client termination unconfirmed");
        assertThat(result.getDetails()).contains("Workspace and slot are preserved");

        // Workspace and slot must remain preserved
        assertThat(limiter.getUnconfirmedBuilds()).containsKey(buildId);
        assertThat(limiter.getActiveCount()).isEqualTo(0);
        assertThat(limiter.getUnconfirmedCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("RPC closure without worker process evidence remains unconfirmed, preserving workspace and slot")
    void shouldRemainUnconfirmedWhenRpcClosesWithoutWorkerEvidence() {
        BuildConcurrencyLimiter limiter = new BuildConcurrencyLimiter(1);
        BuildKitProperties properties = new BuildKitProperties();
        properties.setContainerName("cnt-buildkit");
        DockerService dockerService = mock(DockerService.class);
        DockerClient dockerClient = mock(DockerClient.class);
        when(dockerService.isConnected()).thenReturn(true);

        BuildExecutionSupervisor supervisor = new BuildExecutionSupervisor(limiter, properties, dockerService, dockerClient);

        Long buildId = 105L;
        String containerId = "cnt-buildkit";
        limiter.acquireSlot(buildId, Duration.ZERO);

        BuildExecutionSession session = supervisor.registerSession(buildId, 1L, 10L, containerId);

        // Inspect container mock - running container
        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspectResp = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);
        when(dockerClient.inspectContainerCmd(containerId)).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspectResp);
        when(inspectResp.getState()).thenReturn(state);
        when(state.getRunning()).thenReturn(true);

        // Top command - no worker processes running
        TopContainerCmd topCmd = mock(TopContainerCmd.class);
        TopContainerResponse topResp = mock(TopContainerResponse.class);
        when(dockerClient.topContainerCmd(containerId)).thenReturn(topCmd);
        when(topCmd.exec()).thenReturn(topResp);
        when(topResp.getProcesses()).thenReturn(new String[][]{});

        // Handle where RPC terminates cleanly
        BuildKitSolveHandle terminatedRpcHandle = new com.platform.cicd.docker.buildkit.DefaultBuildKitSolveHandle(
                buildId,
                "solve-105",
                "sess-token-105",
                timeout -> true // RPC closed cleanly
        );
        session.setSolveHandle(terminatedRpcHandle);
        // Do NOT register any process IDs for this session!

        WorkerTerminationResult result = supervisor.terminateAndVerifyWorker(buildId, Duration.ofMillis(100));

        // Step 10.7.1.4.1 Invariant: RPC closure does NOT prove worker termination
        assertThat(result.isConfirmedTerminated()).isFalse();
        assertThat(result.canSafelyCleanWorkspace()).isFalse();
        assertThat(result.canSafelyReleaseConcurrencySlot()).isFalse();
        assertThat(result.getDetails()).contains("Worker termination unconfirmed for build ID " + buildId);
        assertThat(result.getDetails()).contains("approximate process matching or global worker inactivity cannot prove solve termination");
        assertThat(result.getDetails()).contains("Preserving workspace and slot");

        // Slot remains retained as unconfirmed
        assertThat(limiter.getUnconfirmedBuilds()).containsKey(buildId);
        assertThat(limiter.getActiveCount()).isEqualTo(0);
        assertThat(limiter.getUnconfirmedCount()).isEqualTo(1);
    }

    @Test
    @DisplayName("In-process gRPC test verifies client-side stream cancellation but cannot prove daemon worker termination")
    void shouldAcknowledgeInProcessTestScopeLimitation() {
        // Explicit architectural verification:
        // Client-side gRPC stream cancellation dispatches HTTP/2 RST_STREAM.
        // In-process server simulates protocol handling, but does not execute Linux runc processes.
        // Therefore, supervisor safely rejects inferring worker termination from RPC closure alone.
        assertThat(grpcClient).isNotNull();
        assertThat(BuildKitControlServiceGrpc.SERVICE_NAME).isEqualTo("moby.buildkit.v1.Control");
        assertThat(BuildKitControlServiceGrpc.METHOD_SOLVE.getFullMethodName()).isEqualTo("moby.buildkit.v1.Control/Solve");
        assertThat(BuildKitControlServiceGrpc.METHOD_INFO.getFullMethodName()).isEqualTo("moby.buildkit.v1.Control/Info");
        assertThat(BuildKitControlServiceGrpc.METHOD_DISK_USAGE.getFullMethodName()).isEqualTo("moby.buildkit.v1.Control/DiskUsage");
    }

    @Test
    @DisplayName("Authenticated Proxy: Verify token authentication, method whitelisting, and unauthenticated rejection")
    void shouldVerifyAuthenticatedProxyAuthenticationAndRejection() throws Exception {
        String token = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        BuildKitAuthenticatedGrpcProxy proxy = new BuildKitAuthenticatedGrpcProxy(token, null, null);
        int proxyPort = proxy.start(0);
        assertThat(proxyPort).isGreaterThan(0);
        assertThat(proxy.isRunning()).isTrue();

        ManagedChannel authChannel = proxy.createAuthenticatedChannel();
        BuildKitGrpcSolveClient authClient = new BuildKitGrpcSolveClient(authChannel);

        try {
            // Authenticated client receives successful Info response
            InfoResponse info = authClient.getDaemonInfo(Duration.ofSeconds(2));
            assertThat(info).isNotNull();
            assertThat(info.getBuildkitVersion().getVersion()).isEqualTo("v0.18.2");

            // Unauthenticated client is rejected with UNAUTHENTICATED
            ManagedChannel unauthChannel = proxy.createUnauthenticatedChannel();
            BuildKitGrpcSolveClient unauthClient = new BuildKitGrpcSolveClient(unauthChannel);
            try {
                assertThatThrownBy(() -> unauthClient.getDaemonInfo(Duration.ofSeconds(2)))
                        .isInstanceOf(StatusRuntimeException.class)
                        .hasMessageContaining("UNAUTHENTICATED")
                        .hasMessageContaining("Missing proxy authentication token");
            } finally {
                unauthChannel.shutdownNow();
            }
        } finally {
            authChannel.shutdownNow();
            proxy.stop();
        }
    }

    @Test
    @DisplayName("Transport Error Handling: Unavailable daemon or connection failure returns UNAVAILABLE")
    void shouldHandleUnavailableDaemonGracefully() throws Exception {
        DockerClient mockDockerClient = mock(DockerClient.class);
        InspectContainerCmd mockInspectCmd = mock(InspectContainerCmd.class);
        when(mockDockerClient.inspectContainerCmd(anyString())).thenReturn(mockInspectCmd);
        when(mockInspectCmd.exec()).thenThrow(new RuntimeException("Container connection refused"));

        String token = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdee";
        BuildKitAuthenticatedGrpcProxy proxy = new BuildKitAuthenticatedGrpcProxy(token, mockDockerClient, null);
        int proxyPort = proxy.start(0);

        ManagedChannel channel = proxy.createAuthenticatedChannel();
        BuildKitGrpcSolveClient client = new BuildKitGrpcSolveClient(channel);

        try {
            assertThatThrownBy(() -> client.getDaemonInfo(Duration.ofSeconds(2)))
                    .isInstanceOf(StatusRuntimeException.class)
                    .hasMessageContaining("UNAVAILABLE");
        } finally {
            channel.shutdownNow();
            proxy.stop();
        }
    }
}
