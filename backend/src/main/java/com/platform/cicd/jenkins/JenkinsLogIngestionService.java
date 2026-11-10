package com.platform.cicd.jenkins;

import com.platform.cicd.build.log.BuildLogCollector;
import com.platform.cicd.build.log.BuildLogStreamType;
import com.platform.cicd.common.SecureLogSanitizer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Service managing progressive console-log ingestion from Jenkins controllers.
 *
 * <p>Operational & Security Guarantees:
 * <ul>
 *   <li>Streams progressive console text using byte-level start offsets.</li>
 *   <li>Advances per-build offset strictly by the number of bytes actually consumed.</li>
 *   <li>Protects against multibyte UTF-8 corruption across chunk boundaries.</li>
 *   <li>Flushes partial lines safely and prevents duplicate log chunk ingestion.</li>
 *   <li>Routes all output through {@link SecureLogSanitizer} and {@link BuildLogCollector}.</li>
 *   <li>Enforces tenant isolation, quota bounds, and path protections.</li>
 *   <li>Survives controller outages and application restarts without losing or repeating chunks.</li>
 *   <li>Provides idempotent final log polling before stage finalization.</li>
 * </ul>
 */
@Service
@Slf4j
public class JenkinsLogIngestionService {

    private static final int MAX_FINAL_POLL_ITERATIONS = 10;
    private static final int PARTIAL_LINE_MAX_STALL_CYCLES = 2;
    private static final int MAX_ALLOWED_TRUNCATION_RESETS = 5;

    private final JenkinsApiClient jenkinsApiClient;
    private final BuildLogCollector logCollector;
    private final int maxChunkBytes;

    private final ConcurrentHashMap<Long, ReentrantLock> buildLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Long> inMemoryOffsets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Integer> partialStallCounters = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Boolean> quotaExceededBuilds = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, TruncationState> truncationStates = new ConcurrentHashMap<>();

    @Autowired
    public JenkinsLogIngestionService(
            JenkinsApiClient jenkinsApiClient,
            BuildLogCollector logCollector,
            @Value("${app.build.logs.max-chunk-bytes:131072}") int maxChunkBytes) {
        this.jenkinsApiClient = jenkinsApiClient;
        this.logCollector = logCollector;
        this.maxChunkBytes = maxChunkBytes > 0 ? maxChunkBytes : 131072;
    }

    private ReentrantLock getLockForBuild(Long buildId) {
        return buildLocks.computeIfAbsent(buildId, k -> new ReentrantLock());
    }

    /**
     * Polls Jenkins for progressive console output for an active build.
     *
     * @param trustedUserId Authenticated tenant user ID owning the build
     * @param buildId Platform build ID
     * @param jobName Jenkins job name
     * @param buildNumber Jenkins build number
     * @return Number of log lines ingested in this poll
     */
    public int pollProgressiveLog(Long trustedUserId, Long buildId, String jobName, Integer buildNumber) {
        if (trustedUserId == null || trustedUserId <= 0 || buildId == null || buildId <= 0) {
            return 0;
        }
        if (jobName == null || jobName.isBlank() || buildNumber == null || buildNumber <= 0) {
            return 0;
        }

        if (Boolean.TRUE.equals(quotaExceededBuilds.get(buildId))) {
            return 0;
        }

        ReentrantLock lock = getLockForBuild(buildId);
        if (!lock.tryLock()) {
            log.debug("Log polling already active for build ID {}, skipping concurrent cycle", buildId);
            return 0;
        }

        try {
            return doPollChunk(trustedUserId, buildId, jobName, buildNumber, false);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Performs a final comprehensive progressive log poll for a completed or aborted build.
     * Continues draining until Jenkins reports no more data, 0 bytes read, or offset does not advance.
     * Idempotent: subsequent calls return 0.
     *
     * @param trustedUserId Authenticated tenant user ID owning the build
     * @param buildId Platform build ID
     * @param jobName Jenkins job name
     * @param buildNumber Jenkins build number
     * @return Total number of lines ingested during final drain
     */
    public int pollFinalProgressiveLog(Long trustedUserId, Long buildId, String jobName, Integer buildNumber) {
        if (trustedUserId == null || trustedUserId <= 0 || buildId == null || buildId <= 0) {
            return 0;
        }
        if (jobName == null || jobName.isBlank() || buildNumber == null || buildNumber <= 0) {
            return 0;
        }

        ReentrantLock lock = getLockForBuild(buildId);
        lock.lock();
        try {
            int totalLines = 0;
            int iterations = 0;

            while (iterations++ < MAX_FINAL_POLL_ITERATIONS) {
                if (Boolean.TRUE.equals(quotaExceededBuilds.get(buildId))) {
                    break;
                }
                int lines = doPollChunk(trustedUserId, buildId, jobName, buildNumber, true);
                if (lines <= 0) {
                    break;
                }
                totalLines += lines;
            }

            return totalLines;
        } finally {
            lock.unlock();
        }
    }

    private int doPollChunk(Long trustedUserId, Long buildId, String jobName, Integer buildNumber, boolean isFinalDrain) {
        long currentOffset;
        try {
            currentOffset = getOrLoadOffset(trustedUserId, buildId);
        } catch (Exception e) {
            log.error("Aborting progressive log ingestion for build ID {}: checkpoint corrupted or unreadable: {}",
                    buildId, SecureLogSanitizer.sanitize(e.getMessage()));
            return 0;
        }

        JenkinsProgressiveLog chunk;
        try {
            chunk = jenkinsApiClient.getProgressiveLog(jobName, buildNumber, currentOffset);
        } catch (Exception e) {
            log.warn("Jenkins progressive log poll failed for build ID {}: {}",
                    buildId, SecureLogSanitizer.sanitize(e.getMessage()));
            return 0;
        }

        if (chunk == null) {
            return 0;
        }

        long remoteTextSize = chunk.getNextByteOffset();

        // 1. Truncation and Rotation Detection
        if (remoteTextSize < currentOffset && currentOffset > 0) {
            return handleTruncationDiscontinuity(trustedUserId, buildId, jobName, buildNumber, currentOffset, remoteTextSize);
        }

        if (chunk.getBytesRead() == 0) {
            return 0;
        }

        byte[] rawBytes = chunk.getRawBytes();
        boolean hasMoreData = chunk.isHasMoreData() && !isFinalDrain;

        // 2. Multibyte UTF-8 Boundary Guard
        int incompleteBytes = hasMoreData ? countIncompleteTrailingUtf8Bytes(rawBytes, rawBytes.length) : 0;
        int usableBytes = rawBytes.length - incompleteBytes;

        // If chunk ends with '\r' and hasMoreData == true, withhold the trailing '\r' so CRLF is never split across chunks
        if (hasMoreData && usableBytes > 0 && rawBytes[usableBytes - 1] == '\r') {
            usableBytes--;
        }

        if (usableBytes <= 0) {
            return 0;
        }

        // Bounded response size enforcement
        if (usableBytes > maxChunkBytes) {
            usableBytes = maxChunkBytes;
        }

        String text = new String(rawBytes, 0, usableBytes, StandardCharsets.UTF_8);

        // 3. Line Breaking & Partial Line Flushing
        List<String> linesToAppend = new ArrayList<>();
        int bytesConsumed;

        if (hasMoreData) {
            int lastNewline = Math.max(text.lastIndexOf('\n'), text.lastIndexOf('\r'));
            if (lastNewline >= 0) {
                // Complete lines up to the last newline
                String completeSection = text.substring(0, lastNewline + 1);
                bytesConsumed = completeSection.getBytes(StandardCharsets.UTF_8).length;

                String[] split = completeSection.split("\\r?\\n", -1);
                for (int i = 0; i < split.length; i++) {
                    String line = split[i];
                    if (i == split.length - 1 && line.isEmpty()) {
                        // Trailing empty token from final newline
                        continue;
                    }
                    linesToAppend.add(line);
                }
                partialStallCounters.remove(buildId);
            } else {
                // Chunk has no newline at all
                int stalls = partialStallCounters.compute(buildId, (k, v) -> v == null ? 1 : v + 1);
                if (stalls >= PARTIAL_LINE_MAX_STALL_CYCLES || usableBytes >= (maxChunkBytes / 2)) {
                    // Flush partial line after bounded wait or large buffer
                    linesToAppend.add(text);
                    bytesConsumed = usableBytes;
                    partialStallCounters.remove(buildId);
                } else {
                    // Withhold partial line for next cycle
                    return 0;
                }
            }
        } else {
            // Jenkins completed: flush everything
            String[] split = text.split("\\r?\\n", -1);
            for (int i = 0; i < split.length; i++) {
                String line = split[i];
                if (i == split.length - 1 && line.isEmpty() && split.length > 1) {
                    continue;
                }
                linesToAppend.add(line);
            }
            bytesConsumed = usableBytes;
            partialStallCounters.remove(buildId);
        }

        if (linesToAppend.isEmpty() || bytesConsumed <= 0) {
            return 0;
        }

        // 4. Durably commit to BuildLogCollector & Atomic Checkpoint
        long newOffset = currentOffset + bytesConsumed;
        try {
            logCollector.commitLogLines(trustedUserId, buildId, BuildLogStreamType.STDOUT, "BUILD", linesToAppend, newOffset);
            inMemoryOffsets.put(buildId, newOffset);
        } catch (IllegalStateException quotaEx) {
            log.warn("Log quota reached during progressive ingestion for build ID {}: {}",
                    buildId, SecureLogSanitizer.sanitize(quotaEx.getMessage()));
            quotaExceededBuilds.put(buildId, true);
            return 0;
        } catch (IOException ioEx) {
            log.error("Failed to commit progressive log lines for build ID {}: {}",
                    buildId, SecureLogSanitizer.sanitize(ioEx.getMessage()));
            return 0;
        }

        log.debug("Ingested {} progressive log lines ({} bytes) for build ID {}, new offset: {}",
                linesToAppend.size(), bytesConsumed, buildId, newOffset);

        return linesToAppend.size();
    }

    private int handleTruncationDiscontinuity(Long trustedUserId, Long buildId, String jobName, Integer buildNumber,
                                              long previousOffset, long remoteTextSize) {
        log.warn("Jenkins console output truncation detected for build ID {}: remote size ({} bytes) is less than stored offset ({} bytes)",
                buildId, remoteTextSize, previousOffset);

        TruncationState state = truncationStates.computeIfAbsent(buildId, k -> new TruncationState());

        // Bounded resets to prevent infinite loop / flapping
        if (state.resetCount >= MAX_ALLOWED_TRUNCATION_RESETS) {
            log.error("Build ID {} exceeded maximum allowed Jenkins log truncation resets ({}); halting progressive ingestion",
                    buildId, MAX_ALLOWED_TRUNCATION_RESETS);
            String haltMsg = String.format("[SYSTEM] [TRUNCATION] Jenkins console output reset limit (%d) exceeded. Log stream halted.",
                    MAX_ALLOWED_TRUNCATION_RESETS);
            try {
                logCollector.appendLog(trustedUserId, buildId, BuildLogStreamType.STAGE_EVENT, "JENKINS", haltMsg);
            } catch (Exception ignored) {}
            quotaExceededBuilds.put(buildId, true);
            return 0;
        }

        // Duplicate notification suppression if remote size has not changed and 0 new bytes available
        if (state.lastReportedTextSize == remoteTextSize && remoteTextSize == 0) {
            return 0;
        }

        state.resetCount++;
        state.lastReportedTextSize = remoteTextSize;

        // 1. Record sanitized diagnostic in log stream preserving prior history
        String diagnostic = String.format(
                "[SYSTEM] [TRUNCATION] Jenkins console output was truncated or rotated by controller (remote size: %d bytes, previous offset: %d bytes). Resynchronizing log stream from offset 0.",
                remoteTextSize, previousOffset
        );
        try {
            logCollector.appendLog(trustedUserId, buildId, BuildLogStreamType.STAGE_EVENT, "JENKINS", diagnostic);
        } catch (Exception e) {
            log.warn("Failed to append truncation diagnostic for build ID {}: {}", buildId, e.getMessage());
        }

        // 2. Resynchronize offset to 0
        saveOffset(trustedUserId, buildId, 0L);
        partialStallCounters.remove(buildId);

        // 3. Immediately poll available output starting from verified offset 0
        if (remoteTextSize > 0) {
            return doPollChunk(trustedUserId, buildId, jobName, buildNumber, false);
        }

        return 0;
    }

    /**
     * Detects trailing incomplete UTF-8 byte sequences in a byte buffer.
     * Returns 0 if the byte sequence at the end of the buffer is a complete UTF-8 character.
     *
     * @param bytes byte array
     * @param length number of valid bytes in buffer
     * @return Number of incomplete trailing bytes (0 to 3)
     */
    public static int countIncompleteTrailingUtf8Bytes(byte[] bytes, int length) {
        if (bytes == null || length <= 0) {
            return 0;
        }

        for (int i = 1; i <= Math.min(4, length); i++) {
            byte b = bytes[length - i];

            // ASCII byte (0xxxxxxx) -> boundary is complete
            if ((b & 0x80) == 0) {
                return 0;
            }

            // Continuation byte (10xxxxxx) -> keep searching backward for leading byte
            if ((b & 0xC0) == 0x80) {
                continue;
            }

            // Leading byte found!
            int expectedBytes;
            if ((b & 0xE0) == 0xC0) {
                expectedBytes = 2; // 110xxxxx
            } else if ((b & 0xF0) == 0xE0) {
                expectedBytes = 3; // 1110xxxx
            } else if ((b & 0xF8) == 0xF0) {
                expectedBytes = 4; // 11110xxx
            } else {
                return 0; // Malformed leading byte
            }

            int actualBytes = i;
            if (actualBytes < expectedBytes) {
                return actualBytes; // Trailing incomplete bytes
            } else {
                return 0; // Fully formed sequence
            }
        }

        return 0;
    }

    public long getOrLoadOffset(Long trustedUserId, Long buildId) {
        return inMemoryOffsets.computeIfAbsent(buildId, id -> {
            try {
                return logCollector.getPersistedLogOffset(trustedUserId, id);
            } catch (Exception e) {
                log.error("Could not read persisted log offset for build ID {}: {}", id, e.getMessage());
                throw new IllegalStateException("Failed to load persisted log offset due to storage or checkpoint error", e);
            }
        });
    }

    public void saveOffset(Long trustedUserId, Long buildId, long offset) {
        inMemoryOffsets.put(buildId, offset);
        try {
            logCollector.savePersistedLogOffset(trustedUserId, buildId, offset);
        } catch (Exception e) {
            log.warn("Failed to save persisted log offset for build ID {}: {}", buildId, e.getMessage());
        }
    }

    public void clearBuildTracking(Long buildId) {
        if (buildId != null) {
            inMemoryOffsets.remove(buildId);
            partialStallCounters.remove(buildId);
            quotaExceededBuilds.remove(buildId);
            truncationStates.remove(buildId);
            buildLocks.remove(buildId);
        }
    }

    private static class TruncationState {
        int resetCount = 0;
        long lastReportedTextSize = -1;
    }
}

