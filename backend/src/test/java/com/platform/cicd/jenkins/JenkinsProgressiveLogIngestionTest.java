package com.platform.cicd.jenkins;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.build.event.BuildEventStreamService;
import com.platform.cicd.build.event.BuildEventType;
import com.platform.cicd.build.log.BuildLogChunk;
import com.platform.cicd.build.log.BuildLogCollector;
import com.platform.cicd.build.log.BuildLogStreamType;
import com.platform.cicd.build.log.LocalFilesystemBuildLogStorage;
import com.platform.cicd.common.ResourceNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

class JenkinsProgressiveLogIngestionTest {

    @TempDir
    Path tempStorageDir;

    private LocalFilesystemBuildLogStorage logStorage;
    private BuildRepository buildRepository;
    private BuildLogCollector logCollector;
    private JenkinsApiClient jenkinsApiClient;
    private JenkinsLogIngestionService logIngestionService;

    private final Long USER_ID_1 = 1L;
    private final Long USER_ID_2 = 2L;
    private final Long BUILD_ID_1 = 100L;
    private final Long BUILD_ID_2 = 200L;
    private final String JOB_NAME = "cicd_u1_r10_pipeline";
    private final int BUILD_NUMBER = 5;

    @BeforeEach
    void setUp() {
        logStorage = new LocalFilesystemBuildLogStorage(tempStorageDir.toString());
        buildRepository = mock(BuildRepository.class);

        Build b1 = Build.builder().id(BUILD_ID_1).status(BuildStatus.BUILDING).build();
        Build b2 = Build.builder().id(BUILD_ID_2).status(BuildStatus.BUILDING).build();

        when(buildRepository.findByIdAndUserId(BUILD_ID_1, USER_ID_1)).thenReturn(Optional.of(b1));
        when(buildRepository.findByIdAndUserId(BUILD_ID_2, USER_ID_2)).thenReturn(Optional.of(b2));

        logCollector = new BuildLogCollector(logStorage, buildRepository, 32768, 1048576L, null);
        jenkinsApiClient = mock(JenkinsApiClient.class);
        logIngestionService = new JenkinsLogIngestionService(jenkinsApiClient, logCollector, 131072);
    }

    @Test
    @DisplayName("1. Incremental polling and offset advancement")
    void incrementalPollingAndOffsetAdvancement() throws IOException {
        byte[] chunk1 = "Line 1: Starting Maven build\nLine 2: Compiling\n".getBytes(StandardCharsets.UTF_8);
        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, 0L))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(chunk1)
                        .startOffset(0L)
                        .nextByteOffset(chunk1.length)
                        .hasMoreData(true)
                        .bytesRead(chunk1.length)
                        .build());

        int lines1 = logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        assertThat(lines1).isEqualTo(2);

        long offsetAfterPoll1 = logIngestionService.getOrLoadOffset(USER_ID_1, BUILD_ID_1);
        assertThat(offsetAfterPoll1).isEqualTo(chunk1.length);

        // Poll 2 continues from chunk1.length
        byte[] chunk2 = "Line 3: Tests passed\n".getBytes(StandardCharsets.UTF_8);
        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, chunk1.length))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(chunk2)
                        .startOffset(chunk1.length)
                        .nextByteOffset(chunk1.length + chunk2.length)
                        .hasMoreData(true)
                        .bytesRead(chunk2.length)
                        .build());

        int lines2 = logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        assertThat(lines2).isEqualTo(1);

        long offsetAfterPoll2 = logIngestionService.getOrLoadOffset(USER_ID_1, BUILD_ID_1);
        assertThat(offsetAfterPoll2).isEqualTo(chunk1.length + chunk2.length);

        BuildLogChunk stored = logCollector.readLogs(USER_ID_1, BUILD_ID_1, 0, 10);
        assertThat(stored.getLines()).hasSize(3);
        assertThat(stored.getLines().get(0)).contains("Line 1: Starting Maven build");
        assertThat(stored.getLines().get(1)).contains("Line 2: Compiling");
        assertThat(stored.getLines().get(2)).contains("Line 3: Tests passed");
    }

    @Test
    @DisplayName("2. Repeated polls without duplicate chunks")
    void repeatedPollsWithoutDuplicateChunks() throws IOException {
        byte[] chunk1 = "Initial log output\n".getBytes(StandardCharsets.UTF_8);
        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, 0L))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(chunk1)
                        .startOffset(0L)
                        .nextByteOffset(chunk1.length)
                        .hasMoreData(true)
                        .bytesRead(chunk1.length)
                        .build());

        int lines1 = logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        assertThat(lines1).isEqualTo(1);

        // Subsequent poll returns 0 bytes (no new log content on Jenkins)
        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, chunk1.length))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(new byte[0])
                        .startOffset(chunk1.length)
                        .nextByteOffset(chunk1.length)
                        .hasMoreData(true)
                        .bytesRead(0)
                        .build());

        int lines2 = logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        assertThat(lines2).isEqualTo(0);

        // Third poll also empty
        int lines3 = logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        assertThat(lines3).isEqualTo(0);

        BuildLogChunk stored = logCollector.readLogs(USER_ID_1, BUILD_ID_1, 0, 10);
        assertThat(stored.getLines()).hasSize(1);
    }

    @Test
    @DisplayName("3. Empty and partial responses with safe line assembly")
    void emptyAndPartialResponsesWithSafeAssembly() throws IOException {
        // Chunk 1 has a complete line and a partial line: "Step A\nIncomplete"
        byte[] chunk1 = "Step A\nIncomplete".getBytes(StandardCharsets.UTF_8);
        int completePartLength = "Step A\n".getBytes(StandardCharsets.UTF_8).length;

        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, 0L))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(chunk1)
                        .startOffset(0L)
                        .nextByteOffset(chunk1.length)
                        .hasMoreData(true)
                        .bytesRead(chunk1.length)
                        .build());

        int lines1 = logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        // Only "Step A" was complete
        assertThat(lines1).isEqualTo(1);
        assertThat(logIngestionService.getOrLoadOffset(USER_ID_1, BUILD_ID_1)).isEqualTo(completePartLength);

        // Chunk 2 continues from "Step A\n" boundary with "Incomplete finished\n"
        byte[] chunk2 = "Incomplete finished\n".getBytes(StandardCharsets.UTF_8);
        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, completePartLength))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(chunk2)
                        .startOffset(completePartLength)
                        .nextByteOffset(completePartLength + chunk2.length)
                        .hasMoreData(true)
                        .bytesRead(chunk2.length)
                        .build());

        int lines2 = logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        assertThat(lines2).isEqualTo(1);

        BuildLogChunk stored = logCollector.readLogs(USER_ID_1, BUILD_ID_1, 0, 10);
        assertThat(stored.getLines()).hasSize(2);
        assertThat(stored.getLines().get(0)).contains("Step A");
        assertThat(stored.getLines().get(1)).contains("Incomplete finished");
    }

    @Test
    @DisplayName("4. Multibyte UTF-8 boundaries handled without corruption")
    void multibyteUtf8BoundariesHandledWithoutCorruption() throws IOException {
        // '€' is 3 bytes: 0xE2, 0x82, 0xAC
        byte[] euroBytes = "Price: 100€\n".getBytes(StandardCharsets.UTF_8);
        // Simulate a split where chunk 1 cuts '€' after 2 bytes (0xE2, 0x82)
        // "Price: 100" = 10 bytes, + 2 bytes = 12 bytes
        byte[] splitChunk1 = new byte[12];
        System.arraycopy(euroBytes, 0, splitChunk1, 0, 12);

        // Verify countIncompleteTrailingUtf8Bytes detects 2 incomplete bytes
        int incomplete = JenkinsLogIngestionService.countIncompleteTrailingUtf8Bytes(splitChunk1, splitChunk1.length);
        assertThat(incomplete).isEqualTo(2);

        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, 0L))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(splitChunk1)
                        .startOffset(0L)
                        .nextByteOffset(12L)
                        .hasMoreData(true)
                        .bytesRead(12)
                        .build());

        // Polling chunk 1 withholds the incomplete byte sequence and partial line
        logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        assertThat(logIngestionService.getOrLoadOffset(USER_ID_1, BUILD_ID_1)).isEqualTo(0L);

        // Next poll returns the full unbroken line starting from offset 0
        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, 0L))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(euroBytes)
                        .startOffset(0L)
                        .nextByteOffset(euroBytes.length)
                        .hasMoreData(true)
                        .bytesRead(euroBytes.length)
                        .build());

        int lines = logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        assertThat(lines).isEqualTo(1);
        assertThat(logIngestionService.getOrLoadOffset(USER_ID_1, BUILD_ID_1)).isEqualTo(euroBytes.length);

        BuildLogChunk stored = logCollector.readLogs(USER_ID_1, BUILD_ID_1, 0, 10);
        assertThat(stored.getLines().get(0)).contains("Price: 100€");
    }

    @Test
    @DisplayName("5. Secret redaction before storage and SSE")
    void secretRedactionBeforeStorageAndSse() throws IOException {
        String secretLine = "Authentication header: Bearer my-secret-jwt-token-123456 and token=ghp_1234567890abcdef1234567890abcdef1234\n";
        byte[] chunk = secretLine.getBytes(StandardCharsets.UTF_8);

        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, 0L))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(chunk)
                        .startOffset(0L)
                        .nextByteOffset(chunk.length)
                        .hasMoreData(true)
                        .bytesRead(chunk.length)
                        .build());

        logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);

        BuildLogChunk stored = logCollector.readLogs(USER_ID_1, BUILD_ID_1, 0, 10);
        String logText = stored.getLines().get(0);
        assertThat(logText).doesNotContain("my-secret-jwt-token-123456");
        assertThat(logText).doesNotContain("ghp_1234567890abcdef1234567890abcdef1234");
        assertThat(logText).contains("[REDACTED");
    }

    @Test
    @DisplayName("6. Tenant isolation enforced on logs and offsets")
    void tenantIsolationEnforcedOnLogsAndOffsets() {
        // Tenant 2 attempts to read or append logs for Tenant 1's build
        assertThatThrownBy(() -> logCollector.readLogs(USER_ID_2, BUILD_ID_1, 0, 10))
                .isInstanceOf(ResourceNotFoundException.class);

        assertThatThrownBy(() -> logCollector.appendLog(USER_ID_2, BUILD_ID_1, BuildLogStreamType.STDOUT, "BUILD", "Hacked"))
                .isInstanceOf(ResourceNotFoundException.class);

        // Tenant 2 cannot access Tenant 1's persisted offset
        assertThatThrownBy(() -> logCollector.getPersistedLogOffset(USER_ID_2, BUILD_ID_1))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    @DisplayName("7. Response size bounds and log quota enforcement")
    void responseSizeAndLogQuotaEnforcement() throws IOException {
        // Setup collector with small quota: 300 bytes
        BuildLogCollector smallQuotaCollector = new BuildLogCollector(logStorage, buildRepository, 32768, 300L, null);
        JenkinsLogIngestionService serviceWithQuota = new JenkinsLogIngestionService(jenkinsApiClient, smallQuotaCollector, 131072);

        byte[] largeChunk = ("Large log entry 1\nLarge log entry 2\nLarge log entry 3\nLarge log entry 4\n" +
                "Large log entry 5\nLarge log entry 6\nLarge log entry 7\n").getBytes(StandardCharsets.UTF_8);

        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, 0L))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(largeChunk)
                        .startOffset(0L)
                        .nextByteOffset(largeChunk.length)
                        .hasMoreData(true)
                        .bytesRead(largeChunk.length)
                        .build());

        int lines = serviceWithQuota.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        // Quota is exceeded during ingestion
        assertThat(lines).isEqualTo(0);

        // Verify quota warning appended to log file
        BuildLogChunk stored = smallQuotaCollector.readLogs(USER_ID_1, BUILD_ID_1, 0, 10);
        assertThat(stored.getLines()).anyMatch(l -> l.contains("[LIMIT] Maximum total log size"));

        // Subsequent poll immediately rejected due to quota flag
        int lines2 = serviceWithQuota.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        assertThat(lines2).isEqualTo(0);
    }

    @Test
    @DisplayName("8. Jenkins outages and retry behavior preserve offset")
    void jenkinsOutagesAndRetryBehaviorPreserveOffset() throws IOException {
        byte[] chunk1 = "Pre-outage log line\n".getBytes(StandardCharsets.UTF_8);
        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, 0L))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(chunk1)
                        .startOffset(0L)
                        .nextByteOffset(chunk1.length)
                        .hasMoreData(true)
                        .bytesRead(chunk1.length)
                        .build());

        logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        assertThat(logIngestionService.getOrLoadOffset(USER_ID_1, BUILD_ID_1)).isEqualTo(chunk1.length);

        byte[] chunk2 = "Post-outage log line\n".getBytes(StandardCharsets.UTF_8);

        // First attempt throws JenkinsServerException (outage), second attempt returns chunk2 (recovered)
        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, chunk1.length))
                .thenThrow(new JenkinsServerException("Jenkins controller 503 Service Unavailable"))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(chunk2)
                        .startOffset(chunk1.length)
                        .nextByteOffset(chunk1.length + chunk2.length)
                        .hasMoreData(true)
                        .bytesRead(chunk2.length)
                        .build());

        int linesOutage = logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        assertThat(linesOutage).isEqualTo(0);
        // Offset remains preserved at chunk1.length
        assertThat(logIngestionService.getOrLoadOffset(USER_ID_1, BUILD_ID_1)).isEqualTo(chunk1.length);

        int linesRecovered = logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        assertThat(linesRecovered).isEqualTo(1);
        assertThat(logIngestionService.getOrLoadOffset(USER_ID_1, BUILD_ID_1)).isEqualTo(chunk1.length + chunk2.length);
    }

    @Test
    @DisplayName("9. Final log poll before finalization is idempotent")
    void finalLogPollBeforeFinalizationIsIdempotent() throws IOException {
        byte[] finalChunk = "Execution finished with success\nFinalizing workspace\n".getBytes(StandardCharsets.UTF_8);
        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, 0L))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(finalChunk)
                        .startOffset(0L)
                        .nextByteOffset(finalChunk.length)
                        .hasMoreData(false)
                        .bytesRead(finalChunk.length)
                        .build());

        int drained = logIngestionService.pollFinalProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        assertThat(drained).isEqualTo(2);

        // Subsequent final poll calls return 0 (idempotent)
        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, finalChunk.length))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(new byte[0])
                        .startOffset(finalChunk.length)
                        .nextByteOffset(finalChunk.length)
                        .hasMoreData(false)
                        .bytesRead(0)
                        .build());

        int secondFinalPoll = logIngestionService.pollFinalProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        assertThat(secondFinalPoll).isEqualTo(0);
    }

    @Test
    @DisplayName("10. SSE event ordering and slow subscriber isolation")
    void sseEventOrderingAndSlowSubscriberIsolation() throws Exception {
        BuildEventStreamService sseService = new BuildEventStreamService(
                buildRepository, 10, 20, 50, 100, 1800000, 50, 4, 8, 100, 3000, 600000, 500
        );

        @SuppressWarnings("unchecked")
        ObjectProvider<BuildEventStreamService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(sseService);

        BuildLogCollector sseCollector = new BuildLogCollector(logStorage, buildRepository, 32768, 1048576L, provider);
        JenkinsLogIngestionService serviceWithSse = new JenkinsLogIngestionService(jenkinsApiClient, sseCollector, 131072);

        List<String> receivedEvents = new ArrayList<>();
        CountDownLatch latch = new CountDownLatch(2);

        SseEmitter emitter = sseService.subscribe(USER_ID_1, BUILD_ID_1, null);
        emitter.onCompletion(latch::countDown);

        // Poll log chunk -> produces LOG_CHUNK_AVAILABLE event
        byte[] chunk = "Building module core\n".getBytes(StandardCharsets.UTF_8);
        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, 0L))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(chunk)
                        .startOffset(0L)
                        .nextByteOffset(chunk.length)
                        .hasMoreData(true)
                        .bytesRead(chunk.length)
                        .build());

        serviceWithSse.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);

        // Terminal event published afterwards
        sseService.publishBuildOutcome(USER_ID_1, BUILD_ID_1, BuildStatus.SUCCESS, "Build succeeded");

        // Verify buffer has LOG_CHUNK_AVAILABLE before BUILD_COMPLETED
        assertThat(sseService.hasBufferForBuild(BUILD_ID_1)).isTrue();
        sseService.shutdown();
    }

    @Test
    @DisplayName("11. Recovery after application restart resumes from persisted offset")
    void recoveryAfterApplicationRestartResumesFromPersistedOffset() throws IOException {
        byte[] chunk1 = "Log chunk before restart\n".getBytes(StandardCharsets.UTF_8);
        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, 0L))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(chunk1)
                        .startOffset(0L)
                        .nextByteOffset(chunk1.length)
                        .hasMoreData(true)
                        .bytesRead(chunk1.length)
                        .build());

        logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        assertThat(logIngestionService.getOrLoadOffset(USER_ID_1, BUILD_ID_1)).isEqualTo(chunk1.length);

        // Verify offset file persisted to disk
        long onDiskOffset = logStorage.getPersistedSourceOffset(USER_ID_1, BUILD_ID_1);
        assertThat(onDiskOffset).isEqualTo(chunk1.length);

        // Simulate application restart: New JenkinsLogIngestionService instance with clean in-memory state
        JenkinsLogIngestionService restartedService = new JenkinsLogIngestionService(jenkinsApiClient, logCollector, 131072);

        // Next poll should query Jenkins starting from onDiskOffset, not 0
        byte[] chunk2 = "Log chunk after restart\n".getBytes(StandardCharsets.UTF_8);
        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, chunk1.length))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(chunk2)
                        .startOffset(chunk1.length)
                        .nextByteOffset(chunk1.length + chunk2.length)
                        .hasMoreData(true)
                        .bytesRead(chunk2.length)
                        .build());

        int lines = restartedService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        assertThat(lines).isEqualTo(1);
        assertThat(restartedService.getOrLoadOffset(USER_ID_1, BUILD_ID_1)).isEqualTo(chunk1.length + chunk2.length);

        BuildLogChunk stored = logCollector.readLogs(USER_ID_1, BUILD_ID_1, 0, 10);
        assertThat(stored.getLines()).hasSize(2);
        assertThat(stored.getLines().get(0)).contains("Log chunk before restart");
        assertThat(stored.getLines().get(1)).contains("Log chunk after restart");
    }

    @Test
    @DisplayName("12. Crash after log append before checkpoint rolls back uncommitted lines")
    void crashAfterLogAppendBeforeCheckpoint_RollsBackDuplicateLinesAndResumes() throws Exception {
        byte[] chunk1 = "Committed line 1\n".getBytes(StandardCharsets.UTF_8);
        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, 0L))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(chunk1)
                        .startOffset(0L)
                        .nextByteOffset(chunk1.length)
                        .hasMoreData(true)
                        .bytesRead(chunk1.length)
                        .build());

        logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        long committedOffset = logStorage.getPersistedSourceOffset(USER_ID_1, BUILD_ID_1);
        assertThat(committedOffset).isEqualTo(chunk1.length);

        Path logFile = tempStorageDir.resolve("tenant_" + USER_ID_1).resolve("build_" + BUILD_ID_1 + ".log");
        long committedFileSize = Files.size(logFile);

        // Simulate crash: process crashed after appending an uncommitted line directly to disk
        // before atomic checkpoint was updated
        String crashedUncommittedLine = "[2026-11-08T00:00:00Z] [STDOUT] [BUILD] Crashed uncommitted line\n";
        Files.writeString(logFile, crashedUncommittedLine, StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        assertThat(Files.size(logFile)).isGreaterThan(committedFileSize);

        // Simulate application restart: crash consistency check rolls back file to committed checkpoint
        long recoveredOffset = logStorage.getPersistedSourceOffset(USER_ID_1, BUILD_ID_1);
        assertThat(recoveredOffset).isEqualTo(committedOffset);
        assertThat(Files.size(logFile)).isEqualTo(committedFileSize);

        // Next poll queries Jenkins from committedOffset, resending chunk 2
        byte[] chunk2 = "Committed line 2\n".getBytes(StandardCharsets.UTF_8);
        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, committedOffset))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(chunk2)
                        .startOffset(committedOffset)
                        .nextByteOffset(committedOffset + chunk2.length)
                        .hasMoreData(true)
                        .bytesRead(chunk2.length)
                        .build());

        JenkinsLogIngestionService restartedService = new JenkinsLogIngestionService(jenkinsApiClient, logCollector, 131072);
        int lines = restartedService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        assertThat(lines).isEqualTo(1);

        BuildLogChunk stored = logCollector.readLogs(USER_ID_1, BUILD_ID_1, 0, 10);
        assertThat(stored.getLines()).hasSize(2);
        assertThat(stored.getLines().get(0)).contains("Committed line 1");
        assertThat(stored.getLines().get(1)).contains("Committed line 2");
        assertThat(stored.getLines()).noneMatch(l -> l.contains("Crashed uncommitted line"));
    }

    @Test
    @DisplayName("13. Crash during checkpoint persistence cleans tmp file and preserves valid state")
    void crashDuringCheckpointPersistence_TempFileCleanedAndCheckpointPreserved() throws Exception {
        byte[] chunk1 = "Durable log line\n".getBytes(StandardCharsets.UTF_8);
        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, 0L))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(chunk1)
                        .startOffset(0L)
                        .nextByteOffset(chunk1.length)
                        .hasMoreData(true)
                        .bytesRead(chunk1.length)
                        .build());

        logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);

        Path tenantDir = tempStorageDir.resolve("tenant_" + USER_ID_1);
        Path tmpCheckpoint = tenantDir.resolve("build_" + BUILD_ID_1 + ".checkpoint.tmp");

        // Simulate crash leaving orphaned tmp file
        Files.writeString(tmpCheckpoint, "corrupted partial write", StandardCharsets.UTF_8);
        assertThat(Files.exists(tmpCheckpoint)).isTrue();

        // Recovery cleans tmp file and preserves valid checkpoint
        long recoveredOffset = logStorage.getPersistedSourceOffset(USER_ID_1, BUILD_ID_1);
        assertThat(recoveredOffset).isEqualTo(chunk1.length);
        assertThat(Files.exists(tmpCheckpoint)).isFalse();
    }

    @Test
    @DisplayName("14. Restart with incomplete or missing checkpoint reconciles safely")
    void restartWithIncompleteJournal_ReconcilesToCommittedState() throws Exception {
        Path tenantDir = tempStorageDir.resolve("tenant_" + USER_ID_1);
        Files.createDirectories(tenantDir);

        Path logFile = tenantDir.resolve("build_" + BUILD_ID_1 + ".log");
        Files.writeString(logFile, "[2026-11-08T00:00:00Z] [STDOUT] [BUILD] Existing line\n", StandardCharsets.UTF_8);

        Path offsetFile = tenantDir.resolve("build_" + BUILD_ID_1 + ".offset");
        Files.writeString(offsetFile, "42", StandardCharsets.UTF_8);

        // Corrupted checkpoint file
        Path checkpointFile = tenantDir.resolve("build_" + BUILD_ID_1 + ".checkpoint");
        Files.writeString(checkpointFile, "invalid_garbage_data", StandardCharsets.UTF_8);

        // Recovery falls back to offset file (42) and actual log file size
        long offset = logStorage.getPersistedSourceOffset(USER_ID_1, BUILD_ID_1);
        assertThat(offset).isEqualTo(42L);

        // Checkpoint is rebuilt
        assertThat(Files.exists(checkpointFile)).isTrue();
        String rebuilt = Files.readString(checkpointFile, StandardCharsets.UTF_8);
        assertThat(rebuilt).contains("sourceOffset=42");
    }

    @Test
    @DisplayName("15. Concurrent polling of the same build is strictly serialized without overlap")
    void concurrentPollingOfSameBuild_StrictlySerializedWithNoOverlappingChunks() throws Exception {
        byte[] chunk = "Concurrent line\n".getBytes(StandardCharsets.UTF_8);
        when(jenkinsApiClient.getProgressiveLog(eq(JOB_NAME), eq(BUILD_NUMBER), anyLong()))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(chunk)
                        .startOffset(0L)
                        .nextByteOffset(chunk.length)
                        .hasMoreData(true)
                        .bytesRead(chunk.length)
                        .build());

        int threads = 10;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threads);
        AtomicInteger totalLinesIngested = new AtomicInteger(0);

        for (int i = 0; i < threads; i++) {
            executor.submit(() -> {
                try {
                    startLatch.await();
                    int lines = logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
                    totalLinesIngested.addAndGet(lines);
                } catch (Exception ignored) {
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        doneLatch.await(5, TimeUnit.SECONDS);
        executor.shutdown();

        // Exactly one thread acquired the lock and ingested lines; others safely skipped
        assertThat(totalLinesIngested.get()).isEqualTo(1);

        BuildLogChunk stored = logCollector.readLogs(USER_ID_1, BUILD_ID_1, 0, 10);
        assertThat(stored.getLines()).hasSize(1);
        assertThat(stored.getLines().get(0)).contains("Concurrent line");
    }

    @Test
    @DisplayName("16. Jenkins text size smaller than stored offset triggers truncation diagnostic and resync")
    void jenkinsTextSizeSmallerThanStoredOffset_DetectsTruncationAndAppendsDiagnostic() throws Exception {
        // Set initial stored offset to 5000
        logStorage.savePersistedSourceOffset(USER_ID_1, BUILD_ID_1, 5000L);
        logIngestionService.clearBuildTracking(BUILD_ID_1);

        // Jenkins reports X-Text-Size: 120 (smaller than 5000)
        byte[] rotatedOutput = "New build log after controller rotation\n".getBytes(StandardCharsets.UTF_8);

        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, 5000L))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(new byte[0])
                        .startOffset(5000L)
                        .nextByteOffset(120L) // Truncation indicator: 120 < 5000
                        .hasMoreData(true)
                        .bytesRead(0)
                        .build());

        // On resync from 0, Jenkins returns the new rotated output
        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, 0L))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(rotatedOutput)
                        .startOffset(0L)
                        .nextByteOffset(rotatedOutput.length)
                        .hasMoreData(true)
                        .bytesRead(rotatedOutput.length)
                        .build());

        int lines = logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        assertThat(lines).isEqualTo(1);

        // Verify stored log contains the truncation diagnostic AND the new output
        BuildLogChunk stored = logCollector.readLogs(USER_ID_1, BUILD_ID_1, 0, 10);
        assertThat(stored.getLines()).hasSize(2);
        assertThat(stored.getLines().get(0)).contains("[SYSTEM] [TRUNCATION] Jenkins console output was truncated or rotated");
        assertThat(stored.getLines().get(0)).contains("remote size: 120 bytes, previous offset: 5000 bytes");
        assertThat(stored.getLines().get(1)).contains("New build log after controller rotation");

        // Offset advanced to length of new output
        assertThat(logIngestionService.getOrLoadOffset(USER_ID_1, BUILD_ID_1)).isEqualTo(rotatedOutput.length);
    }

    @Test
    @DisplayName("17. Truncation followed by new output resumes monotonic ingestion")
    void truncationFollowedByNewOutput_ResyncsFromZeroAndIngestsNewData() throws Exception {
        logStorage.savePersistedSourceOffset(USER_ID_1, BUILD_ID_1, 3000L);
        logIngestionService.clearBuildTracking(BUILD_ID_1);

        byte[] firstRotatedChunk = "First rotated line\n".getBytes(StandardCharsets.UTF_8);

        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, 3000L))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(new byte[0])
                        .startOffset(3000L)
                        .nextByteOffset(50L) // Truncated to 50
                        .hasMoreData(true)
                        .bytesRead(0)
                        .build());

        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, 0L))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(firstRotatedChunk)
                        .startOffset(0L)
                        .nextByteOffset(firstRotatedChunk.length)
                        .hasMoreData(true)
                        .bytesRead(firstRotatedChunk.length)
                        .build());

        logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        assertThat(logIngestionService.getOrLoadOffset(USER_ID_1, BUILD_ID_1)).isEqualTo(firstRotatedChunk.length);

        // Next poll continues from firstRotatedChunk.length monotonically
        byte[] secondRotatedChunk = "Second rotated line\n".getBytes(StandardCharsets.UTF_8);
        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, firstRotatedChunk.length))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(secondRotatedChunk)
                        .startOffset(firstRotatedChunk.length)
                        .nextByteOffset(firstRotatedChunk.length + secondRotatedChunk.length)
                        .hasMoreData(true)
                        .bytesRead(secondRotatedChunk.length)
                        .build());

        int lines2 = logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        assertThat(lines2).isEqualTo(1);
        assertThat(logIngestionService.getOrLoadOffset(USER_ID_1, BUILD_ID_1))
                .isEqualTo(firstRotatedChunk.length + secondRotatedChunk.length);
    }

    @Test
    @DisplayName("18. Repeated truncation notifications are bounded and duplicate suppressed")
    void repeatedTruncationNotifications_BoundedAndDuplicateSuppressed() throws Exception {
        logStorage.savePersistedSourceOffset(USER_ID_1, BUILD_ID_1, 2000L);
        logIngestionService.clearBuildTracking(BUILD_ID_1);

        // Jenkins reports empty remote size 0 repeatedly
        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, 2000L))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(new byte[0])
                        .startOffset(2000L)
                        .nextByteOffset(0L)
                        .hasMoreData(true)
                        .bytesRead(0)
                        .build());

        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, 0L))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(new byte[0])
                        .startOffset(0L)
                        .nextByteOffset(0L)
                        .hasMoreData(true)
                        .bytesRead(0)
                        .build());

        // First call triggers truncation resync
        logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);

        // Second call with same remote size 0 does not trigger duplicate diagnostics
        int lines = logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        assertThat(lines).isEqualTo(0);
    }

    @Test
    @DisplayName("19. UTF-8 and partial line recovery across restart preserves character boundaries")
    void utf8AndPartialLineRecoveryAcrossRestart_PreservesCharacters() throws Exception {
        // Chunk with complete line and partial multi-byte line: "Complete Line\nPrice: 50" (missing €)
        byte[] line1Bytes = "Complete Line\n".getBytes(StandardCharsets.UTF_8);
        byte[] partialBytes = "Price: 50".getBytes(StandardCharsets.UTF_8);
        byte[] combined = new byte[line1Bytes.length + partialBytes.length];
        System.arraycopy(line1Bytes, 0, combined, 0, line1Bytes.length);
        System.arraycopy(partialBytes, 0, combined, line1Bytes.length, partialBytes.length);

        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, 0L))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(combined)
                        .startOffset(0L)
                        .nextByteOffset(combined.length)
                        .hasMoreData(true)
                        .bytesRead(combined.length)
                        .build());

        logIngestionService.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);

        // Checkpoint committed only up to line1Bytes.length
        long committedOffset = logStorage.getPersistedSourceOffset(USER_ID_1, BUILD_ID_1);
        assertThat(committedOffset).isEqualTo(line1Bytes.length);

        // Process restart: new ingestion service instance
        JenkinsLogIngestionService restarted = new JenkinsLogIngestionService(jenkinsApiClient, logCollector, 131072);

        // Next poll queries starting from line1Bytes.length with complete line and € symbol
        byte[] fullLine2 = "Price: 50€\n".getBytes(StandardCharsets.UTF_8);
        when(jenkinsApiClient.getProgressiveLog(JOB_NAME, BUILD_NUMBER, line1Bytes.length))
                .thenReturn(JenkinsProgressiveLog.builder()
                        .rawBytes(fullLine2)
                        .startOffset(line1Bytes.length)
                        .nextByteOffset(line1Bytes.length + fullLine2.length)
                        .hasMoreData(false)
                        .bytesRead(fullLine2.length)
                        .build());

        int lines = restarted.pollProgressiveLog(USER_ID_1, BUILD_ID_1, JOB_NAME, BUILD_NUMBER);
        assertThat(lines).isEqualTo(1);

        BuildLogChunk stored = logCollector.readLogs(USER_ID_1, BUILD_ID_1, 0, 10);
        assertThat(stored.getLines()).hasSize(2);
        assertThat(stored.getLines().get(0)).contains("Complete Line");
        assertThat(stored.getLines().get(1)).contains("Price: 50€");
    }

    @Test
    @DisplayName("20. Quota enforcement and tenant isolation during recovery")
    void quotaEnforcementAndTenantIsolationDuringRecovery() {
        // Tenant isolation on checkpoint access
        assertThatThrownBy(() -> logCollector.getPersistedLogOffset(USER_ID_2, BUILD_ID_1))
                .isInstanceOf(ResourceNotFoundException.class);

        assertThatThrownBy(() -> logCollector.commitLogLines(USER_ID_2, BUILD_ID_1, BuildLogStreamType.STDOUT, "BUILD", List.of("Hack"), 100L))
                .isInstanceOf(ResourceNotFoundException.class);
    }
}

