package com.platform.cicd.build.log;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class LocalFilesystemBuildLogStorageDurabilityTest {

    @TempDir
    Path tempStorageDir;

    private LocalFilesystemBuildLogStorage logStorage;
    private static final Long USER_ID = 1L;
    private static final Long BUILD_ID = 100L;

    @BeforeEach
    void setUp() {
        logStorage = new LocalFilesystemBuildLogStorage(tempStorageDir.toString());
    }

    private Path getTenantDir() {
        return tempStorageDir.resolve("tenant_" + USER_ID);
    }

    private Path getLogFile() {
        return getTenantDir().resolve("build_" + BUILD_ID + ".log");
    }

    private Path getCheckpointFile() {
        return getTenantDir().resolve("build_" + BUILD_ID + ".checkpoint");
    }

    private Path getTmpCheckpointFile() {
        return getTenantDir().resolve("build_" + BUILD_ID + ".checkpoint.tmp");
    }

    private Path getOffsetFile() {
        return getTenantDir().resolve("build_" + BUILD_ID + ".offset");
    }

    @Test
    @DisplayName("1. Checkpoint corruption and malformed data fails closed without resetting offset")
    void checkpointCorruptionAndMalformedData_FailsClosedWithoutResettingOffset() throws Exception {
        Files.createDirectories(getTenantDir());
        String initialContent = "Committed line 1\nCommitted line 2\n";
        Files.writeString(getLogFile(), initialContent, StandardCharsets.UTF_8);

        // Write corrupted checkpoint with invalid CRC32
        String corruptedContent = "version=1\nsourceOffset=100\nlogFileSize=" + initialContent.getBytes(StandardCharsets.UTF_8).length + "\ncrc32=deadbeef\n";
        Files.writeString(getCheckpointFile(), corruptedContent, StandardCharsets.UTF_8);

        // Calling ensureCrashConsistent or getPersistedSourceOffset must fail closed
        assertThatThrownBy(() -> logStorage.ensureCrashConsistent(USER_ID, BUILD_ID))
                .isInstanceOf(LocalFilesystemBuildLogStorage.CorruptedLogCheckpointException.class)
                .hasMessageContaining("Corrupted checkpoint");

        assertThatThrownBy(() -> logStorage.getPersistedSourceOffset(USER_ID, BUILD_ID))
                .isInstanceOf(LocalFilesystemBuildLogStorage.CorruptedLogCheckpointException.class);

        // Verify committed log file was preserved and NOT truncated or overwritten
        assertThat(Files.readString(getLogFile(), StandardCharsets.UTF_8)).isEqualTo(initialContent);

        // Verify checkpoint file was NOT silently overwritten with offset 0
        assertThat(Files.readString(getCheckpointFile(), StandardCharsets.UTF_8)).isEqualTo(corruptedContent);
    }

    @Test
    @DisplayName("2. Missing checkpoint with existing log file and no offset fails closed")
    void missingCheckpointWithExistingLogFile_WithoutOffset_FailsClosedAndPreservesLog() throws Exception {
        Files.createDirectories(getTenantDir());
        String initialContent = "Valuable existing build logs\nSecond line\n";
        Files.writeString(getLogFile(), initialContent, StandardCharsets.UTF_8);

        // Ensure neither checkpoint nor offset exists
        Files.deleteIfExists(getCheckpointFile());
        Files.deleteIfExists(getOffsetFile());

        // Calling ensureCrashConsistent must fail closed to prevent silent data loss or offset reset
        assertThatThrownBy(() -> logStorage.ensureCrashConsistent(USER_ID, BUILD_ID))
                .isInstanceOf(LocalFilesystemBuildLogStorage.CorruptedLogCheckpointException.class)
                .hasMessageContaining("Missing checkpoint metadata");

        // Verify log file is completely intact
        assertThat(Files.readString(getLogFile(), StandardCharsets.UTF_8)).isEqualTo(initialContent);
    }

    @Test
    @DisplayName("3. Missing checkpoint with legacy offset file migrates safely")
    void missingCheckpointWithExistingLogFile_WithLegacyOffset_MigratesSafely() throws Exception {
        Files.createDirectories(getTenantDir());
        String initialContent = "Migrated log line 1\n";
        Files.writeString(getLogFile(), initialContent, StandardCharsets.UTF_8);
        long actualSize = Files.size(getLogFile());

        // Write legacy offset file
        Files.writeString(getOffsetFile(), "512\n", StandardCharsets.UTF_8);
        Files.deleteIfExists(getCheckpointFile());

        LocalFilesystemBuildLogStorage.LogCheckpoint checkpoint = logStorage.ensureCrashConsistent(USER_ID, BUILD_ID);
        assertThat(checkpoint.getSourceOffset()).isEqualTo(512L);
        assertThat(checkpoint.getLogFileSize()).isEqualTo(actualSize);

        // Checkpoint file should now exist with valid version and CRC32
        assertThat(Files.exists(getCheckpointFile())).isTrue();
        String savedCheckpoint = Files.readString(getCheckpointFile(), StandardCharsets.UTF_8);
        assertThat(savedCheckpoint).contains("version=1");
        assertThat(savedCheckpoint).contains("sourceOffset=512");
        assertThat(savedCheckpoint).contains("logFileSize=" + actualSize);
        assertThat(savedCheckpoint).contains("crc32=");
    }

    @Test
    @DisplayName("4. Checkpoint logFileSize exceeding actual file size fails closed")
    void checkpointSizeExceedingActualLogSize_FailsClosedToProtectDataIntegrity() throws Exception {
        Files.createDirectories(getTenantDir());
        String initialContent = "Short log\n";
        Files.writeString(getLogFile(), initialContent, StandardCharsets.UTF_8);
        long actualSize = Files.size(getLogFile());

        // Create a checkpoint claiming a much larger file size (e.g. 5000 bytes)
        LocalFilesystemBuildLogStorage.LogCheckpoint invalidCheckpoint =
                new LocalFilesystemBuildLogStorage.LogCheckpoint(1, 2500L, actualSize + 5000L);
        Files.writeString(getCheckpointFile(), invalidCheckpoint.serialize(), StandardCharsets.UTF_8);

        assertThatThrownBy(() -> logStorage.ensureCrashConsistent(USER_ID, BUILD_ID))
                .isInstanceOf(LocalFilesystemBuildLogStorage.CorruptedLogCheckpointException.class)
                .hasMessageContaining("checkpoint logFileSize")
                .hasMessageContaining("exceeds actual log file size");

        // Log file is preserved
        assertThat(Files.readString(getLogFile(), StandardCharsets.UTF_8)).isEqualTo(initialContent);
    }

    @Test
    @DisplayName("5. Temporary checkpoint recovery promotes valid tmp file")
    void temporaryCheckpointRecovery_PromotesValidTmpAndCleansUp() throws Exception {
        Files.createDirectories(getTenantDir());
        String initialContent = "First chunk\nSecond chunk\n";
        Files.writeString(getLogFile(), initialContent, StandardCharsets.UTF_8);
        long actualSize = Files.size(getLogFile());

        // Stale permanent checkpoint from first chunk
        LocalFilesystemBuildLogStorage.LogCheckpoint oldCheckpoint =
                new LocalFilesystemBuildLogStorage.LogCheckpoint(1, 50L, 12L);
        Files.writeString(getCheckpointFile(), oldCheckpoint.serialize(), StandardCharsets.UTF_8);

        // Valid tmp checkpoint from interrupted rename
        LocalFilesystemBuildLogStorage.LogCheckpoint tmpCheckpoint =
                new LocalFilesystemBuildLogStorage.LogCheckpoint(1, 150L, actualSize);
        Files.writeString(getTmpCheckpointFile(), tmpCheckpoint.serialize(), StandardCharsets.UTF_8);

        LocalFilesystemBuildLogStorage.LogCheckpoint recovered = logStorage.ensureCrashConsistent(USER_ID, BUILD_ID);
        assertThat(recovered.getSourceOffset()).isEqualTo(150L);
        assertThat(recovered.getLogFileSize()).isEqualTo(actualSize);

        // Tmp file cleaned up and permanent checkpoint updated
        assertThat(Files.exists(getTmpCheckpointFile())).isFalse();
        assertThat(Files.exists(getCheckpointFile())).isTrue();
        assertThat(Files.readString(getCheckpointFile(), StandardCharsets.UTF_8)).contains("sourceOffset=150");
    }

    @Test
    @DisplayName("6. Directory synchronization handles supported and unsupported directories safely")
    void directorySynchronizationBehavior_HandlesSupportedAndUnsupportedSafely() {
        // Valid directory: should execute without exception on both Windows and Linux
        logStorage.syncDirectory(tempStorageDir);

        // Null directory
        logStorage.syncDirectory(null);

        // Non-existent directory
        logStorage.syncDirectory(tempStorageDir.resolve("non_existent_subdir"));

        // File path instead of directory
        Path dummyFile = tempStorageDir.resolve("dummy.txt");
        try {
            Files.writeString(dummyFile, "test", StandardCharsets.UTF_8);
            logStorage.syncDirectory(dummyFile);
        } catch (IOException ignored) {}
    }

    @Test
    @DisplayName("7. Crash recovery handles boundaries: write-crash rollback, tmp promotion, and corrupt tmp")
    void crashRecoveryAtCommitBoundaries() throws Exception {
        Files.createDirectories(getTenantDir());

        // Boundary A: Log written past committed checkpoint -> rollback
        String committedLogs = "Line 1\n";
        Files.writeString(getLogFile(), committedLogs, StandardCharsets.UTF_8);
        long committedSize = Files.size(getLogFile());
        LocalFilesystemBuildLogStorage.LogCheckpoint checkpointA =
                new LocalFilesystemBuildLogStorage.LogCheckpoint(1, 100L, committedSize);
        Files.writeString(getCheckpointFile(), checkpointA.serialize(), StandardCharsets.UTF_8);

        // Simulate crash during write appending uncommitted bytes
        Files.writeString(getLogFile(), "Uncommitted crashed bytes\n", StandardCharsets.UTF_8, StandardOpenOption.APPEND);
        assertThat(Files.size(getLogFile())).isGreaterThan(committedSize);

        LocalFilesystemBuildLogStorage.LogCheckpoint resA = logStorage.ensureCrashConsistent(USER_ID, BUILD_ID);
        assertThat(resA.getSourceOffset()).isEqualTo(100L);
        assertThat(Files.size(getLogFile())).isEqualTo(committedSize);

        // Boundary B: Interrupted atomic rename with valid tmp checkpoint -> promote tmp
        String newLogs = "Line 1\nLine 2\n";
        Files.writeString(getLogFile(), newLogs, StandardCharsets.UTF_8);
        long newSize = Files.size(getLogFile());
        LocalFilesystemBuildLogStorage.LogCheckpoint validTmp =
                new LocalFilesystemBuildLogStorage.LogCheckpoint(1, 200L, newSize);
        Files.writeString(getTmpCheckpointFile(), validTmp.serialize(), StandardCharsets.UTF_8);

        LocalFilesystemBuildLogStorage.LogCheckpoint resB = logStorage.ensureCrashConsistent(USER_ID, BUILD_ID);
        assertThat(resB.getSourceOffset()).isEqualTo(200L);
        assertThat(resB.getLogFileSize()).isEqualTo(newSize);
        assertThat(Files.exists(getTmpCheckpointFile())).isFalse();

        // Boundary C: Crash with corrupted partial tmp file -> discard tmp, preserve permanent checkpoint
        Files.writeString(getTmpCheckpointFile(), "partial junk write", StandardCharsets.UTF_8);
        LocalFilesystemBuildLogStorage.LogCheckpoint resC = logStorage.ensureCrashConsistent(USER_ID, BUILD_ID);
        assertThat(resC.getSourceOffset()).isEqualTo(200L);
        assertThat(Files.exists(getTmpCheckpointFile())).isFalse();
    }

    @Test
    @DisplayName("8. Concurrent commit attempts are strictly serialized per build")
    void concurrentCommitAttempts_StrictlySerializedPerBuild() throws Exception {
        int threadCount = 8;
        int chunksPerThread = 5;
        ExecutorService executor = Executors.newFixedThreadPool(threadCount);
        CountDownLatch startLatch = new CountDownLatch(1);
        CountDownLatch doneLatch = new CountDownLatch(threadCount);
        AtomicInteger failureCount = new AtomicInteger(0);

        for (int i = 0; i < threadCount; i++) {
            final int threadIdx = i;
            executor.submit(() -> {
                try {
                    startLatch.await();
                    for (int j = 0; j < chunksPerThread; j++) {
                        List<String> lines = List.of("Thread-" + threadIdx + "-Chunk-" + j);
                        logStorage.commitLogChunk(USER_ID, BUILD_ID, lines, (threadIdx * 1000L) + j);
                    }
                } catch (Exception e) {
                    failureCount.incrementAndGet();
                } finally {
                    doneLatch.countDown();
                }
            });
        }

        startLatch.countDown();
        assertThat(doneLatch.await(10, TimeUnit.SECONDS)).isTrue();
        executor.shutdown();

        assertThat(failureCount.get()).isEqualTo(0);

        // Verify that the final checkpoint logFileSize matches the exact file size on disk
        long actualFileSize = Files.size(getLogFile());
        LocalFilesystemBuildLogStorage.LogCheckpoint finalCheckpoint = logStorage.ensureCrashConsistent(USER_ID, BUILD_ID);
        assertThat(finalCheckpoint.getLogFileSize()).isEqualTo(actualFileSize);

        // Read all logs and verify total lines
        BuildLogChunk chunk = logStorage.readLog(USER_ID, BUILD_ID, 0, 100);
        assertThat(chunk.getLines()).hasSize(threadCount * chunksPerThread);
    }

    @Test
    @DisplayName("9. Preservation of committed logs during failed recovery")
    void preservationOfCommittedLogsDuringFailedRecovery() throws Exception {
        Files.createDirectories(getTenantDir());
        List<String> originalLines = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            originalLines.add("Committed line " + i);
        }
        String logContent = String.join("\n", originalLines) + "\n";
        Files.writeString(getLogFile(), logContent, StandardCharsets.UTF_8);

        // Corrupt checkpoint with negative numbers
        String malformedCheckpoint = "version=1\nsourceOffset=-9999\nlogFileSize=100\n";
        Files.writeString(getCheckpointFile(), malformedCheckpoint, StandardCharsets.UTF_8);

        // Recovery fails closed
        assertThatThrownBy(() -> logStorage.commitLogChunk(USER_ID, BUILD_ID, List.of("New line"), 50L))
                .isInstanceOf(LocalFilesystemBuildLogStorage.CorruptedLogCheckpointException.class);

        // Verify all 10 committed lines remain 100% byte-for-byte intact
        assertThat(Files.readString(getLogFile(), StandardCharsets.UTF_8)).isEqualTo(logContent);
    }
}

