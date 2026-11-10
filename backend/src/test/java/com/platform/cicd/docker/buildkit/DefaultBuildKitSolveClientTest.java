package com.platform.cicd.docker.buildkit;

import com.platform.cicd.docker.resource.BuildExecutionSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;

class DefaultBuildKitSolveClientTest {

    private DefaultBuildKitSolveClient client;

    @BeforeEach
    void setUp() {
        client = new DefaultBuildKitSolveClient();
    }

    @AfterEach
    void tearDown() {
        client.shutdown();
    }

    @Test
    @DisplayName("Should submit active solve, execute task, and cancel in-flight request directly")
    void shouldSubmitAndCancelActiveSolve() throws Exception {
        BuildExecutionSession session = BuildExecutionSession.builder()
                .buildId(101L)
                .userId(1L)
                .repositoryId(10L)
                .containerId("cnt-1")
                .buildExecutionToken("token-101-abc")
                .solveRef("solve-u1-r10-b101-token-101-abc")
                .startTime(Instant.now())
                .timeoutDuration(Duration.ofMinutes(15))
                .build();

        CountDownLatch taskStarted = new CountDownLatch(1);
        AtomicBoolean wasInterrupted = new AtomicBoolean(false);

        BuildKitSolveHandle handle = client.submitSolve(session, () -> {
            taskStarted.countDown();
            try {
                Thread.sleep(10000); // simulate long-running build graph solve
            } catch (InterruptedException e) {
                wasInterrupted.set(true);
                throw e;
            }
        });

        assertThat(handle).isNotNull();
        assertThat(handle.getBuildId()).isEqualTo(101L);
        assertThat(handle.getSolveRef()).isEqualTo("solve-u1-r10-b101-token-101-abc");
        assertThat(handle.getClientSessionId()).isEqualTo("sess-token-101-abc");
        assertThat(session.getSolveHandle()).isSameAs(handle);

        // Wait until task is actively executing
        boolean started = taskStarted.await(2, TimeUnit.SECONDS);
        assertThat(started).isTrue();
        assertThat(client.isSolveActive(101L)).isTrue();
        assertThat(handle.isClientTerminated()).isFalse();

        // Cancel the active solve
        boolean cancelled = client.cancelSolve(101L, Duration.ofSeconds(2));

        assertThat(cancelled).isTrue();
        assertThat(handle.isClientTerminated()).isTrue();
        assertThat(wasInterrupted.get()).isTrue();
        assertThat(client.isSolveActive(101L)).isFalse();
    }

    @Test
    @DisplayName("Should cancel one request without cancelling or affecting concurrent request")
    void shouldCancelOneRequestWithoutCancellingConcurrentRequest() throws Exception {
        BuildExecutionSession session1 = BuildExecutionSession.builder()
                .buildId(101L)
                .userId(1L)
                .repositoryId(10L)
                .containerId("cnt-1")
                .buildExecutionToken("token-101")
                .solveRef("solve-101")
                .startTime(Instant.now())
                .timeoutDuration(Duration.ofMinutes(15))
                .build();

        BuildExecutionSession session2 = BuildExecutionSession.builder()
                .buildId(102L)
                .userId(2L)
                .repositoryId(20L)
                .containerId("cnt-1")
                .buildExecutionToken("token-102")
                .solveRef("solve-102")
                .startTime(Instant.now())
                .timeoutDuration(Duration.ofMinutes(15))
                .build();

        CountDownLatch startLatch1 = new CountDownLatch(1);
        CountDownLatch startLatch2 = new CountDownLatch(1);
        AtomicBoolean task1Interrupted = new AtomicBoolean(false);
        AtomicBoolean task2Completed = new AtomicBoolean(false);

        BuildKitSolveHandle handle1 = client.submitSolve(session1, () -> {
            startLatch1.countDown();
            try {
                Thread.sleep(10000);
            } catch (InterruptedException e) {
                task1Interrupted.set(true);
                throw e;
            }
        });

        BuildKitSolveHandle handle2 = client.submitSolve(session2, () -> {
            startLatch2.countDown();
            Thread.sleep(300);
            task2Completed.set(true);
        });

        assertThat(startLatch1.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(startLatch2.await(2, TimeUnit.SECONDS)).isTrue();
        assertThat(client.getActiveSolveCount()).isEqualTo(2);

        // Cancel ONLY Build 101
        boolean cancelled1 = client.cancelSolve(101L, Duration.ofSeconds(2));

        assertThat(cancelled1).isTrue();
        assertThat(handle1.isClientTerminated()).isTrue();
        assertThat(task1Interrupted.get()).isTrue();

        // Build 102 must NOT be cancelled and must complete normally!
        assertThat(handle2.isClientTerminated()).isFalse();
        assertThat(client.isSolveActive(102L)).isTrue();

        // Await Build 102 natural completion
        Thread.sleep(500);
        assertThat(task2Completed.get()).isTrue();
        assertThat(handle2.isClientTerminated()).isTrue(); // Marked terminated in finally
        assertThat(client.isSolveActive(102L)).isFalse();
    }

    @Test
    @DisplayName("Should return false when client task fails to terminate within cancellation timeout")
    void shouldHandleCancellationTimeoutWhenTaskRefusesToTerminate() throws Exception {
        BuildExecutionSession session = BuildExecutionSession.builder()
                .buildId(103L)
                .userId(3L)
                .repositoryId(30L)
                .containerId("cnt-1")
                .buildExecutionToken("token-103")
                .solveRef("solve-103")
                .startTime(Instant.now())
                .timeoutDuration(Duration.ofMinutes(15))
                .build();

        CountDownLatch startLatch = new CountDownLatch(1);

        BuildKitSolveHandle handle = client.submitSolve(session, () -> {
            startLatch.countDown();
            while (true) {
                try {
                    Thread.sleep(500);
                } catch (InterruptedException ignored) {
                    // Refuse to stop on interrupt (simulates unresponsive client thread)
                }
            }
        });

        assertThat(startLatch.await(2, TimeUnit.SECONDS)).isTrue();

        // Cancellation with very short timeout should fail
        boolean cancelled = client.cancelSolve(103L, Duration.ofMillis(50));

        assertThat(cancelled).isFalse();
        assertThat(handle.isClientTerminated()).isFalse();
        assertThat(client.isSolveActive(103L)).isTrue();
    }
}

