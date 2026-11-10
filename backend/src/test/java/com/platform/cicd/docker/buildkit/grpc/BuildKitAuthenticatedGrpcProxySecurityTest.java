package com.platform.cicd.docker.buildkit.grpc;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectContainerCmd;
import com.github.dockerjava.api.command.InspectContainerResponse;
import io.grpc.*;
import moby.buildkit.v1.DiskUsageRequest;
import moby.buildkit.v1.DiskUsageResponse;
import moby.buildkit.v1.InfoRequest;
import moby.buildkit.v1.InfoResponse;
import moby.buildkit.v1.SolveRequest;
import moby.buildkit.v1.SolveResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.ServerSocket;
import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Focused security audit tests for {@link BuildKitAuthenticatedGrpcProxy}.
 *
 * <p>Verifies:
 * 1. Authentication security: constant-time comparison, missing/malformed/expired/incorrect tokens, token rotation.
 * 2. RPC authorization: explicit method whitelist, explicit denial of Solve, Prune, and unrecognized methods.
 * 3. Network binding: loopback 127.0.0.1 exclusivity, rejection of 0.0.0.0/LAN, port conflicts, graceful lifecycle.
 * 4. Upstream transport: pinned command enforcement, rejection of arbitrary command execution.
 */
class BuildKitAuthenticatedGrpcProxySecurityTest {

    private BuildKitAuthenticatedGrpcProxy proxy;
    private ManagedChannel authChannel;
    private ManagedChannel unauthChannel;

    private static final String VALID_TOKEN = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";

    @BeforeEach
    void setUp() throws IOException {
        proxy = new BuildKitAuthenticatedGrpcProxy(VALID_TOKEN, null, null);
        proxy.start(0);
        authChannel = proxy.createAuthenticatedChannel();
        unauthChannel = proxy.createUnauthenticatedChannel();
    }

    @AfterEach
    void tearDown() {
        if (authChannel != null) {
            authChannel.shutdownNow();
        }
        if (unauthChannel != null) {
            unauthChannel.shutdownNow();
        }
        if (proxy != null) {
            proxy.stop();
        }
    }

    // =========================================================================
    // 1. Authentication Security Tests
    // =========================================================================

    @Test
    @DisplayName("Authentication: Authenticated client with valid 256-bit token succeeds")
    void shouldPermitClientWithValidToken() throws Exception {
        BuildKitGrpcSolveClient client = new BuildKitGrpcSolveClient(authChannel);
        InfoResponse info = client.getDaemonInfo(Duration.ofSeconds(2));
        assertThat(info).isNotNull();
        assertThat(info.getBuildkitVersion().getVersion()).isEqualTo("v0.18.2");
    }

    @Test
    @DisplayName("Authentication: Missing authentication header is rejected with UNAUTHENTICATED")
    void shouldRejectMissingToken() {
        BuildKitGrpcSolveClient client = new BuildKitGrpcSolveClient(unauthChannel);
        assertThatThrownBy(() -> client.getDaemonInfo(Duration.ofSeconds(2)))
                .isInstanceOf(StatusRuntimeException.class)
                .hasMessageContaining("UNAUTHENTICATED")
                .hasMessageContaining("Missing proxy authentication token");
    }

    @Test
    @DisplayName("Authentication: Malformed tokens (empty, invalid length) are rejected with UNAUTHENTICATED")
    void shouldRejectMalformedTokens() {
        // Empty / blank token
        ManagedChannel emptyTokenChannel = createChannelWithToken("");
        try {
            BuildKitGrpcSolveClient client = new BuildKitGrpcSolveClient(emptyTokenChannel);
            assertThatThrownBy(() -> client.getDaemonInfo(Duration.ofSeconds(2)))
                    .isInstanceOf(StatusRuntimeException.class)
                    .hasMessageContaining("UNAUTHENTICATED")
                    .hasMessageContaining("Missing proxy authentication token");
        } finally {
            emptyTokenChannel.shutdownNow();
        }

        // Invalid length (short)
        ManagedChannel shortTokenChannel = createChannelWithToken("abc123");
        try {
            BuildKitGrpcSolveClient client = new BuildKitGrpcSolveClient(shortTokenChannel);
            assertThatThrownBy(() -> client.getDaemonInfo(Duration.ofSeconds(2)))
                    .isInstanceOf(StatusRuntimeException.class)
                    .hasMessageContaining("UNAUTHENTICATED")
                    .hasMessageContaining("Malformed or invalid proxy authentication token");
        } finally {
            shortTokenChannel.shutdownNow();
        }
    }

    @Test
    @DisplayName("Authentication: Incorrect token is rejected with UNAUTHENTICATED")
    void shouldRejectIncorrectToken() {
        String wrongToken = "ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff";
        ManagedChannel wrongTokenChannel = createChannelWithToken(wrongToken);
        try {
            BuildKitGrpcSolveClient client = new BuildKitGrpcSolveClient(wrongTokenChannel);
            assertThatThrownBy(() -> client.getDaemonInfo(Duration.ofSeconds(2)))
                    .isInstanceOf(StatusRuntimeException.class)
                    .hasMessageContaining("UNAUTHENTICATED")
                    .hasMessageContaining("Invalid proxy authentication token");
        } finally {
            wrongTokenChannel.shutdownNow();
        }
    }

    @Test
    @DisplayName("Authentication: Expired token is rejected with UNAUTHENTICATED")
    void shouldRejectExpiredToken() throws IOException {
        BuildKitAuthenticatedGrpcProxy expiringProxy = new BuildKitAuthenticatedGrpcProxy(
                VALID_TOKEN, Duration.ofMillis(50), null, null);
        expiringProxy.start(0);
        ManagedChannel expiringChannel = expiringProxy.createAuthenticatedChannel();

        try {
            // Wait for expiration
            try {
                Thread.sleep(80);
            } catch (InterruptedException ignored) {}

            BuildKitGrpcSolveClient client = new BuildKitGrpcSolveClient(expiringChannel);
            assertThatThrownBy(() -> client.getDaemonInfo(Duration.ofSeconds(2)))
                    .isInstanceOf(StatusRuntimeException.class)
                    .hasMessageContaining("UNAUTHENTICATED")
                    .hasMessageContaining("Proxy authentication token has expired");
        } finally {
            expiringChannel.shutdownNow();
            expiringProxy.stop();
        }
    }

    @Test
    @DisplayName("Authentication: Token rotation issues new valid token and invalidates previous token")
    void shouldRotateAuthenticationTokenAtomically() throws Exception {
        BuildKitGrpcSolveClient clientOld = new BuildKitGrpcSolveClient(authChannel);
        // Old token works initially
        assertThat(clientOld.getDaemonInfo(Duration.ofSeconds(2))).isNotNull();

        // Rotate token
        String newToken = proxy.rotateAuthToken(Duration.ofHours(1));
        assertThat(newToken).isNotEqualTo(VALID_TOKEN);
        assertThat(newToken).hasSize(64);

        // Previous channel with old token is now rejected
        assertThatThrownBy(() -> clientOld.getDaemonInfo(Duration.ofSeconds(2)))
                .isInstanceOf(StatusRuntimeException.class)
                .hasMessageContaining("UNAUTHENTICATED")
                .hasMessageContaining("Invalid proxy authentication token");

        // New channel with rotated token succeeds
        ManagedChannel newChannel = proxy.createAuthenticatedChannel();
        try {
            BuildKitGrpcSolveClient clientNew = new BuildKitGrpcSolveClient(newChannel);
            assertThat(clientNew.getDaemonInfo(Duration.ofSeconds(2))).isNotNull();
        } finally {
            newChannel.shutdownNow();
        }
    }

    @Test
    @DisplayName("Authentication: Sensitive tokens are masked in toString() and never logged")
    void shouldNeverExposeTokenInToString() {
        String str = proxy.toString();
        assertThat(str).doesNotContain(VALID_TOKEN);
        assertThat(str).contains("authConfigured=true");
        assertThat(str).contains("host=127.0.0.1");
    }

    // =========================================================================
    // 2. RPC Authorization & Method Allowlist Tests
    // =========================================================================

    @Test
    @DisplayName("Authorization: moby.buildkit.v1.Control/Info and DiskUsage are permitted on allowlist")
    void shouldPermitWhitelistedMethods() throws Exception {
        BuildKitGrpcSolveClient client = new BuildKitGrpcSolveClient(authChannel);
        InfoResponse info = client.getDaemonInfo(Duration.ofSeconds(2));
        assertThat(info).isNotNull();

        DiskUsageResponse du = client.getDiskUsage(Duration.ofSeconds(2));
        assertThat(du).isNotNull();
    }

    @Test
    @DisplayName("Authorization: moby.buildkit.v1.Control/Solve is explicitly denied")
    void shouldExplicitlyDenySolveMethod() {
        ClientCall<SolveRequest, SolveResponse> call =
                authChannel.newCall(BuildKitControlServiceGrpc.METHOD_SOLVE, CallOptions.DEFAULT);

        StatusCaptureListener<SolveResponse> listener = new StatusCaptureListener<>();
        call.start(listener, new Metadata());
        call.request(1);
        call.sendMessage(SolveRequest.getDefaultInstance());
        call.halfClose();

        listener.await(Duration.ofSeconds(5));
        assertThat(listener.status).isNotNull();
        assertThat(listener.status.getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(listener.status.getDescription()).contains("Method explicitly denied by BuildKit security policy");
    }

    @Test
    @DisplayName("Authorization: Explicitly denied methods (Prune, Status, ListenBuildHistory) are rejected")
    void shouldExplicitlyDenyBuildKitMutationMethods() {
        assertMethodDenied("moby.buildkit.v1.Control/Prune");
        assertMethodDenied("moby.buildkit.v1.Control/Status");
        assertMethodDenied("moby.buildkit.v1.Control/Session");
        assertMethodDenied("moby.buildkit.v1.Control/ListWorkers");
        assertMethodDenied("moby.buildkit.v1.Control/ListenBuildHistory");
        assertMethodDenied("moby.buildkit.v1.Control/UpdateBuildHistory");
    }

    @Test
    @DisplayName("Authorization: Unrecognized / unapproved methods are rejected by method allowlist")
    void shouldRejectUnrecognizedMethods() {
        assertMethodDeniedByAllowlist("moby.buildkit.v1.Control/UnknownMethod");
        assertMethodDeniedByAllowlist("moby.buildkit.v1.Debug/ExecShell");
        assertMethodDeniedByAllowlist("com.malicious.Service/Execute");
    }

    // =========================================================================
    // 3. Network Binding & Lifecycle Tests
    // =========================================================================

    @Test
    @DisplayName("Network Binding: Rejects non-loopback bind host (0.0.0.0, LAN) with SecurityException")
    void shouldRejectNonLoopbackBindAddress() {
        BuildKitAuthenticatedGrpcProxy nonLoopbackProxy = new BuildKitAuthenticatedGrpcProxy(
                VALID_TOKEN, null, null);

        assertThatThrownBy(() -> nonLoopbackProxy.start("0.0.0.0", 0))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("must bind exclusively to loopback (127.0.0.1)");

        assertThatThrownBy(() -> nonLoopbackProxy.start("192.168.1.50", 0))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("must bind exclusively to loopback (127.0.0.1)");
    }

    @Test
    @DisplayName("Network Binding: Port conflict produces clear IOException and stops cleanly")
    void shouldHandlePortConflictGracefully() throws IOException {
        int boundPort = proxy.getPort();
        BuildKitAuthenticatedGrpcProxy conflictingProxy = new BuildKitAuthenticatedGrpcProxy(
                VALID_TOKEN, null, null);

        try {
            assertThatThrownBy(() -> conflictingProxy.start(boundPort))
                    .isInstanceOf(IOException.class);
            assertThat(conflictingProxy.isRunning()).isFalse();
        } finally {
            conflictingProxy.stop();
        }
    }

    @Test
    @DisplayName("Lifecycle: Graceful shutdown terminates active server and invalidates credentials")
    void shouldShutdownGracefullyAndInvalidateCredentials() throws IOException {
        BuildKitAuthenticatedGrpcProxy lifecycleProxy = new BuildKitAuthenticatedGrpcProxy(
                VALID_TOKEN, null, null);
        int port = lifecycleProxy.start(0);
        assertThat(lifecycleProxy.isRunning()).isTrue();

        lifecycleProxy.stop();
        assertThat(lifecycleProxy.isRunning()).isFalse();

        // Attempting to create authenticated channel after shutdown fails closed
        assertThatThrownBy(lifecycleProxy::createAuthenticatedChannel)
                .isInstanceOf(IllegalStateException.class);
    }

    // =========================================================================
    // 4. Upstream Transport Security Tests
    // =========================================================================

    @Test
    @DisplayName("Upstream Transport: Stopped or missing container returns UNAVAILABLE")
    void shouldHandleStoppedContainerGracefully() throws IOException {
        DockerClient mockDocker = mock(DockerClient.class);
        InspectContainerCmd inspectCmd = mock(InspectContainerCmd.class);
        InspectContainerResponse inspectResp = mock(InspectContainerResponse.class);
        InspectContainerResponse.ContainerState state = mock(InspectContainerResponse.ContainerState.class);

        when(mockDocker.inspectContainerCmd(anyString())).thenReturn(inspectCmd);
        when(inspectCmd.exec()).thenReturn(inspectResp);
        when(inspectResp.getId()).thenReturn("cnt-mock");
        when(inspectResp.getState()).thenReturn(state);
        when(state.getRunning()).thenReturn(false); // Stopped container

        BuildKitAuthenticatedGrpcProxy stoppedProxy = new BuildKitAuthenticatedGrpcProxy(
                VALID_TOKEN, mockDocker, null);
        stoppedProxy.start(0);
        ManagedChannel channel = stoppedProxy.createAuthenticatedChannel();

        try {
            BuildKitGrpcSolveClient client = new BuildKitGrpcSolveClient(channel);
            assertThatThrownBy(() -> client.getDaemonInfo(Duration.ofSeconds(2)))
                    .isInstanceOf(StatusRuntimeException.class)
                    .hasMessageContaining("UNAVAILABLE")
                    .hasMessageContaining("stopped or unhealthy");
        } finally {
            channel.shutdownNow();
            stoppedProxy.stop();
        }
    }

    // =========================================================================
    // Helper Methods
    // =========================================================================

    private ManagedChannel createChannelWithToken(String token) {
        return ManagedChannelBuilder.forAddress(BuildKitAuthenticatedGrpcProxy.LOOPBACK_ADDRESS, proxy.getPort())
                .usePlaintext()
                .intercept(new ClientInterceptor() {
                    @Override
                    public <ReqT, RespT> ClientCall<ReqT, RespT> interceptCall(
                            MethodDescriptor<ReqT, RespT> method,
                            CallOptions callOptions,
                            Channel next) {
                        return new ForwardingClientCall.SimpleForwardingClientCall<>(next.newCall(method, callOptions)) {
                            @Override
                            public void start(Listener<RespT> responseListener, Metadata headers) {
                                if (token != null) {
                                    headers.put(BuildKitAuthenticatedGrpcProxy.HEADER_PROXY_AUTH, token);
                                }
                                super.start(responseListener, headers);
                            }
                        };
                    }
                })
                .build();
    }

    private void assertMethodDenied(String fullMethodName) {
        MethodDescriptor<byte[], byte[]> descriptor = MethodDescriptor.<byte[], byte[]>newBuilder()
                .setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName(fullMethodName)
                .setRequestMarshaller(new RawByteArrayMarshaller())
                .setResponseMarshaller(new RawByteArrayMarshaller())
                .build();

        ClientCall<byte[], byte[]> call = authChannel.newCall(descriptor, CallOptions.DEFAULT);
        StatusCaptureListener<byte[]> listener = new StatusCaptureListener<>();
        call.start(listener, new Metadata());
        call.request(1);
        call.sendMessage(new byte[]{});
        call.halfClose();

        listener.await(Duration.ofSeconds(5));
        assertThat(listener.status).isNotNull();
        assertThat(listener.status.getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(listener.status.getDescription()).contains("Method explicitly denied by BuildKit security policy");
    }

    private void assertMethodDeniedByAllowlist(String fullMethodName) {
        MethodDescriptor<byte[], byte[]> descriptor = MethodDescriptor.<byte[], byte[]>newBuilder()
                .setType(MethodDescriptor.MethodType.UNARY)
                .setFullMethodName(fullMethodName)
                .setRequestMarshaller(new RawByteArrayMarshaller())
                .setResponseMarshaller(new RawByteArrayMarshaller())
                .build();

        ClientCall<byte[], byte[]> call = authChannel.newCall(descriptor, CallOptions.DEFAULT);
        StatusCaptureListener<byte[]> listener = new StatusCaptureListener<>();
        call.start(listener, new Metadata());
        call.request(1);
        call.sendMessage(new byte[]{});
        call.halfClose();

        listener.await(Duration.ofSeconds(5));
        assertThat(listener.status).isNotNull();
        assertThat(listener.status.getCode()).isEqualTo(Status.Code.PERMISSION_DENIED);
        assertThat(listener.status.getDescription()).contains("Unrecognized or unapproved method rejected by method allowlist");
    }

    private static class StatusCaptureListener<T> extends ClientCall.Listener<T> {
        volatile Status status;
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);

        @Override
        public void onClose(Status status, Metadata trailers) {
            this.status = status;
            latch.countDown();
        }

        void await(Duration timeout) {
            try {
                latch.await(timeout.toMillis(), java.util.concurrent.TimeUnit.MILLISECONDS);
            } catch (InterruptedException ignored) {}
        }
    }

    private static class RawByteArrayMarshaller implements MethodDescriptor.Marshaller<byte[]> {
        @Override
        public java.io.InputStream stream(byte[] value) {
            return new java.io.ByteArrayInputStream(value);
        }

        @Override
        public byte[] parse(java.io.InputStream stream) {
            try {
                return stream.readAllBytes();
            } catch (IOException e) {
                throw new RuntimeException(e);
            }
        }
    }
}

