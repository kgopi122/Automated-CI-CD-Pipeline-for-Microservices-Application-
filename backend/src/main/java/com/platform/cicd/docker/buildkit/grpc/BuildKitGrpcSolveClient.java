package com.platform.cicd.docker.buildkit.grpc;

import com.platform.cicd.docker.buildkit.BuildKitSolveClient;
import com.platform.cicd.docker.buildkit.BuildKitSolveHandle;
import com.platform.cicd.docker.buildkit.CancellableSolveTask;
import com.platform.cicd.docker.buildkit.DefaultBuildKitSolveHandle;
import com.platform.cicd.docker.resource.BuildAdmissionGate;
import com.platform.cicd.docker.resource.BuildExecutionSession;
import io.grpc.*;
import io.grpc.stub.StreamObserver;
import jakarta.annotation.Nullable;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import moby.buildkit.v1.DiskUsageRequest;
import moby.buildkit.v1.DiskUsageResponse;
import moby.buildkit.v1.InfoRequest;
import moby.buildkit.v1.InfoResponse;
import moby.buildkit.v1.SolveRequest;
import moby.buildkit.v1.SolveResponse;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Concrete client for executing and cancelling BuildKit gRPC Solve operations
 * against moby.buildkit.v1.Control/Solve using official Protocol Buffers message classes.
 *
 * <p><strong>ARCHITECTURAL PROTOCOL GUARANTEE:</strong>
 * Request and response payloads use official {@link SolveRequest} and {@link SolveResponse}
 * protobuf types generated directly from BuildKit v0.18.2 {@code control.proto}.
 * Platform-specific correlation metadata (such as internal build ID) is kept strictly
 * outside the official protobuf schema, passed via standard gRPC headers ({@code x-cicd-build-id})
 * and client-side handle mappings.
 *
 * <p>Cancelling an active solve dispatches native gRPC stream cancellation (HTTP/2 RST_STREAM)
 * rather than relying on Java thread interruption.
 */
@Service
@Slf4j
public class BuildKitGrpcSolveClient implements BuildKitSolveClient {

    public static final Metadata.Key<String> HEADER_BUILD_ID =
            Metadata.Key.of("x-cicd-build-id", Metadata.ASCII_STRING_MARSHALLER);

    private final Channel channel;
    @Nullable
    private final BuildAdmissionGate admissionGate;
    private final Map<Long, ActiveGrpcCall> activeCalls = new ConcurrentHashMap<>();

    public BuildKitGrpcSolveClient(@Nullable Channel channel, @Nullable BuildAdmissionGate admissionGate) {
        this.channel = channel;
        this.admissionGate = admissionGate;
    }

    public BuildKitGrpcSolveClient(@Nullable Channel channel) {
        this(channel, null);
    }

    public BuildKitGrpcSolveClient() {
        this(null, null);
    }

    /**
     * Submits an active Solve RPC to the BuildKit daemon using official protobuf message payload.
     *
     * @param session build execution session
     * @param request official BuildKit protobuf SolveRequest
     * @param responseObserver observer for RPC responses
     * @return active BuildKitSolveHandle managing the gRPC call lifecycle
     */
    public BuildKitSolveHandle submitSolveRpc(
            BuildExecutionSession session,
            SolveRequest request,
            @Nullable StreamObserver<SolveResponse> responseObserver) {

        if (session == null || session.getBuildId() == null) {
            throw new IllegalArgumentException("Execution session and buildId cannot be null");
        }
        if (channel == null) {
            throw new IllegalStateException("gRPC Channel is not configured; cannot invoke moby.buildkit.v1.Control/Solve");
        }

        Long buildId = session.getBuildId();
        if (admissionGate != null) {
            admissionGate.checkAdmission("grpc-solve-build-" + buildId);
        }
        String solveRef = (request.getRef() != null && !request.getRef().isBlank())
                ? request.getRef()
                : (session.getSolveRef() != null ? session.getSolveRef() : "solve-" + buildId);
        String clientSessionId = (request.getSession() != null && !request.getSession().isBlank())
                ? request.getSession()
                : (session.getBuildExecutionToken() != null
                        ? "sess-" + session.getBuildExecutionToken()
                        : "sess-" + buildId + "-" + System.currentTimeMillis());

        Context.CancellableContext cancellableContext = Context.current().withCancellation();
        ClientCall<SolveRequest, SolveResponse> clientCall =
                channel.newCall(BuildKitControlServiceGrpc.METHOD_SOLVE, CallOptions.DEFAULT);

        ActiveGrpcCall activeCall = new ActiveGrpcCall(buildId, solveRef, clientSessionId, clientCall, cancellableContext);

        DefaultBuildKitSolveHandle handle = new DefaultBuildKitSolveHandle(
                buildId,
                solveRef,
                clientSessionId,
                timeout -> {
                    activeCall.cancelRpc("Solve cancelled by platform supervisor", timeout);
                    return activeCall.isClosed();
                }
        );

        activeCall.setHandle(handle);
        activeCalls.put(buildId, activeCall);
        session.setSolveHandle(handle);

        log.info("Starting moby.buildkit.v1.Control/Solve protobuf RPC for build ID {} (solveRef: {}, clientSessionId: {})",
                buildId, solveRef, clientSessionId);

        // Metadata correlation header: Keep platform buildId outside protobuf payload
        Metadata headers = new Metadata();
        headers.put(HEADER_BUILD_ID, String.valueOf(buildId));

        // Execute the call under the cancellable gRPC context
        cancellableContext.run(() -> {
            clientCall.start(new ClientCall.Listener<>() {
                @Override
                public void onHeaders(Metadata responseHeaders) {
                    log.debug("Received headers for solve RPC build ID {}: {}", buildId, responseHeaders);
                }

                @Override
                public void onMessage(SolveResponse message) {
                    log.debug("Received solve response message for build ID {}", buildId);
                    if (responseObserver != null) {
                        responseObserver.onNext(message);
                    }
                }

                @Override
                public void onClose(Status status, Metadata trailers) {
                    activeCall.recordClosed(status);
                    if (activeCall.getHandle() instanceof DefaultBuildKitSolveHandle defaultHandle) {
                        defaultHandle.markTerminated();
                    } else if (activeCall.getHandle() != null) {
                        activeCall.getHandle().cancelSolve(Duration.ZERO);
                    }
                    activeCalls.remove(buildId);

                    log.info("moby.buildkit.v1.Control/Solve RPC closed for build ID {} with status: {}",
                            buildId, status.getCode());

                    if (responseObserver != null) {
                        if (status.isOk()) {
                            responseObserver.onCompleted();
                        } else {
                            responseObserver.onError(status.asRuntimeException(trailers));
                        }
                    }
                }
            }, headers);

            clientCall.request(1);
            clientCall.sendMessage(request);
            clientCall.halfClose();
        });

        return handle;
    }

    /**
     * Helper method to construct and submit an official BuildKit protobuf SolveRequest.
     */
    public BuildKitSolveHandle submitSolveRpc(
            BuildExecutionSession session,
            String frontend,
            Map<String, String> frontendAttrs,
            @Nullable StreamObserver<SolveResponse> responseObserver) {

        if (session == null || session.getBuildId() == null) {
            throw new IllegalArgumentException("Execution session and buildId cannot be null");
        }

        Long buildId = session.getBuildId();
        String solveRef = session.getSolveRef() != null ? session.getSolveRef() : "solve-" + buildId;
        String clientSessionId = session.getBuildExecutionToken() != null
                ? "sess-" + session.getBuildExecutionToken()
                : "sess-" + buildId + "-" + System.currentTimeMillis();

        SolveRequest.Builder requestBuilder = SolveRequest.newBuilder()
                .setRef(solveRef)
                .setSession(clientSessionId);

        if (frontend != null) {
            requestBuilder.setFrontend(frontend);
        }
        if (frontendAttrs != null && !frontendAttrs.isEmpty()) {
            requestBuilder.putAllFrontendAttrs(frontendAttrs);
        }

        return submitSolveRpc(session, requestBuilder.build(), responseObserver);
    }

    /**
     * Harmless read-only protocol handshake invoking moby.buildkit.v1.Control/Info.
     */
    public InfoResponse getDaemonInfo(Duration timeout) throws Exception {
        if (channel == null) {
            throw new IllegalStateException("gRPC Channel is not configured");
        }

        CompletableFuture<InfoResponse> future = new CompletableFuture<>();
        ClientCall<InfoRequest, InfoResponse> call =
                channel.newCall(BuildKitControlServiceGrpc.METHOD_INFO, CallOptions.DEFAULT);

        call.start(new ClientCall.Listener<>() {
            @Override
            public void onMessage(InfoResponse message) {
                future.complete(message);
            }

            @Override
            public void onClose(Status status, Metadata trailers) {
                if (!status.isOk() && !future.isDone()) {
                    future.completeExceptionally(status.asRuntimeException(trailers));
                }
            }
        }, new Metadata());

        call.request(1);
        call.sendMessage(InfoRequest.getDefaultInstance());
        call.halfClose();

        long timeoutMs = timeout != null ? timeout.toMillis() : 5000L;
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception ex) {
                throw ex;
            }
            throw e;
        }
    }

    /**
     * Harmless read-only protocol handshake invoking moby.buildkit.v1.Control/DiskUsage.
     */
    public DiskUsageResponse getDiskUsage(Duration timeout) throws Exception {
        if (channel == null) {
            throw new IllegalStateException("gRPC Channel is not configured");
        }

        CompletableFuture<DiskUsageResponse> future = new CompletableFuture<>();
        ClientCall<DiskUsageRequest, DiskUsageResponse> call =
                channel.newCall(BuildKitControlServiceGrpc.METHOD_DISK_USAGE, CallOptions.DEFAULT);

        call.start(new ClientCall.Listener<>() {
            @Override
            public void onMessage(DiskUsageResponse message) {
                future.complete(message);
            }

            @Override
            public void onClose(Status status, Metadata trailers) {
                if (!status.isOk() && !future.isDone()) {
                    future.completeExceptionally(status.asRuntimeException(trailers));
                }
            }
        }, new Metadata());

        call.request(1);
        call.sendMessage(DiskUsageRequest.getDefaultInstance());
        call.halfClose();

        long timeoutMs = timeout != null ? timeout.toMillis() : 5000L;
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception ex) {
                throw ex;
            }
            throw e;
        }
    }

    /**
     * Cancels an active Solve RPC by build ID using gRPC stream cancellation.
     *
     * @param buildId build identifier
     * @param timeout maximum duration to await RPC close confirmation
     * @return true if the gRPC call confirmed closed within the timeout
     */
    public boolean cancelSolve(Long buildId, Duration timeout) {
        if (buildId == null) {
            return false;
        }
        ActiveGrpcCall activeCall = activeCalls.get(buildId);
        if (activeCall == null) {
            log.debug("No active Solve RPC found for build ID {}", buildId);
            return true; // Already closed or never started
        }

        Duration effectiveTimeout = timeout != null ? timeout : Duration.ofSeconds(5);
        log.info("Cancelling active Solve RPC for build ID {} (solveRef: {}, timeout: {}ms)",
                buildId, activeCall.getSolveRef(), effectiveTimeout.toMillis());

        BuildKitSolveHandle handle = activeCall.getHandle();
        boolean terminated;
        if (handle != null) {
            terminated = handle.cancelSolve(effectiveTimeout);
        } else {
            activeCall.cancelRpc("Solve cancelled by platform supervisor", effectiveTimeout);
            terminated = activeCall.isClosed();
        }

        if (terminated) {
            activeCalls.remove(buildId);
            log.info("Solve RPC for build ID {} confirmed terminated", buildId);
        } else {
            log.warn("Solve RPC for build ID {} did not confirm close within timeout", buildId);
        }
        return terminated;
    }

    @Override
    public BuildKitSolveHandle submitSolve(BuildExecutionSession session, CancellableSolveTask task) {
        throw new UnsupportedOperationException(
                "BuildKitGrpcSolveClient operates over moby.buildkit.v1.Control/Solve gRPC protocol. "
                + "Use submitSolveRpc(session, request, observer) to dispatch genuine gRPC solve requests, "
                + "or use DefaultBuildKitSolveClient for local simulated thread tasks.");
    }

    @Override
    public boolean isSolveActive(Long buildId) {
        return isRpcActive(buildId);
    }

    @Override
    public int getActiveSolveCount() {
        return getActiveRpcCount();
    }

    public boolean isRpcActive(Long buildId) {
        return buildId != null && activeCalls.containsKey(buildId);
    }

    public BuildKitSolveHandle getSolveHandle(Long buildId) {
        if (buildId == null) {
            return null;
        }
        ActiveGrpcCall call = activeCalls.get(buildId);
        return call != null ? call.getHandle() : null;
    }

    public int getActiveRpcCount() {
        return activeCalls.size();
    }

    @Getter
    public static class ActiveGrpcCall {
        private final Long buildId;
        private final String solveRef;
        private final String clientSessionId;
        private final ClientCall<SolveRequest, SolveResponse> clientCall;
        private final Context.CancellableContext cancellableContext;
        private final CountDownLatch closeLatch = new CountDownLatch(1);
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicReference<Status> closeStatus = new AtomicReference<>(null);

        private volatile BuildKitSolveHandle handle;

        public ActiveGrpcCall(
                Long buildId,
                String solveRef,
                String clientSessionId,
                ClientCall<SolveRequest, SolveResponse> clientCall,
                Context.CancellableContext cancellableContext) {
            this.buildId = buildId;
            this.solveRef = solveRef;
            this.clientSessionId = clientSessionId;
            this.clientCall = clientCall;
            this.cancellableContext = cancellableContext;
        }

        void setHandle(BuildKitSolveHandle handle) {
            this.handle = handle;
        }

        void recordClosed(Status status) {
            closeStatus.set(status);
            closed.set(true);
            closeLatch.countDown();
        }

        public boolean isClosed() {
            return closed.get();
        }

        public Status getCloseStatus() {
            return closeStatus.get();
        }

        public void cancelRpc(String reason, Duration timeout) {
            if (cancelled.compareAndSet(false, true)) {
                log.info("Dispatching gRPC client cancellation for build ID {}: {}", buildId, reason);
                try {
                    cancellableContext.cancel(new CancellationException(reason));
                } catch (Exception e) {
                    log.warn("Error cancelling gRPC CancellableContext for build ID {}: {}", buildId, e.getMessage());
                }

                try {
                    clientCall.cancel(reason, null);
                } catch (Exception e) {
                    log.warn("Error cancelling gRPC ClientCall for build ID {}: {}", buildId, e.getMessage());
                }
            }

            long timeoutMs = timeout != null ? timeout.toMillis() : 5000L;
            try {
                boolean finished = closeLatch.await(Math.max(10, timeoutMs), TimeUnit.MILLISECONDS);
                if (finished) {
                    closed.set(true);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("Interrupted while awaiting gRPC close confirmation for build ID {}", buildId);
            }
        }
    }
}
