package com.platform.cicd.docker.buildkit;

import com.platform.cicd.docker.resource.BuildAdmissionGate;
import com.platform.cicd.docker.resource.BuildExecutionSession;
import jakarta.annotation.PreDestroy;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Simulated/In-memory implementation of {@link BuildKitSolveClient} for local execution tasks.
 *
 * <p><strong>CRITICAL ARCHITECTURAL DISTINCTION:</strong> This class executes local
 * {@link CancellableSolveTask} runnables via an in-memory {@link ExecutorService}. Cancellation
 * here relies on Java thread interruption ({@link Future#cancel(boolean)} and {@link Thread#interrupt()}).
 * This is <em>NOT</em> genuine BuildKit daemon gRPC solve cancellation and must never be represented
 * as invoking {@code moby.buildkit.v1.Control/Solve}. For genuine gRPC solve cancellation over HTTP/2,
 * use {@link com.platform.cicd.docker.buildkit.grpc.BuildKitGrpcSolveClient}.
 */
@Service
@Slf4j
public class DefaultBuildKitSolveClient implements BuildKitSolveClient {

    private final ExecutorService executor;
    private final Map<Long, ActiveSolveContext> activeSolves = new ConcurrentHashMap<>();

    @Autowired(required = false)
    private BuildAdmissionGate admissionGate;

    public void setAdmissionGate(BuildAdmissionGate admissionGate) {
        this.admissionGate = admissionGate;
    }

    public DefaultBuildKitSolveClient() {
        this(Executors.newCachedThreadPool(new ThreadFactory() {
            private final AtomicInteger counter = new AtomicInteger(1);
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "buildkit-solve-client-" + counter.getAndIncrement());
                t.setDaemon(true);
                return t;
            }
        }));
    }

    public DefaultBuildKitSolveClient(ExecutorService executor) {
        this.executor = executor;
    }

    @Override
    public BuildKitSolveHandle submitSolve(BuildExecutionSession session, CancellableSolveTask task) {
        if (session == null || session.getBuildId() == null) {
            throw new IllegalArgumentException("Execution session and buildId cannot be null");
        }
        if (task == null) {
            throw new IllegalArgumentException("Solve task cannot be null");
        }

        Long buildId = session.getBuildId();
        if (admissionGate != null) {
            admissionGate.checkAdmission("local-solve-build-" + buildId);
        }
        String solveRef = session.getSolveRef();
        String clientSessionId = session.getBuildExecutionToken() != null
                ? "sess-" + session.getBuildExecutionToken()
                : "sess-" + buildId + "-" + System.currentTimeMillis();

        ActiveSolveContext context = new ActiveSolveContext(buildId, solveRef, clientSessionId);

        Future<?> future = executor.submit(() -> {
            context.setExecutionThread(Thread.currentThread());
            try {
                task.execute();
                context.markCompleted();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                context.markInterrupted();
            } catch (Exception e) {
                context.markFailed(e);
            } finally {
                context.markTerminated();
                if (context.getHandle() != null) {
                    context.getHandle().cancelSolve(Duration.ZERO);
                }
                activeSolves.remove(buildId);
            }
        });
        context.setFuture(future);

        DefaultBuildKitSolveHandle handle = new DefaultBuildKitSolveHandle(
                buildId,
                solveRef,
                clientSessionId,
                timeout -> {
                    context.cancel(timeout);
                    return context.isTerminated();
                }
        );

        context.setHandle(handle);
        activeSolves.put(buildId, context);
        session.setSolveHandle(handle);

        log.info("Submitted BuildKit Solve for build ID {} (solveRef: {}, clientSessionId: {})",
                buildId, solveRef, clientSessionId);
        return handle;
    }

    @Override
    public boolean cancelSolve(Long buildId, Duration timeout) {
        if (buildId == null) {
            return false;
        }
        ActiveSolveContext context = activeSolves.get(buildId);
        if (context == null) {
            log.debug("No active Solve client found for build ID {}", buildId);
            return true; // Already terminated or never started
        }

        Duration effectiveTimeout = timeout != null ? timeout : Duration.ofSeconds(5);
        log.info("Cancelling active Solve client for build ID {} (solveRef: {}, timeout: {}ms)",
                buildId, context.getSolveRef(), effectiveTimeout.toMillis());

        BuildKitSolveHandle handle = context.getHandle();
        boolean terminated;
        if (handle != null) {
            terminated = handle.cancelSolve(effectiveTimeout);
        } else {
            context.cancel(effectiveTimeout);
            terminated = context.isTerminated();
        }

        if (terminated) {
            activeSolves.remove(buildId);
            log.info("Solve client for build ID {} confirmed terminated", buildId);
        } else {
            log.warn("Solve client for build ID {} did not confirm termination within timeout", buildId);
        }
        return terminated;
    }

    @Override
    public boolean isSolveActive(Long buildId) {
        return buildId != null && activeSolves.containsKey(buildId);
    }

    @Override
    public BuildKitSolveHandle getSolveHandle(Long buildId) {
        if (buildId == null) {
            return null;
        }
        ActiveSolveContext context = activeSolves.get(buildId);
        return context != null ? context.getHandle() : null;
    }

    @Override
    public int getActiveSolveCount() {
        return activeSolves.size();
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    @Getter
    static class ActiveSolveContext {
        private final Long buildId;
        private final String solveRef;
        private final String clientSessionId;
        private final AtomicBoolean cancelled = new AtomicBoolean(false);
        private final AtomicBoolean terminated = new AtomicBoolean(false);
        private final CountDownLatch terminationLatch = new CountDownLatch(1);

        private volatile Future<?> future;
        private volatile Thread executionThread;
        private volatile BuildKitSolveHandle handle;
        private volatile Throwable failure;

        ActiveSolveContext(Long buildId, String solveRef, String clientSessionId) {
            this.buildId = buildId;
            this.solveRef = solveRef;
            this.clientSessionId = clientSessionId;
        }

        void setFuture(Future<?> future) {
            this.future = future;
        }

        void setExecutionThread(Thread thread) {
            this.executionThread = thread;
        }

        void setHandle(BuildKitSolveHandle handle) {
            this.handle = handle;
        }

        void markCompleted() {
            terminated.set(true);
        }

        void markInterrupted() {
            terminated.set(true);
        }

        void markFailed(Throwable t) {
            this.failure = t;
            terminated.set(true);
        }

        void markTerminated() {
            terminated.set(true);
            terminationLatch.countDown();
        }

        boolean isTerminated() {
            return terminated.get();
        }

        void cancel(Duration timeout) {
            if (cancelled.compareAndSet(false, true)) {
                if (future != null) {
                    future.cancel(true);
                }
                if (executionThread != null) {
                    executionThread.interrupt();
                } else {
                    // Task was cancelled before thread started execution; will never execute
                    terminated.set(true);
                    terminationLatch.countDown();
                }
            }

            long timeoutMs = timeout != null ? timeout.toMillis() : 5000L;
            try {
                boolean finished = terminationLatch.await(Math.max(10, timeoutMs), TimeUnit.MILLISECONDS);
                if (finished) {
                    terminated.set(true);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("Interrupted while awaiting solve cancellation for build ID {}", buildId);
            }
        }
    }
}
