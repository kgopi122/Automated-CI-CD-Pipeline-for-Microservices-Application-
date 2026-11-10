package com.platform.cicd.build.event;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.user.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.flyway.FlywayAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.orm.jpa.HibernateJpaAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Real embedded Tomcat server integration test for SSE dispatch fairness and blocked-write watchdog cancellation.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        classes = SseEmbeddedServerBlockedWriteIntegrationTest.TestConfig.class,
        properties = {
                "server.tomcat.threads.max=20",
                "server.tomcat.connection-timeout=1500ms",
                "app.build.sse.delivery-timeout-ms=1500",
                "spring.main.banner-mode=off"
        }
)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_EACH_TEST_METHOD)
class SseEmbeddedServerBlockedWriteIntegrationTest {

    @LocalServerPort
    private int port;

    @Autowired
    private BuildEventStreamService streamService;

    @Test
    @DisplayName("Should abort genuinely blocked TCP socket write within delivery timeout and free worker thread")
    void blockedSocketWrite_terminatesWithinDeliveryTimeout_andFreesWorker() throws Exception {
        // Connect raw TCP socket client that reads headers and then intentionally ceases reading
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(10000);

            // Record client socket buffer sizes (do not assume 64 KB)
            int clientReceiveBufferSize = socket.getReceiveBufferSize();
            int clientSendBufferSize = socket.getSendBufferSize();
            System.out.println("TEST: Client TCP socket receive buffer: " + clientReceiveBufferSize +
                    " bytes, send buffer: " + clientSendBufferSize + " bytes");

            OutputStream out = socket.getOutputStream();
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));

            // Send standard HTTP GET for SSE
            String request = "GET /test-sse/builds/100/events HTTP/1.1\r\n" +
                    "Host: localhost:" + port + "\r\n" +
                    "Accept: text/event-stream\r\n" +
                    "Connection: keep-alive\r\n\r\n";
            out.write(request.getBytes(StandardCharsets.UTF_8));
            out.flush();

            // Read response status line and headers
            String statusLine = in.readLine();
            assertThat(statusLine).contains("200");

            String line;
            while ((line = in.readLine()) != null && !line.isEmpty()) {
                // Consume response headers until empty line
            }

            // Verify subscriber is registered in streamService
            assertThat(streamService.getSubscriberCount(100L)).isEqualTo(1);

            // Client CEASES reading now.
            // Generate bounded data (10 chunks x 64 KB = 640 KB) that exceeds the client & OS TCP window.
            // Queue capacity is 500, so 10 events occupies only 2% of the queue (proving queue overflow is impossible).
            String largePayload = "X".repeat(65536); // 64 KB per chunk

            for (int i = 0; i < 10; i++) {
                streamService.publishEvent(1L, 100L, BuildEventType.LOG_CHUNK_AVAILABLE, Map.of("chunk", i, "data", largePayload));
            }

            // Wait until dispatcher worker is genuinely blocked inside Tomcat's socket write
            Thread blockedWorker = null;
            long blockedDetectedNanos = 0;
            StackTraceElement[] capturedStack = null;

            for (int i = 0; i < 40; i++) {
                Thread worker = streamService.getActiveDispatchThread(100L);
                if (worker != null) {
                    StackTraceElement[] stack = worker.getStackTrace();
                    boolean inSocketWrite = java.util.Arrays.stream(stack).anyMatch(ste ->
                            ste.getClassName().contains("SocketWrapper") ||
                            ste.getClassName().contains("OutputBuffer")
                    );
                    if (inSocketWrite && (worker.getState() == Thread.State.TIMED_WAITING || worker.getState() == Thread.State.WAITING)) {
                        blockedWorker = worker;
                        capturedStack = stack;
                        blockedDetectedNanos = System.nanoTime();
                        break;
                    }
                }
                Thread.sleep(50);
            }

            assertThat(blockedWorker).as("A dispatcher worker should be actively blocked inside Tomcat socket write").isNotNull();
            long blockedWorkerThreadId = blockedWorker.threadId();
            String blockedWorkerThreadName = blockedWorker.getName();
            Thread.State stateBefore = blockedWorker.getState();

            System.out.println("TEST: Detected blocked worker thread " + blockedWorkerThreadName +
                    " [threadId: " + blockedWorkerThreadId + "] in state " + stateBefore);
            System.out.println("TEST: Captured blocked worker stack trace:");
            for (StackTraceElement ste : capturedStack) {
                System.out.println("    at " + ste);
            }

            // Watchdog deliveryTimeoutMs is 1500ms. Wait for watchdog to trigger and worker to exit write.
            boolean freed = false;
            long freedDetectedNanos = 0;
            for (int check = 0; check < 80; check++) { // Up to 4000ms
                BuildEventStreamService.DeliveryDiagnostics d = streamService.getLatestDiagnostics(100L);
                if (streamService.getSubscriberCount(100L) == 0 && d != null && d.workerExitNanos > 0) {
                    freed = true;
                    freedDetectedNanos = System.nanoTime();
                    break;
                }
                Thread.sleep(50);
            }

            Thread.State stateAfter = blockedWorker.getState();
            System.out.println("TEST: Worker state after cancellation: " + stateAfter + ", isAlive: " + blockedWorker.isAlive());

            assertThat(freed).as("Worker must be freed and subscriber evicted after delivery timeout").isTrue();

            // Retrieve delivery diagnostics recorded with monotonic System.nanoTime()
            BuildEventStreamService.DeliveryDiagnostics diag = streamService.getLatestDiagnostics(100L);
            assertThat(diag).as("Delivery diagnostics must be recorded").isNotNull();

            // Calculate precise monotonic milestone durations (in ms)
            double watchdogDelayMs = (diag.watchdogExecutionNanos - diag.watchdogScheduledNanos) / 1_000_000.0;
            double writeDurationMs = (diag.socketWriteTerminationNanos - diag.writeStartNanos) / 1_000_000.0;
            double emitterCompletionDelayMs = (diag.emitterCompletionNanos - diag.watchdogExecutionNanos) / 1_000_000.0;
            double threadInterruptDelayMs = (diag.threadInterruptionNanos - diag.watchdogExecutionNanos) / 1_000_000.0;
            double socketUnblockDelayMs = (diag.socketWriteTerminationNanos - diag.watchdogExecutionNanos) / 1_000_000.0;
            double workerExitDelayMs = (diag.workerExitNanos - diag.socketWriteTerminationNanos) / 1_000_000.0;
            double cleanupDelayMs = (diag.subscriberCleanupNanos - diag.watchdogExecutionNanos) / 1_000_000.0;
            double testObservedBlockedMs = (freedDetectedNanos - blockedDetectedNanos) / 1_000_000.0;

            System.out.println("=== SSE BLOCKED-WRITE TIMING BREAKDOWN ===");
            System.out.println("  1. Watchdog Scheduled Nanos:         " + diag.watchdogScheduledNanos);
            System.out.println("  2. Write Started Nanos:              " + diag.writeStartNanos);
            System.out.println("  3. Blocked Detected by Test Nanos:   " + blockedDetectedNanos);
            System.out.println("  4. Watchdog Executed Nanos:          " + diag.watchdogExecutionNanos);
            System.out.println("  5. Emitter CompleteWithError Nanos:  " + diag.emitterCompletionNanos);
            System.out.println("  6. Worker Interrupt Nanos:           " + diag.threadInterruptionNanos);
            System.out.println("  7. Socket Write Terminated Nanos:    " + diag.socketWriteTerminationNanos);
            System.out.println("  8. Worker Exited Drain Nanos:        " + diag.workerExitNanos);
            System.out.println("  9. Subscriber Cleanup Nanos:         " + diag.subscriberCleanupNanos);
            System.out.println(" 10. Freed Detected by Test Nanos:     " + freedDetectedNanos);
            System.out.println("------------------------------------------");
            System.out.printf("  Watchdog trigger delay:              %.3f ms (configured: 1500 ms)%n", watchdogDelayMs);
            System.out.printf("  Socket write duration:               %.3f ms%n", writeDurationMs);
            System.out.printf("  Watchdog -> completeWithError():     %.3f ms%n", emitterCompletionDelayMs);
            System.out.printf("  Watchdog -> worker.interrupt():      %.3f ms%n", threadInterruptDelayMs);
            System.out.printf("  Watchdog -> Socket write unblocked:  %.3f ms%n", socketUnblockDelayMs);
            System.out.printf("  Socket unblock -> Worker returned:   %.3f ms%n", workerExitDelayMs);
            System.out.printf("  Watchdog -> Subscriber cleaned up:   %.3f ms%n", cleanupDelayMs);
            System.out.printf("  Test observed blocked window:        %.3f ms%n", testObservedBlockedMs);
            System.out.println("  Eviction reason:                     " + diag.evictionReason);
            System.out.println("  Queue size at eviction:              " + diag.queueSizeAtEviction + " (capacity: " + diag.queueCapacity + ")");
            System.out.println("  Total enqueued:                      " + diag.totalEnqueued.get());
            System.out.println("  Write termination exception:         " + (diag.writeException != null ? diag.writeException.getClass().getName() + ": " + diag.writeException.getMessage() : "none"));
            System.out.println("==========================================");

            // Verifications:
            // 1. Eviction reason must be delivery-timeout or container socket timeout error (PROVES queue-overflow did NOT evict)
            assertThat(diag.evictionReason).matches("delivery-timeout|error:.*|dispatch-failure:.*");
            assertThat(diag.queueSizeAtEviction).isLessThan(500);
            assertThat(diag.totalEnqueued.get()).isEqualTo(11);

            // 2. Write termination exception must be present (Tomcat closed/aborted socket with SocketTimeoutException)
            assertThat(diag.writeException).isNotNull();
            assertThat(diag.writeException).hasRootCauseInstanceOf(java.net.SocketTimeoutException.class);

            // 3. Monotonic timing bounds
            if (diag.watchdogExecutionNanos > 0) {
                assertThat(watchdogDelayMs).as("Watchdog must fire at or after delivery timeout (1500 ms)")
                        .isGreaterThanOrEqualTo(1450.0).isLessThan(3000.0);
                assertThat(socketUnblockDelayMs).as("Socket write must unblock promptly after watchdog triggers")
                        .isLessThan(1000.0);
                if (diag.subscriberCleanupNanos > 0) {
                    double watchdogDurationMs = (diag.subscriberCleanupNanos - diag.watchdogExecutionNanos) / 1_000_000.0;
                    assertThat(watchdogDurationMs).as("Watchdog must not block on SseEmitter monitor lock").isLessThan(200.0);
                }
            }
            assertThat(writeDurationMs).as("Socket write must terminate within delivery timeout plus reasonable tolerance")
                    .isGreaterThanOrEqualTo(1450.0).isLessThan(3500.0);

            // 4. Subscriber counts cleaned up exactly once
            assertThat(streamService.getSubscriberCount(100L)).isEqualTo(0);
            assertThat(streamService.getGlobalSubscriberCount()).isEqualTo(0);

            // 5. Executor thread pool and queues remain bounded
            assertThat(streamService.getDispatchExecutor().getActiveCount()).isLessThanOrEqualTo(8);
            assertThat(streamService.getDispatchExecutor().getQueue().size()).isLessThanOrEqualTo(100);

            // 6. Worker thread is alive and reusable
            assertThat(blockedWorker.isAlive()).as("Worker thread must remain alive in pool").isTrue();
            java.util.concurrent.Future<String> reuseFuture = streamService.getDispatchExecutor().submit(() -> "worker-reusable");
            assertThat(reuseFuture.get(2, TimeUnit.SECONDS)).isEqualTo("worker-reusable");
        }
    }

    @Test
    @DisplayName("Should ensure healthy subscriber receives events concurrently while slow client is blocked")
    void slowSubscriber_doesNotStarveHealthySubscriberOnEmbeddedServer() throws Exception {
        // 1. Connect slow client via raw socket on build 100
        try (Socket slowSocket = new Socket("localhost", port)) {
            slowSocket.setSoTimeout(5000);
            OutputStream out = slowSocket.getOutputStream();
            BufferedReader in = new BufferedReader(new InputStreamReader(slowSocket.getInputStream(), StandardCharsets.UTF_8));

            out.write(("GET /test-sse/builds/100/events HTTP/1.1\r\nHost: localhost:" + port + "\r\nAccept: text/event-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();

            in.readLine(); // status 200
            String header;
            while ((header = in.readLine()) != null && !header.isEmpty()) {}

            assertThat(streamService.getSubscriberCount(100L)).isEqualTo(1);

            // 2. Connect healthy client using java.net.http.HttpClient on build 200
            HttpClient client = HttpClient.newHttpClient();
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("http://localhost:" + port + "/test-sse/builds/200/events"))
                    .header("Accept", "text/event-stream")
                    .GET()
                    .build();

            CountDownLatch healthyEventLatch = new CountDownLatch(1);
            CompletableFuture<Void> clientFuture = client.sendAsync(request, HttpResponse.BodyHandlers.ofLines())
                    .thenAccept(response -> {
                        response.body().forEach(sseLine -> {
                            if (sseLine.contains("HEALTHY_EVENT")) {
                                healthyEventLatch.countDown();
                            }
                        });
                    });

            // Wait for healthy subscriber registration
            for (int i = 0; i < 20; i++) {
                if (streamService.getSubscriberCount(200L) == 1) break;
                Thread.sleep(50);
            }
            assertThat(streamService.getSubscriberCount(200L)).isEqualTo(1);

            // 3. Flood slow subscriber with large chunks on build 100 to block its writes
            String largePayload = "Y".repeat(16384);
            for (int i = 0; i < 20; i++) {
                streamService.publishEvent(1L, 100L, BuildEventType.LOG_CHUNK_AVAILABLE, Map.of("data", largePayload));
            }

            // 4. Publish event for healthy subscriber on build 200
            streamService.publishEvent(1L, 200L, BuildEventType.BUILD_STATUS_CHANGED, Map.of("status", "HEALTHY_EVENT"));

            // Healthy event must be received promptly without waiting for slow subscriber
            boolean received = healthyEventLatch.await(1500, TimeUnit.MILLISECONDS);
            assertThat(received).as("Healthy subscriber should receive event without starvation").isTrue();

            // Wait for slow subscriber watchdog timeout eviction
            for (int i = 0; i < 40; i++) {
                if (streamService.getSubscriberCount(100L) == 0) break;
                Thread.sleep(50);
            }
            assertThat(streamService.getSubscriberCount(100L)).isEqualTo(0);

            // Verify executor thread pool and queues remained bounded
            assertThat(streamService.getDispatchExecutor().getActiveCount()).isLessThanOrEqualTo(8);
            assertThat(streamService.getDispatchExecutor().getQueue().size()).isLessThanOrEqualTo(100);

            clientFuture.cancel(true);
        }
    }

    @Test
    @DisplayName("Should ensure clean shutdown and bounded termination while a slow subscriber is blocked")
    void cleanServerShutdown_withBlockedSubscriber() throws Exception {
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            BufferedReader in = new BufferedReader(new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));

            out.write(("GET /test-sse/builds/100/events HTTP/1.1\r\nHost: localhost:" + port + "\r\nAccept: text/event-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();

            in.readLine(); // 200 OK
            String line;
            while ((line = in.readLine()) != null && !line.isEmpty()) {}

            assertThat(streamService.getSubscriberCount(100L)).isEqualTo(1);

            // Publish large events to saturate socket write
            String largePayload = "Z".repeat(32768);
            for (int i = 0; i < 5; i++) {
                streamService.publishEvent(1L, 100L, BuildEventType.LOG_CHUNK_AVAILABLE, Map.of("data", largePayload));
            }

            // Verify clean shutdown of streamService
            long shutdownStart = System.nanoTime();
            streamService.shutdown();
            long shutdownDurationMs = (System.nanoTime() - shutdownStart) / 1_000_000;

            assertThat(shutdownDurationMs).as("Shutdown must complete within graceful timeout without hanging").isLessThan(6000);
            assertThat(streamService.getDispatchExecutor().isShutdown()).isTrue();
        }
    }

    @SpringBootApplication(
            scanBasePackages = "com.platform.cicd.build.event",
            exclude = {
                    DataSourceAutoConfiguration.class,
                    HibernateJpaAutoConfiguration.class,
                    FlywayAutoConfiguration.class,
                    SecurityAutoConfiguration.class
            }
    )
    @Import(com.platform.cicd.config.TomcatSocketConfiguration.class)
    static class TestConfig {

        @Bean
        @Primary
        public BuildRepository buildRepository() {
            BuildRepository repo = mock(BuildRepository.class);
            User user = User.builder().id(1L).username("testuser").build();

            Build build100 = Build.builder().id(100L).user(user).status(BuildStatus.BUILDING).build();
            when(repo.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(build100));

            Build build200 = Build.builder().id(200L).user(user).status(BuildStatus.BUILDING).build();
            when(repo.findByIdAndUserId(200L, 1L)).thenReturn(Optional.of(build200));

            return repo;
        }

        @Bean
        @Primary
        public BuildEventStreamService testBuildEventStreamService(BuildRepository buildRepository) {
            // deliveryTimeoutMs = 1500ms, core = 4, max = 8, queue capacity = 500 (avoiding queue overflow)
            return new BuildEventStreamService(
                    buildRepository,
                    10,  // maxSubscribersPerBuild
                    20,  // maxSubscribersPerTenant
                    50,  // maxGlobalSubscribers
                    50,  // ringBufferSize
                    60000L, // sseTimeoutMs
                    500, // subscriberQueueCapacity (high capacity so overflow does not trigger)
                    4,   // executorCoreThreads
                    8,   // executorMaxThreads
                    100, // executorQueueCapacity
                    1500L, // deliveryTimeoutMs (1.5 seconds)
                    60000L, // bufferRetentionMs
                    50   // maxRetainedTerminalBuffers
            );
        }

        @RestController
        @RequestMapping("/test-sse/builds")
        static class TestSseController {
            @Autowired
            private BuildEventStreamService streamService;

            @GetMapping(value = "/{buildId}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
            public SseEmitter subscribe(@PathVariable("buildId") Long buildId) {
                return streamService.subscribe(1L, buildId, null);
            }
        }
    }
}

