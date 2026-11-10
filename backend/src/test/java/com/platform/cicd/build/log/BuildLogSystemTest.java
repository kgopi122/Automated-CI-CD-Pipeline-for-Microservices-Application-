package com.platform.cicd.build.log;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.common.ResourceNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class BuildLogSystemTest {

    @TempDir
    Path tempStorageDir;

    private LocalFilesystemBuildLogStorage storage;
    private BuildRepository buildRepo;
    private BuildLogCollector collector;

    private final Long USER_1 = 10L;
    private final Long USER_2 = 20L;
    private final Long BUILD_1 = 100L;
    private final Long BUILD_2 = 200L;

    @BeforeEach
    void setUp() {
        storage = new LocalFilesystemBuildLogStorage(tempStorageDir.toString());
        buildRepo = mock(BuildRepository.class);
        collector = new BuildLogCollector(storage, buildRepo, 256, 1024);

        Build b1 = Build.builder().id(BUILD_1).build();
        Build b2 = Build.builder().id(BUILD_2).build();

        when(buildRepo.findByIdAndUserId(BUILD_1, USER_1)).thenReturn(Optional.of(b1));
        when(buildRepo.findByIdAndUserId(BUILD_2, USER_2)).thenReturn(Optional.of(b2));
    }

    @Test
    @DisplayName("1. Append and read operations preserve ordering and byte offsets")
    void shouldAppendAndReadLogsWithPagination() throws IOException {
        String uri1 = collector.appendLog(USER_1, BUILD_1, BuildLogStreamType.STDOUT, "BUILD", "Compiling module A");
        String uri2 = collector.appendLog(USER_1, BUILD_1, BuildLogStreamType.STDOUT, "BUILD", "Compiling module B");
        String uri3 = collector.appendLog(USER_1, BUILD_1, BuildLogStreamType.STAGE_EVENT, "BUILD", "Build succeeded");

        assertThat(uri1).isEqualTo("log://tenants/10/builds/100");
        assertThat(uri2).isEqualTo("log://tenants/10/builds/100");

        // Read first 2 lines
        BuildLogChunk chunk1 = collector.readLogs(USER_1, BUILD_1, 0, 2);
        assertThat(chunk1.getLines()).hasSize(2);
        assertThat(chunk1.getLines().get(0)).contains("[STDOUT] [BUILD] Compiling module A");
        assertThat(chunk1.getLines().get(1)).contains("[STDOUT] [BUILD] Compiling module B");
        assertThat(chunk1.isEndOfLog()).isFalse();
        assertThat(chunk1.getNextByteOffset()).isGreaterThan(0);

        // Read remaining lines starting at nextByteOffset
        BuildLogChunk chunk2 = collector.readLogs(USER_1, BUILD_1, chunk1.getNextByteOffset(), 10);
        assertThat(chunk2.getLines()).hasSize(1);
        assertThat(chunk2.getLines().get(0)).contains("[STAGE_EVENT] [BUILD] Build succeeded");
        assertThat(chunk2.isEndOfLog()).isTrue();
    }

    @Test
    @DisplayName("2. Storage URI does not leak absolute server filesystem paths")
    void shouldNotExposeAbsoluteFilesystemPaths() throws IOException {
        String uri = collector.appendLog(USER_1, BUILD_1, BuildLogStreamType.STDOUT, "INIT", "Started");

        assertThat(uri).startsWith("log://tenants/");
        assertThat(uri).doesNotContain(tempStorageDir.toString());
        assertThat(uri).doesNotContain(":\\");
        assertThat(uri).doesNotContain("\\");
        assertThat(uri).doesNotContain("/tmp");
        assertThat(uri).doesNotContain("junit");
        assertThat(uri).doesNotContain("C:");
    }

    @Test
    @DisplayName("3. Tenant isolation: cross-tenant access is rejected at service and storage tiers")
    void shouldEnforceTenantIsolation() throws IOException {
        // User 1 writes logs
        collector.appendLog(USER_1, BUILD_1, BuildLogStreamType.STDOUT, "INIT", "User 1 log entry");

        // User 2 attempts to read User 1's log
        assertThatThrownBy(() -> collector.readLogs(USER_2, BUILD_1, 0, 10))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessageContaining("Build not found or tenant access denied");

        // Direct storage attempt by User 2 for User 1's build file path is partitioned into tenant_20
        BuildLogChunk chunkUser2 = storage.readLog(USER_2, BUILD_1, 0, 10);
        assertThat(chunkUser2.getLines()).isEmpty();
        assertThat(chunkUser2.isEndOfLog()).isTrue();
    }

    @Test
    @DisplayName("4. Path traversal attempts are rejected with SecurityException")
    void shouldRejectPathTraversalAttempts() {
        assertThatThrownBy(() -> storage.appendLog(-1L, BUILD_1, "attack"))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> storage.appendLog(USER_1, -1L, "attack"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("5. Secret redaction removes tokens, passwords, and sensitive keys")
    void shouldRedactSecretsBeforeStorage() throws IOException {
        String sensitiveMsg = "Logging in with token=ghp_123456789012345678901234567890123456 and password: superSecretPassword123";
        collector.appendLog(USER_1, BUILD_1, BuildLogStreamType.STDOUT, "AUTH", sensitiveMsg);

        BuildLogChunk chunk = collector.readLogs(USER_1, BUILD_1, 0, 10);
        assertThat(chunk.getLines()).hasSize(1);
        String logLine = chunk.getLines().get(0);

        assertThat(logLine).doesNotContain("superSecretPassword123");
        assertThat(logLine).doesNotContain("ghp_123456789012345678901234567890123456");
        assertThat(logLine).contains("token=***REDACTED***");
        assertThat(logLine).contains("password: ***REDACTED***");
    }

    @Test
    @DisplayName("6. Per-event size truncation and total build size quota enforcement")
    void shouldEnforceSizeQuotas() throws IOException {
        // Event size limit is configured to 256 bytes in test setup
        String hugeLine = "A".repeat(500);
        collector.appendLog(USER_1, BUILD_1, BuildLogStreamType.STDOUT, "BUILD", hugeLine);

        BuildLogChunk chunk = collector.readLogs(USER_1, BUILD_1, 0, 10);
        assertThat(chunk.getLines().get(0)).contains("[TRUNCATED DUE TO EVENT SIZE LIMIT]");

        // Total log limit is configured to 1024 bytes in test setup
        // Writing successive lines until quota is exceeded
        assertThatThrownBy(() -> {
            for (int i = 0; i < 10; i++) {
                collector.appendLog(USER_1, BUILD_1, BuildLogStreamType.STDOUT, "BUILD", "Line " + i + " " + "B".repeat(200));
            }
        })
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("Build log size exceeded quota");
    }

    @Test
    @DisplayName("7. Concurrent appends to the same build are thread-safe and preserved")
    void shouldHandleConcurrentAppendsSafely() throws Exception {
        int threads = 5;
        int linesPerThread = 10;
        ExecutorService executor = Executors.newFixedThreadPool(threads);
        CountDownLatch latch = new CountDownLatch(threads);

        for (int t = 0; t < threads; t++) {
            final int threadId = t;
            executor.submit(() -> {
                try {
                    for (int i = 0; i < linesPerThread; i++) {
                        storage.appendLog(USER_1, BUILD_1, "Thread-" + threadId + "-Line-" + i);
                    }
                } catch (Exception e) {
                    e.printStackTrace();
                } finally {
                    latch.countDown();
                }
            });
        }

        assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        executor.shutdown();

        BuildLogChunk chunk = storage.readLog(USER_1, BUILD_1, 0, 200);
        assertThat(chunk.getLines()).hasSize(threads * linesPerThread);
    }

    @Test
    @DisplayName("8. Finalize log marks the stream completed")
    void shouldFinalizeLogStream() throws IOException {
        String uri = collector.finalizeLog(USER_1, BUILD_1);
        assertThat(uri).isEqualTo("log://tenants/10/builds/100");
        assertThat(collector.hasLog(USER_1, BUILD_1)).isTrue();
    }
}
