package com.platform.cicd.build.log;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.event.BuildEventStreamService;
import com.platform.cicd.common.ResourceNotFoundException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * Service orchestrating log collection, size throttling, secret redaction, and persistence.
 *
 * <p>Security & Operational Boundaries:
 * <ul>
 *   <li>Enforces tenant ownership before appending or reading logs.</li>
 *   <li>Applies automated redaction rules for tokens, keys, passwords, and sensitive headers.</li>
 *   <li>Enforces max event size (default 32KB) and max total log size (default 10MB per build).</li>
 *   <li>Handles partial log chunks safely by flushing trailing newlines.</li>
 *   <li>Never exposes raw credentials or absolute filesystem paths.</li>
 * </ul>
 */
@Service
@Slf4j
public class BuildLogCollector {

    private static final Pattern SENSITIVE_PATTERN = Pattern.compile(
            "(?i)(authorization:\\s*bearer\\s+|password[:=]\\s*|token[:=]\\s*|secret[:=]\\s*|api[_-]?key[:=]\\s*|ghp_[a-zA-Z0-9]{36}|gho_[a-zA-Z0-9]{36}|x-auth-token[:=]\\s*)[^\\s,;\"']+",
            Pattern.CASE_INSENSITIVE
    );

    private final BuildLogStorage logStorage;
    private final BuildRepository buildRepository;
    private final int maxEventSize;
    private final long maxTotalLogSize;
    private final org.springframework.beans.factory.ObjectProvider<BuildEventStreamService> eventStreamServiceProvider;
    private final ConcurrentHashMapTracking totalBytesPerBuild = new ConcurrentHashMapTracking();

    @Autowired
    public BuildLogCollector(
            BuildLogStorage logStorage,
            BuildRepository buildRepository,
            @Value("${app.build.logs.max-event-size-bytes:32768}") int maxEventSize,
            @Value("${app.build.logs.max-total-size-bytes:10485760}") long maxTotalLogSize,
            org.springframework.beans.factory.ObjectProvider<BuildEventStreamService> eventStreamServiceProvider) {
        this.logStorage = logStorage;
        this.buildRepository = buildRepository;
        this.maxEventSize = maxEventSize > 0 ? maxEventSize : 32768;
        this.maxTotalLogSize = maxTotalLogSize > 0 ? maxTotalLogSize : 10485760L;
        this.eventStreamServiceProvider = eventStreamServiceProvider;
    }

    public BuildLogCollector(
            BuildLogStorage logStorage,
            BuildRepository buildRepository,
            int maxEventSize,
            long maxTotalLogSize) {
        this(logStorage, buildRepository, maxEventSize, maxTotalLogSize, null);
    }

    /**
     * Appends a batch of log event lines for a build with secret redaction and quota enforcement.
     *
     * @param trustedUserId Authenticated tenant user ID owning the build
     * @param buildId ID of the build
     * @param streamType Source channel (STDOUT, STDERR, STAGE_EVENT)
     * @param stageName Active stage name (optional)
     * @param rawMessages Raw message lines
     * @return Canonical relative storage URI
     * @throws IOException if append fails
     */
    public String appendLogLines(Long trustedUserId,
                                 Long buildId,
                                 BuildLogStreamType streamType,
                                 String stageName,
                                 List<String> rawMessages) throws IOException {
        validateTenantAccess(trustedUserId, buildId);

        if (rawMessages == null || rawMessages.isEmpty()) {
            return logStorage.appendLog(trustedUserId, buildId, "");
        }

        String streamTag = streamType != null ? streamType.name() : "STDOUT";
        String stageTag = (stageName != null && !stageName.isBlank()) ? stageName.trim() : "GENERAL";
        String timestamp = Instant.now().toString();

        List<String> formattedLines = new ArrayList<>(rawMessages.size());
        long batchSize = 0;

        for (String rawMessage : rawMessages) {
            if (rawMessage == null) rawMessage = "";

            // 1. Enforce per-event max size
            String truncatedMessage = rawMessage;
            if (truncatedMessage.length() > maxEventSize) {
                truncatedMessage = truncatedMessage.substring(0, maxEventSize) + " ... [TRUNCATED DUE TO EVENT SIZE LIMIT]";
            }

            // 2. Secret Redaction
            String redactedMessage = redactSecrets(truncatedMessage);

            // 3. Format structured log entry
            String formattedLine = String.format("[%s] [%s] [%s] %s", timestamp, streamTag, stageTag, redactedMessage);
            formattedLines.add(formattedLine);
            batchSize += formattedLine.length() + 1; // +1 for newline
        }

        // 4. Check total size limit per build
        long projectedSize = totalBytesPerBuild.addAndGet(buildId, batchSize);
        if (projectedSize > maxTotalLogSize) {
            String limitWarning = String.format("[%s] [SYSTEM] [LIMIT] Maximum total log size (%d bytes) exceeded. Further output truncated.",
                    Instant.now(), maxTotalLogSize);
            logStorage.appendLog(trustedUserId, buildId, limitWarning);
            throw new IllegalStateException("Build log size exceeded quota of " + maxTotalLogSize + " bytes");
        }

        String result = logStorage.appendLogs(trustedUserId, buildId, formattedLines);
        publishLogNotificationSafely(trustedUserId, buildId, projectedSize, formattedLines.size());
        return result;
    }

    /**
     * Appends a log event line for a build.
     *
     * @param trustedUserId Authenticated tenant user ID owning the build
     * @param buildId ID of the build
     * @param streamType Source channel (STDOUT, STDERR, STAGE_EVENT)
     * @param stageName Active stage name (optional)
     * @param rawMessage Raw message text
     * @return Canonical relative storage URI
     * @throws IOException if append fails
     */
    public String appendLog(Long trustedUserId,
                            Long buildId,
                            BuildLogStreamType streamType,
                            String stageName,
                            String rawMessage) throws IOException {
        return appendLogLines(trustedUserId, buildId, streamType, stageName, Collections.singletonList(rawMessage));
    }

    /**
     * Durably commits a batch of log event lines for a build with secret redaction, quota enforcement,
     * and atomic source offset checkpointing.
     *
     * @param trustedUserId Authenticated tenant user ID owning the build
     * @param buildId ID of the build
     * @param streamType Source channel (STDOUT, STDERR, STAGE_EVENT)
     * @param stageName Active stage name (optional)
     * @param rawMessages Raw message lines
     * @param newSourceOffset The new source byte offset to checkpoint
     * @return Canonical relative storage URI
     * @throws IOException if commit fails
     */
    public String commitLogLines(Long trustedUserId,
                                 Long buildId,
                                 BuildLogStreamType streamType,
                                 String stageName,
                                 List<String> rawMessages,
                                 long newSourceOffset) throws IOException {
        validateTenantAccess(trustedUserId, buildId);

        if (rawMessages == null || rawMessages.isEmpty()) {
            logStorage.savePersistedSourceOffset(trustedUserId, buildId, newSourceOffset);
            return logStorage.appendLog(trustedUserId, buildId, "");
        }

        String streamTag = streamType != null ? streamType.name() : "STDOUT";
        String stageTag = (stageName != null && !stageName.isBlank()) ? stageName.trim() : "GENERAL";
        String timestamp = Instant.now().toString();

        List<String> formattedLines = new ArrayList<>(rawMessages.size());
        long batchSize = 0;

        for (String rawMessage : rawMessages) {
            if (rawMessage == null) rawMessage = "";

            // 1. Enforce per-event max size
            String truncatedMessage = rawMessage;
            if (truncatedMessage.length() > maxEventSize) {
                truncatedMessage = truncatedMessage.substring(0, maxEventSize) + " ... [TRUNCATED DUE TO EVENT SIZE LIMIT]";
            }

            // 2. Secret Redaction
            String redactedMessage = redactSecrets(truncatedMessage);

            // 3. Format structured log entry
            String formattedLine = String.format("[%s] [%s] [%s] %s", timestamp, streamTag, stageTag, redactedMessage);
            formattedLines.add(formattedLine);
            batchSize += formattedLine.length() + 1; // +1 for newline
        }

        // 4. Check total size limit per build
        long projectedSize = totalBytesPerBuild.addAndGet(buildId, batchSize);
        if (projectedSize > maxTotalLogSize) {
            String limitWarning = String.format("[%s] [SYSTEM] [LIMIT] Maximum total log size (%d bytes) exceeded. Further output truncated.",
                    Instant.now(), maxTotalLogSize);
            logStorage.appendLog(trustedUserId, buildId, limitWarning);
            throw new IllegalStateException("Build log size exceeded quota of " + maxTotalLogSize + " bytes");
        }

        String result = logStorage.commitLogChunk(trustedUserId, buildId, formattedLines, newSourceOffset);
        publishLogNotificationSafely(trustedUserId, buildId, projectedSize, formattedLines.size());
        return result;
    }

    public long getPersistedLogOffset(Long trustedUserId, Long buildId) throws IOException {
        validateTenantAccess(trustedUserId, buildId);
        return logStorage.getPersistedSourceOffset(trustedUserId, buildId);
    }

    public void savePersistedLogOffset(Long trustedUserId, Long buildId, long offset) throws IOException {
        validateTenantAccess(trustedUserId, buildId);
        logStorage.savePersistedSourceOffset(trustedUserId, buildId, offset);
    }

    /**
     * Reads a paginated chunk of log entries.
     */
    public BuildLogChunk readLogs(Long trustedUserId, Long buildId, long byteOffset, int maxLines) throws IOException {
        validateTenantAccess(trustedUserId, buildId);
        return logStorage.readLog(trustedUserId, buildId, byteOffset, maxLines);
    }

    /**
     * Finalizes the log stream upon build completion.
     */
    public String finalizeLog(Long trustedUserId, Long buildId) throws IOException {
        validateTenantAccess(trustedUserId, buildId);
        return logStorage.finalizeLog(trustedUserId, buildId);
    }

    public boolean hasLog(Long trustedUserId, Long buildId) {
        if (trustedUserId == null || buildId == null) {
            return false;
        }
        return logStorage.hasLog(trustedUserId, buildId);
    }

    private void validateTenantAccess(Long trustedUserId, Long buildId) {
        if (trustedUserId == null || trustedUserId <= 0) {
            throw new IllegalArgumentException("Invalid trustedUserId: " + trustedUserId);
        }
        if (buildId == null || buildId <= 0) {
            throw new IllegalArgumentException("Invalid buildId: " + buildId);
        }

        // Query database to ensure build exists and belongs to the specified tenant
        Build build = buildRepository.findByIdAndUserId(buildId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Build not found or tenant access denied for build ID: " + buildId));
    }

    public static String redactSecrets(String text) {
        if (text == null || text.isBlank()) {
            return text;
        }
        return com.platform.cicd.common.SecureLogSanitizer.sanitize(text);
    }

    private void publishLogNotificationSafely(Long trustedUserId, Long buildId, long currentSize, int lineCount) {
        if (eventStreamServiceProvider == null) return;
        try {
            BuildEventStreamService streamService = eventStreamServiceProvider.getIfAvailable();
            if (streamService != null) {
                streamService.publishLogAvailable(trustedUserId, buildId, currentSize, Math.max(1, lineCount));
            }
        } catch (Exception ignored) {
        }
    }

    private static class ConcurrentHashMapTracking {
        private final java.util.concurrent.ConcurrentHashMap<Long, AtomicLong> map = new java.util.concurrent.ConcurrentHashMap<>();

        public long addAndGet(Long buildId, long delta) {
            return map.computeIfAbsent(buildId, k -> new AtomicLong(0)).addAndGet(delta);
        }
    }
}

