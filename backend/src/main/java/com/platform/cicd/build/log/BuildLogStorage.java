package com.platform.cicd.build.log;

import java.io.IOException;

/**
 * Storage abstraction for persisting and retrieving build logs.
 *
 * <p>Enforces tenant scoping, byte-offset pagination, append streaming, and path isolation.
 * Abstracted to permit local filesystem implementations for development and S3/object-storage in production.
 */
public interface BuildLogStorage {

    /**
     * Appends a formatted log chunk or event line to the build's log stream.
     *
     * @param trustedUserId Authenticated tenant user ID owning the build
     * @param buildId ID of the build
     * @param formattedLogLine Sanitized, formatted log line to append
     * @return Logical storage URI or relative identifier
     * @throws IOException if append fails
     */
    String appendLog(Long trustedUserId, Long buildId, String formattedLogLine) throws IOException;

    /**
     * Reads a paginated chunk of log lines starting at the given byte offset.
     *
     * @param trustedUserId Authenticated tenant user ID owning the build
     * @param buildId ID of the build
     * @param byteOffset Starting byte position (0 for beginning of log)
     * @param maxLines Maximum lines to return in this chunk
     * @return Paginated log chunk with lines and next byte offset
     * @throws IOException if read fails
     */
    BuildLogChunk readLog(Long trustedUserId, Long buildId, long byteOffset, int maxLines) throws IOException;

    /**
     * Checks if log data is available for the build.
     *
     * @param trustedUserId Authenticated tenant user ID owning the build
     * @param buildId ID of the build
     * @return true if log exists, false otherwise
     */
    boolean hasLog(Long trustedUserId, Long buildId);

    /**
     * Finalizes the log stream for a completed build, marking it sealed.
     *
     * @param trustedUserId Authenticated tenant user ID owning the build
     * @param buildId ID of the build
     * @return Canonical relative storage URI
     * @throws IOException if finalization fails
     */
    String finalizeLog(Long trustedUserId, Long buildId) throws IOException;

    /**
     * Appends a batch of formatted log lines to the build's log stream.
     *
     * @param trustedUserId Authenticated tenant user ID owning the build
     * @param buildId ID of the build
     * @param formattedLogLines List of sanitized, formatted log lines to append
     * @return Logical storage URI or relative identifier
     * @throws IOException if append fails
     */
    default String appendLogs(Long trustedUserId, Long buildId, java.util.List<String> formattedLogLines) throws IOException {
        String lastUri = null;
        if (formattedLogLines != null) {
            for (String line : formattedLogLines) {
                lastUri = appendLog(trustedUserId, buildId, line);
            }
        }
        return lastUri;
    }

    /**
     * Retrieves the last persisted source byte offset for progressive log polling.
     * Returns 0 if no offset has been saved.
     *
     * @param trustedUserId Authenticated tenant user ID owning the build
     * @param buildId ID of the build
     * @return Persisted source byte offset
     * @throws IOException if checkpoint is corrupted or inaccessible
     */
    default long getPersistedSourceOffset(Long trustedUserId, Long buildId) throws IOException {
        return 0L;
    }

    /**
     * Persists the source byte offset for progressive log polling.
     *
     * @param trustedUserId Authenticated tenant user ID owning the build
     * @param buildId ID of the build
     * @param offset Source byte offset to persist
     * @throws IOException if persistence fails
     */
    default void savePersistedSourceOffset(Long trustedUserId, Long buildId, long offset) throws IOException {
    }

    /**
     * Durably commits a batch of formatted log lines and atomically advances the source checkpoint.
     *
     * <p>Guarantees crash-consistency: if a crash occurs during append, recovery rolls back uncommitted
     * log data to the last committed checkpoint.
     *
     * @param trustedUserId Authenticated tenant user ID owning the build
     * @param buildId ID of the build
     * @param formattedLogLines List of sanitized, formatted log lines to append
     * @param newSourceOffset The new source byte offset to checkpoint
     * @return Logical storage URI
     * @throws IOException if commit or persistence fails
     */
    default String commitLogChunk(Long trustedUserId, Long buildId, java.util.List<String> formattedLogLines, long newSourceOffset) throws IOException {
        String uri = appendLogs(trustedUserId, buildId, formattedLogLines);
        savePersistedSourceOffset(trustedUserId, buildId, newSourceOffset);
        return uri;
    }
}

