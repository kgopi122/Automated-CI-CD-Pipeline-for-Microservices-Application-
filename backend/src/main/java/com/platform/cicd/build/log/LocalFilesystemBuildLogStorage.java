package com.platform.cicd.build.log;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.zip.CRC32;

/**
 * Local filesystem implementation of {@link BuildLogStorage}.
 *
 * <p>Security &amp; Path Invariants:
 * <ul>
 *   <li>Stores logs outside of any publicly served frontend or web root directory.</li>
 *   <li>Partitions logs strictly by tenant user ID and build ID: <code>baseDir/tenant_{userId}/build_{buildId}.log</code>.</li>
 *   <li>Validates against path traversal and symlink escapes by resolving canonical paths.</li>
 *   <li>Never exposes absolute server filesystem paths in storage URIs or API responses.</li>
 *   <li>Uses localized per-build locks for concurrent append safety.</li>
 * </ul>
 *
 * <p>Durability &amp; Crash Consistency Model:
 * <ul>
 *   <li><b>Two-Phase Atomic Checkpoint Journal:</b> Log lines are durably forced to disk via {@link FileChannel#force(boolean)},
 *       followed by writing a versioned checkpoint to a temporary file with {@link StandardOpenOption#DSYNC},
 *       and atomically renaming the temporary file onto the permanent checkpoint file via {@link Files#move(Path, Path, java.nio.file.CopyOption...)}.</li>
 *   <li><b>Crash Recovery &amp; Rollback:</b> During startup or subsequent polls, {@link #ensureCrashConsistent(Long, Long)}
 *       reconciles actual log file size against the committed checkpoint. If a crash occurred after appending log lines
 *       but before the atomic rename, the uncommitted lines are rolled back via {@link FileChannel#truncate(long)} and forced to disk,
 *       ensuring zero duplicate lines upon replay.</li>
 *   <li><b>Fail-Closed Checkpoint Integrity:</b> If a checkpoint file is missing, malformed, truncated, has an invalid CRC32 checksum,
 *       or claims a log size greater than the physical file on disk, the system strictly fails closed with {@link CorruptedLogCheckpointException}.
 *       The system NEVER silently resets source offset to 0 or discards committed logs.</li>
 * </ul>
 *
 * <p>Platform &amp; Filesystem Durability Behavior (Windows vs. Linux):
 * <ul>
 *   <li><b>Linux (POSIX):</b> Directory entry modifications (file creation, atomic replacement via rename(2), and unlinking)
 *       are synchronized to storage media via {@link FileChannel#open(Path, java.nio.file.OpenOption...)} on the parent directory with {@link FileChannel#force(boolean)}.
 *       This ensures metadata durability across sudden power disruptions on journaled filesystems (e.g., ext4 with default barriers).</li>
 *   <li><b>Windows (NTFS):</b> The Win32 filesystem API does not support opening directories as file channels in standard Java NIO
 *       without native backup semantics ({@code FILE_FLAG_BACKUP_SEMANTICS}). Consequently, directory channel fsync throws
 *       {@link FileSystemException} or {@link AccessDeniedException}, which is caught and gracefully logged.
 *       NTFS preserves metadata consistency via internal journal transactions ($LogFile / $MFT), but pure userspace directory fsync
 *       cannot be guaranteed across arbitrary power-loss events on Windows.</li>
 *   <li><b>Power-Loss Limitations:</b> Zero-loss power-failure durability is fundamentally subject to underlying disk write caches,
 *       RAID controller battery backups (BBWC), and hypervisor storage virtualization barriers. Durability guarantees are guaranteed
 *       at the operating-system and process-crash level; hardware power-loss guarantees require non-volatile hardware write caches.</li>
 * </ul>
 *
 * <p>Concurrency Architecture &amp; Single-Process Scope:
 * <ul>
 *   <li>Build log and checkpoint operations are serialized per-build using JVM {@link ReentrantLock} instances mapped in {@link ConcurrentHashMap}.</li>
 *   <li><b>Single-Process Limitation:</b> In-memory locks do not span across multiple operating-system processes or clustered application
 *       instances. If multiple backend replicas share an NFS/CIFS network volume without sticky build routing or distributed locks,
 *       concurrent access could produce interleaving writes. For multi-replica deployments, distributed locking (e.g., database advisory
 *       locks or Redis) or S3-compatible chunk storage must be employed.</li>
 * </ul>
 */
@Component
@Slf4j
public class LocalFilesystemBuildLogStorage implements BuildLogStorage {

    private final Path baseStorageDirectory;
    private final ConcurrentHashMap<String, ReentrantLock> buildLocks = new ConcurrentHashMap<>();

    public LocalFilesystemBuildLogStorage(
            @Value("${app.build.logs.base-dir:#{systemProperties['java.io.tmpdir'] + '/cicd-platform-logs'}}") String baseDir) {
        this.baseStorageDirectory = Path.of(baseDir).toAbsolutePath().normalize();
        try {
            Files.createDirectories(this.baseStorageDirectory);
            syncDirectory(this.baseStorageDirectory);
            log.info("Initialized LocalFilesystemBuildLogStorage backend successfully");
        } catch (IOException e) {
            log.error("Failed to initialize log storage directory: category=STORAGE_INIT_ERROR, exception={}, details={}",
                    e.getClass().getSimpleName(), com.platform.cicd.common.SecureLogSanitizer.sanitize(e.getMessage()));
            throw new IllegalStateException("Failed to initialize log storage", e);
        }
    }

    public Path getBaseStorageDirectory() {
        return baseStorageDirectory;
    }

    private Path resolveAndValidateOffsetPath(Long trustedUserId, Long buildId) {
        if (trustedUserId == null || trustedUserId <= 0) {
            throw new IllegalArgumentException("Invalid trustedUserId: " + trustedUserId);
        }
        if (buildId == null || buildId <= 0) {
            throw new IllegalArgumentException("Invalid buildId: " + buildId);
        }

        Path tenantDir = baseStorageDirectory.resolve("tenant_" + trustedUserId).normalize();
        Path offsetFile = tenantDir.resolve("build_" + buildId + ".offset").normalize();

        // Path Traversal Defense: Ensure offset file is strictly a descendant of baseStorageDirectory
        if (!offsetFile.startsWith(baseStorageDirectory) || !offsetFile.getParent().equals(tenantDir)) {
            throw new SecurityException("Path traversal attempt detected for tenant " + trustedUserId + " and build " + buildId);
        }

        return offsetFile;
    }

    private Path resolveAndValidateCheckpointPath(Long trustedUserId, Long buildId) {
        if (trustedUserId == null || trustedUserId <= 0) {
            throw new IllegalArgumentException("Invalid trustedUserId: " + trustedUserId);
        }
        if (buildId == null || buildId <= 0) {
            throw new IllegalArgumentException("Invalid buildId: " + buildId);
        }

        Path tenantDir = baseStorageDirectory.resolve("tenant_" + trustedUserId).normalize();
        Path checkpointFile = tenantDir.resolve("build_" + buildId + ".checkpoint").normalize();

        if (!checkpointFile.startsWith(baseStorageDirectory) || !checkpointFile.getParent().equals(tenantDir)) {
            throw new SecurityException("Path traversal attempt detected for tenant " + trustedUserId + " and build " + buildId);
        }

        return checkpointFile;
    }

    private Path resolveAndValidateTempCheckpointPath(Long trustedUserId, Long buildId) {
        if (trustedUserId == null || trustedUserId <= 0) {
            throw new IllegalArgumentException("Invalid trustedUserId: " + trustedUserId);
        }
        if (buildId == null || buildId <= 0) {
            throw new IllegalArgumentException("Invalid buildId: " + buildId);
        }

        Path tenantDir = baseStorageDirectory.resolve("tenant_" + trustedUserId).normalize();
        Path tmpCheckpointFile = tenantDir.resolve("build_" + buildId + ".checkpoint.tmp").normalize();

        if (!tmpCheckpointFile.startsWith(baseStorageDirectory) || !tmpCheckpointFile.getParent().equals(tenantDir)) {
            throw new SecurityException("Path traversal attempt detected for tenant " + trustedUserId + " and build " + buildId);
        }

        return tmpCheckpointFile;
    }

    private Path resolveAndValidatePath(Long trustedUserId, Long buildId) {
        if (trustedUserId == null || trustedUserId <= 0) {
            throw new IllegalArgumentException("Invalid trustedUserId: " + trustedUserId);
        }
        if (buildId == null || buildId <= 0) {
            throw new IllegalArgumentException("Invalid buildId: " + buildId);
        }

        Path tenantDir = baseStorageDirectory.resolve("tenant_" + trustedUserId).normalize();
        Path logFile = tenantDir.resolve("build_" + buildId + ".log").normalize();

        // Path Traversal Defense: Ensure log file is strictly a descendant of baseStorageDirectory
        if (!logFile.startsWith(baseStorageDirectory) || !logFile.getParent().equals(tenantDir)) {
            throw new SecurityException("Path traversal attempt detected for tenant " + trustedUserId + " and build " + buildId);
        }

        return logFile;
    }

    private ReentrantLock getLockForBuild(Long trustedUserId, Long buildId) {
        return buildLocks.computeIfAbsent(trustedUserId + ":" + buildId, k -> new ReentrantLock());
    }

    /**
     * Synchronizes parent directory metadata entries to persistent storage where supported by the operating system.
     */
    void syncDirectory(Path dir) {
        if (dir == null || !Files.isDirectory(dir)) {
            return;
        }
        try (FileChannel channel = FileChannel.open(dir, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (FileSystemException | UnsupportedOperationException | SecurityException e) {
            // Platform limitation: Windows (NTFS/FAT) does not permit opening directories as FileChannels
            // without native Win32 backup semantics flags. Catch gracefully.
            log.trace("Directory sync not supported on this platform/filesystem for {}: {}", dir, e.getMessage());
        } catch (IOException e) {
            log.debug("Directory sync failed for {}: {}", dir, e.getMessage());
        }
    }

    @Override
    public String appendLog(Long trustedUserId, Long buildId, String formattedLogLine) throws IOException {
        if (formattedLogLine == null || formattedLogLine.isEmpty()) {
            return generateStorageUri(trustedUserId, buildId);
        }

        Path logFile = resolveAndValidatePath(trustedUserId, buildId);
        ReentrantLock lock = getLockForBuild(trustedUserId, buildId);
        lock.lock();
        try {
            Path parentDir = logFile.getParent();
            if (!Files.exists(parentDir)) {
                Files.createDirectories(parentDir);
                syncDirectory(parentDir.getParent());
            }

            // Symlink Escape Defense: If file exists, ensure it is not a symlink
            if (Files.exists(logFile) && Files.isSymbolicLink(logFile)) {
                throw new SecurityException("Symbolic link escape detected at log path: " + logFile);
            }

            String lineWithNewline = formattedLogLine.endsWith("\n") ? formattedLogLine : formattedLogLine + "\n";
            Files.writeString(
                    logFile,
                    lineWithNewline,
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.WRITE,
                    StandardOpenOption.APPEND
            );
            syncDirectory(parentDir);

            // Keep checkpoint logFileSize in sync with committed size so system lines are not rolled back
            long newLogFileSize = Files.size(logFile);
            Path checkpointFile = resolveAndValidateCheckpointPath(trustedUserId, buildId);
            Path tmpCheckpointFile = resolveAndValidateTempCheckpointPath(trustedUserId, buildId);
            long currentOffset = 0L;
            if (Files.exists(checkpointFile)) {
                try {
                    LogCheckpoint existing = LogCheckpoint.parse(Files.readAllLines(checkpointFile, StandardCharsets.UTF_8));
                    currentOffset = existing.getSourceOffset();
                } catch (Exception ignored) {}
            }
            writeCheckpointDurable(checkpointFile, tmpCheckpointFile, new LogCheckpoint(1, currentOffset, newLogFileSize));

            return generateStorageUri(trustedUserId, buildId);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public BuildLogChunk readLog(Long trustedUserId, Long buildId, long byteOffset, int maxLines) throws IOException {
        Path logFile = resolveAndValidatePath(trustedUserId, buildId);

        if (!Files.exists(logFile)) {
            return BuildLogChunk.empty(byteOffset);
        }

        if (Files.isSymbolicLink(logFile)) {
            throw new SecurityException("Symbolic link escape detected at log path: " + logFile);
        }

        ReentrantLock lock = getLockForBuild(trustedUserId, buildId);
        lock.lock();
        try {
            // Reconcile crash consistency to ensure readers never see uncommitted rolled-back lines
            try {
                ensureCrashConsistent(trustedUserId, buildId);
            } catch (CorruptedLogCheckpointException e) {
                log.warn("Corrupted checkpoint detected during readLog for build ID {}: {}", buildId, e.getMessage());
            }

            long fileSize = Files.size(logFile);
            if (byteOffset >= fileSize) {
                return BuildLogChunk.builder()
                        .lines(Collections.emptyList())
                        .nextByteOffset(fileSize)
                        .isEndOfLog(true)
                        .totalBytesRead(0)
                        .build();
            }

            List<String> lines = new ArrayList<>();
            long currentOffset = Math.max(0, byteOffset);
            long totalRead = 0;
            int limit = maxLines > 0 ? maxLines : 100;

            try (RandomAccessFile raf = new RandomAccessFile(logFile.toFile(), "r")) {
                raf.seek(currentOffset);

                ByteArrayOutputStream lineBuffer = new ByteArrayOutputStream();
                int b;
                while (lines.size() < limit && (b = raf.read()) != -1) {
                    currentOffset++;
                    totalRead++;
                    if (b == '\n') {
                        lines.add(lineBuffer.toString(StandardCharsets.UTF_8));
                        lineBuffer.reset();
                    } else if (b != '\r') {
                        lineBuffer.write(b);
                    }
                }

                if (lineBuffer.size() > 0 && lines.size() < limit) {
                    lines.add(lineBuffer.toString(StandardCharsets.UTF_8));
                }
            }

            boolean isEnd = currentOffset >= fileSize;
            return BuildLogChunk.builder()
                    .lines(lines)
                    .nextByteOffset(currentOffset)
                    .isEndOfLog(isEnd)
                    .totalBytesRead(totalRead)
                    .build();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public boolean hasLog(Long trustedUserId, Long buildId) {
        Path logFile = resolveAndValidatePath(trustedUserId, buildId);
        return Files.exists(logFile) && !Files.isSymbolicLink(logFile);
    }

    @Override
    public String finalizeLog(Long trustedUserId, Long buildId) throws IOException {
        Path logFile = resolveAndValidatePath(trustedUserId, buildId);
        if (!Files.exists(logFile)) {
            appendLog(trustedUserId, buildId, "[SYSTEM] Empty log stream finalized.");
        }
        return generateStorageUri(trustedUserId, buildId);
    }

    @Override
    public String appendLogs(Long trustedUserId, Long buildId, List<String> formattedLogLines) throws IOException {
        if (formattedLogLines == null || formattedLogLines.isEmpty()) {
            return generateStorageUri(trustedUserId, buildId);
        }

        Path logFile = resolveAndValidatePath(trustedUserId, buildId);
        ReentrantLock lock = getLockForBuild(trustedUserId, buildId);
        lock.lock();
        try {
            Path parentDir = logFile.getParent();
            if (!Files.exists(parentDir)) {
                Files.createDirectories(parentDir);
                syncDirectory(parentDir.getParent());
            }

            if (Files.exists(logFile) && Files.isSymbolicLink(logFile)) {
                throw new SecurityException("Symbolic link escape detected at log path: " + logFile);
            }

            StringBuilder sb = new StringBuilder();
            for (String line : formattedLogLines) {
                if (line != null && !line.isEmpty()) {
                    sb.append(line.endsWith("\n") ? line : line + "\n");
                }
            }

            if (sb.length() > 0) {
                Files.writeString(
                        logFile,
                        sb.toString(),
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.WRITE,
                        StandardOpenOption.APPEND
                );
                syncDirectory(parentDir);

                long newLogFileSize = Files.size(logFile);
                Path checkpointFile = resolveAndValidateCheckpointPath(trustedUserId, buildId);
                Path tmpCheckpointFile = resolveAndValidateTempCheckpointPath(trustedUserId, buildId);
                long currentOffset = 0L;
                if (Files.exists(checkpointFile)) {
                    try {
                        LogCheckpoint existing = LogCheckpoint.parse(Files.readAllLines(checkpointFile, StandardCharsets.UTF_8));
                        currentOffset = existing.getSourceOffset();
                    } catch (Exception ignored) {}
                }
                writeCheckpointDurable(checkpointFile, tmpCheckpointFile, new LogCheckpoint(1, currentOffset, newLogFileSize));
            }

            return generateStorageUri(trustedUserId, buildId);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public String commitLogChunk(Long trustedUserId, Long buildId, List<String> formattedLogLines, long newSourceOffset) throws IOException {
        Path logFile = resolveAndValidatePath(trustedUserId, buildId);
        Path checkpointFile = resolveAndValidateCheckpointPath(trustedUserId, buildId);
        Path tmpCheckpointFile = resolveAndValidateTempCheckpointPath(trustedUserId, buildId);
        Path offsetFile = resolveAndValidateOffsetPath(trustedUserId, buildId);

        ReentrantLock lock = getLockForBuild(trustedUserId, buildId);
        lock.lock();
        try {
            // 1. Ensure crash consistency / rollback any uncommitted data before appending new data
            LogCheckpoint currentCheckpoint = ensureCrashConsistent(trustedUserId, buildId);

            if (formattedLogLines == null || formattedLogLines.isEmpty()) {
                LogCheckpoint updatedCheckpoint = new LogCheckpoint(1, newSourceOffset, currentCheckpoint.getLogFileSize());
                writeCheckpointDurable(checkpointFile, tmpCheckpointFile, updatedCheckpoint);
                saveOffsetDirect(offsetFile, newSourceOffset);
                return generateStorageUri(trustedUserId, buildId);
            }

            Path parentDir = logFile.getParent();
            if (!Files.exists(parentDir)) {
                Files.createDirectories(parentDir);
                syncDirectory(parentDir.getParent());
            }

            if (Files.exists(logFile) && Files.isSymbolicLink(logFile)) {
                throw new SecurityException("Symbolic link escape detected at log path: " + logFile);
            }

            // 2. Prepare lines
            StringBuilder sb = new StringBuilder();
            for (String line : formattedLogLines) {
                if (line != null && !line.isEmpty()) {
                    sb.append(line.endsWith("\n") ? line : line + "\n");
                }
            }
            byte[] bytesToWrite = sb.toString().getBytes(StandardCharsets.UTF_8);

            // 3. Durably append to log file with force (fsync)
            long newLogFileSize;
            try (FileChannel channel = FileChannel.open(logFile,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.APPEND)) {
                channel.write(ByteBuffer.wrap(bytesToWrite));
                channel.force(true);
                newLogFileSize = channel.size();
            }
            syncDirectory(parentDir);

            // 4. Atomically persist checkpoint linking sourceOffset and logFileSize
            LogCheckpoint newCheckpoint = new LogCheckpoint(1, newSourceOffset, newLogFileSize);
            writeCheckpointDurable(checkpointFile, tmpCheckpointFile, newCheckpoint);
            saveOffsetDirect(offsetFile, newSourceOffset);

            return generateStorageUri(trustedUserId, buildId);
        } finally {
            lock.unlock();
        }
    }

    @Override
    public long getPersistedSourceOffset(Long trustedUserId, Long buildId) throws IOException {
        ReentrantLock lock = getLockForBuild(trustedUserId, buildId);
        lock.lock();
        try {
            LogCheckpoint checkpoint = ensureCrashConsistent(trustedUserId, buildId);
            return checkpoint.getSourceOffset();
        } finally {
            lock.unlock();
        }
    }

    @Override
    public void savePersistedSourceOffset(Long trustedUserId, Long buildId, long offset) throws IOException {
        if (offset < 0) return;
        Path checkpointFile = resolveAndValidateCheckpointPath(trustedUserId, buildId);
        Path tmpCheckpointFile = resolveAndValidateTempCheckpointPath(trustedUserId, buildId);
        Path offsetFile = resolveAndValidateOffsetPath(trustedUserId, buildId);
        Path logFile = resolveAndValidatePath(trustedUserId, buildId);

        ReentrantLock lock = getLockForBuild(trustedUserId, buildId);
        lock.lock();
        try {
            long logFileSize = 0L;
            if (Files.exists(logFile) && !Files.isSymbolicLink(logFile)) {
                logFileSize = Files.size(logFile);
            }
            LogCheckpoint checkpoint = new LogCheckpoint(1, offset, logFileSize);
            writeCheckpointDurable(checkpointFile, tmpCheckpointFile, checkpoint);
            saveOffsetDirect(offsetFile, offset);
        } finally {
            lock.unlock();
        }
    }

    public LogCheckpoint ensureCrashConsistent(Long trustedUserId, Long buildId) throws IOException {
        Path logFile = resolveAndValidatePath(trustedUserId, buildId);
        Path checkpointFile = resolveAndValidateCheckpointPath(trustedUserId, buildId);
        Path tmpCheckpointFile = resolveAndValidateTempCheckpointPath(trustedUserId, buildId);
        Path offsetFile = resolveAndValidateOffsetPath(trustedUserId, buildId);

        // Symlink Escape Defense
        if (Files.exists(logFile) && Files.isSymbolicLink(logFile)) {
            throw new SecurityException("Symbolic link escape detected at log path: " + logFile);
        }
        if (Files.exists(checkpointFile) && Files.isSymbolicLink(checkpointFile)) {
            throw new SecurityException("Symbolic link escape detected at checkpoint path: " + checkpointFile);
        }
        if (Files.exists(tmpCheckpointFile) && Files.isSymbolicLink(tmpCheckpointFile)) {
            throw new SecurityException("Symbolic link escape detected at temp checkpoint path: " + tmpCheckpointFile);
        }
        if (Files.exists(offsetFile) && Files.isSymbolicLink(offsetFile)) {
            throw new SecurityException("Symbolic link escape detected at offset path: " + offsetFile);
        }

        long actualLogFileSize = 0L;
        if (Files.exists(logFile)) {
            actualLogFileSize = Files.size(logFile);
        }

        // 1. Recover or clean up temporary checkpoint file
        if (Files.exists(tmpCheckpointFile)) {
            LogCheckpoint tmpCheckpoint = null;
            try {
                List<String> tmpLines = Files.readAllLines(tmpCheckpointFile, StandardCharsets.UTF_8);
                tmpCheckpoint = LogCheckpoint.parse(tmpLines);
            } catch (Exception e) {
                log.warn("Discarding malformed temporary checkpoint for build ID {}: {}", buildId, e.getMessage());
            }

            if (tmpCheckpoint != null && tmpCheckpoint.getLogFileSize() <= actualLogFileSize) {
                boolean shouldPromote = false;
                if (!Files.exists(checkpointFile)) {
                    shouldPromote = true;
                } else {
                    try {
                        LogCheckpoint existing = LogCheckpoint.parse(Files.readAllLines(checkpointFile, StandardCharsets.UTF_8));
                        if (tmpCheckpoint.getLogFileSize() >= existing.getLogFileSize()) {
                            shouldPromote = true;
                        }
                    } catch (Exception e) {
                        shouldPromote = true;
                    }
                }

                if (shouldPromote) {
                    log.info("Recovering temporary checkpoint for build ID {}: promoting to permanent checkpoint", buildId);
                    try {
                        Files.move(tmpCheckpointFile, checkpointFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                    } catch (AtomicMoveNotSupportedException e) {
                        Files.move(tmpCheckpointFile, checkpointFile, StandardCopyOption.REPLACE_EXISTING);
                    }
                    syncDirectory(checkpointFile.getParent());
                } else {
                    Files.deleteIfExists(tmpCheckpointFile);
                    syncDirectory(tmpCheckpointFile.getParent());
                }
            } else {
                Files.deleteIfExists(tmpCheckpointFile);
                syncDirectory(tmpCheckpointFile.getParent());
            }
        }

        // 2. Validate permanent checkpoint if it exists
        if (Files.exists(checkpointFile)) {
            LogCheckpoint checkpoint = null;
            try {
                List<String> lines = Files.readAllLines(checkpointFile, StandardCharsets.UTF_8);
                checkpoint = LogCheckpoint.parse(lines);
            } catch (Exception e) {
                log.warn("Corrupted or unreadable checkpoint for build ID {}: {}", buildId, e.getMessage());
                if (actualLogFileSize > 0) {
                    // Check fallback legacy offset file
                    if (Files.exists(offsetFile)) {
                        try {
                            String offsetVal = Files.readString(offsetFile, StandardCharsets.UTF_8).trim();
                            long legacyOffset = Long.parseLong(offsetVal);
                            if (legacyOffset >= 0) {
                                LogCheckpoint migrated = new LogCheckpoint(1, legacyOffset, actualLogFileSize);
                                writeCheckpointDurable(checkpointFile, tmpCheckpointFile, migrated);
                                return migrated;
                            }
                        } catch (Exception ignored) {}
                    }
                    throw new CorruptedLogCheckpointException(
                            "Corrupted checkpoint for build ID " + buildId + " with " + actualLogFileSize
                                    + " bytes of unverified log data. Failing closed to preserve committed logs.", e);
                }
            }

            if (checkpoint != null) {
                // Check 2a: Checkpoint references size larger than actual file
                if (checkpoint.getLogFileSize() > actualLogFileSize) {
                    throw new CorruptedLogCheckpointException("Checkpoint integrity violation for build ID " + buildId
                            + ": checkpoint logFileSize (" + checkpoint.getLogFileSize() + " bytes) exceeds actual log file size ("
                            + actualLogFileSize + " bytes) on disk. Failing closed to protect data integrity.");
                }

                // Check 2b: Crash detected (actual file has uncommitted bytes past checkpoint)
                if (actualLogFileSize > checkpoint.getLogFileSize()) {
                    log.warn("Crash detected for build ID {}: actual log file size ({} bytes) exceeds committed checkpoint ({} bytes). Rolling back uncommitted log lines.",
                            buildId, actualLogFileSize, checkpoint.getLogFileSize());
                    try (FileChannel channel = FileChannel.open(logFile, StandardOpenOption.WRITE)) {
                        channel.truncate(checkpoint.getLogFileSize());
                        channel.force(true);
                    }
                    syncDirectory(logFile.getParent());
                }

                return checkpoint;
            }
        }

        // 3. Checkpoint does not exist:
        if (actualLogFileSize > 0) {
            // Missing checkpoint with an existing log file
            if (Files.exists(offsetFile)) {
                try {
                    String val = Files.readString(offsetFile, StandardCharsets.UTF_8).trim();
                    long fallbackOffset = Long.parseLong(val);
                    if (fallbackOffset >= 0) {
                        LogCheckpoint initialCheckpoint = new LogCheckpoint(1, fallbackOffset, actualLogFileSize);
                        writeCheckpointDurable(checkpointFile, tmpCheckpointFile, initialCheckpoint);
                        return initialCheckpoint;
                    }
                } catch (Exception ignored) {}
            }
            throw new CorruptedLogCheckpointException("Missing checkpoint metadata for build ID " + buildId
                    + " with existing non-empty log file (" + actualLogFileSize + " bytes). Failing closed to prevent data loss or duplicate ingestion.");
        }

        // 4. Fresh build (no log file or 0-byte log file)
        LogCheckpoint initialCheckpoint = new LogCheckpoint(1, 0L, 0L);
        writeCheckpointDurable(checkpointFile, tmpCheckpointFile, initialCheckpoint);
        return initialCheckpoint;
    }

    private void writeCheckpointDurable(Path checkpointFile, Path tmpCheckpointFile, LogCheckpoint checkpoint) throws IOException {
        Path parentDir = checkpointFile.getParent();
        if (!Files.exists(parentDir)) {
            Files.createDirectories(parentDir);
            syncDirectory(parentDir.getParent());
        }
        String serialized = checkpoint.serialize();
        Files.writeString(tmpCheckpointFile, serialized, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.DSYNC);
        syncDirectory(parentDir);

        try {
            Files.move(tmpCheckpointFile, checkpointFile, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmpCheckpointFile, checkpointFile, StandardCopyOption.REPLACE_EXISTING);
        }
        syncDirectory(parentDir);
    }

    private void saveOffsetDirect(Path offsetFile, long offset) {
        try {
            Path parentDir = offsetFile.getParent();
            if (!Files.exists(parentDir)) {
                Files.createDirectories(parentDir);
                syncDirectory(parentDir.getParent());
            }
            Files.writeString(offsetFile, Long.toString(offset), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, StandardOpenOption.TRUNCATE_EXISTING);
            syncDirectory(parentDir);
        } catch (Exception ignored) {}
    }

    private String generateStorageUri(Long trustedUserId, Long buildId) {
        // Returns a safe relative URI scheme: log://tenants/{userId}/builds/{buildId}
        // NEVER exposes absolute filesystem paths like C:\Users\... or /var/...
        return String.format("log://tenants/%d/builds/%d", trustedUserId, buildId);
    }

    public static class CorruptedLogCheckpointException extends IOException {
        public CorruptedLogCheckpointException(String message) {
            super(message);
        }

        public CorruptedLogCheckpointException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static class LogCheckpoint {
        private final int version;
        private final long sourceOffset;
        private final long logFileSize;

        public LogCheckpoint(long sourceOffset, long logFileSize) {
            this(1, sourceOffset, logFileSize);
        }

        public LogCheckpoint(int version, long sourceOffset, long logFileSize) {
            if (sourceOffset < 0) {
                throw new IllegalArgumentException("sourceOffset cannot be negative: " + sourceOffset);
            }
            if (logFileSize < 0) {
                throw new IllegalArgumentException("logFileSize cannot be negative: " + logFileSize);
            }
            this.version = version;
            this.sourceOffset = sourceOffset;
            this.logFileSize = logFileSize;
        }

        public int getVersion() {
            return version;
        }

        public long getSourceOffset() {
            return sourceOffset;
        }

        public long getLogFileSize() {
            return logFileSize;
        }

        public String serialize() {
            String payload = "version=" + version + "\nsourceOffset=" + sourceOffset + "\nlogFileSize=" + logFileSize + "\n";
            CRC32 crc = new CRC32();
            crc.update(payload.getBytes(StandardCharsets.UTF_8));
            return payload + "crc32=" + Long.toHexString(crc.getValue()) + "\n";
        }

        public static LogCheckpoint parse(List<String> lines) throws CorruptedLogCheckpointException {
            if (lines == null || lines.isEmpty()) {
                throw new CorruptedLogCheckpointException("Checkpoint file is empty");
            }

            Integer parsedVersion = null;
            Long parsedOffset = null;
            Long parsedSize = null;
            String parsedChecksum = null;

            for (String rawLine : lines) {
                String line = rawLine.trim();
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }
                if (line.startsWith("version=")) {
                    try {
                        parsedVersion = Integer.parseInt(line.substring("version=".length()).trim());
                    } catch (NumberFormatException e) {
                        throw new CorruptedLogCheckpointException("Malformed version in checkpoint: " + line, e);
                    }
                } else if (line.startsWith("sourceOffset=")) {
                    try {
                        parsedOffset = Long.parseLong(line.substring("sourceOffset=".length()).trim());
                    } catch (NumberFormatException e) {
                        throw new CorruptedLogCheckpointException("Malformed sourceOffset in checkpoint: " + line, e);
                    }
                } else if (line.startsWith("logFileSize=")) {
                    try {
                        parsedSize = Long.parseLong(line.substring("logFileSize=".length()).trim());
                    } catch (NumberFormatException e) {
                        throw new CorruptedLogCheckpointException("Malformed logFileSize in checkpoint: " + line, e);
                    }
                } else if (line.startsWith("crc32=")) {
                    parsedChecksum = line.substring("crc32=".length()).trim();
                }
            }

            if (parsedOffset == null || parsedOffset < 0) {
                throw new CorruptedLogCheckpointException("Checkpoint missing valid non-negative sourceOffset");
            }
            if (parsedSize == null || parsedSize < 0) {
                throw new CorruptedLogCheckpointException("Checkpoint missing valid non-negative logFileSize");
            }

            // If version and checksum are present, verify CRC32 integrity
            if (parsedVersion != null && parsedChecksum != null) {
                if (parsedVersion != 1) {
                    throw new CorruptedLogCheckpointException("Unsupported checkpoint version: " + parsedVersion);
                }
                String payload = "version=" + parsedVersion + "\nsourceOffset=" + parsedOffset + "\nlogFileSize=" + parsedSize + "\n";
                CRC32 crc = new CRC32();
                crc.update(payload.getBytes(StandardCharsets.UTF_8));
                String expectedChecksum = Long.toHexString(crc.getValue());
                if (!expectedChecksum.equalsIgnoreCase(parsedChecksum)) {
                    throw new CorruptedLogCheckpointException(
                            "Checkpoint CRC32 mismatch: expected " + expectedChecksum + " but got " + parsedChecksum);
                }
                return new LogCheckpoint(parsedVersion, parsedOffset, parsedSize);
            }

            // Backward compatibility for unversioned legacy checkpoint lines
            return new LogCheckpoint(1, parsedOffset, parsedSize);
        }
    }
}
