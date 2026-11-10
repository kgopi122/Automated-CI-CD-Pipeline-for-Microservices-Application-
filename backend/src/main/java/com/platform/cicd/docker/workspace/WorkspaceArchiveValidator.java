package com.platform.cicd.docker.workspace;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Validates tar archives against filesystem security vulnerabilities:
 * <ul>
 *   <li>Symbolic links and hard links.</li>
 *   <li>Zip Slip and directory traversal attacks.</li>
 *   <li>Absolute paths and Windows drive letter paths.</li>
 *   <li>Special device nodes, FIFOs, and character devices.</li>
 *   <li>Duplicate entry overwrite attacks.</li>
 *   <li>Malformed headers and negative size fields.</li>
 *   <li>Quota exhaustion (size and count bounds).</li>
 * </ul>
 */
@Component
public class WorkspaceArchiveValidator {

    private static final Pattern WINDOWS_DRIVE_PATTERN = Pattern.compile("^[a-zA-Z]:.*");

    /**
     * Inspects an incoming or staged tar stream entry-by-entry, validating security constraints.
     *
     * @param tarInputStream Tar input stream to inspect
     * @param maxSizeBytes Maximum total uncompressed bytes allowed
     * @param maxFiles Maximum total files/entries allowed
     * @param maxFileSizeBytes Maximum size of any single file
     * @throws SecurityException if any security violation is detected
     * @throws IllegalArgumentException if quotas are exceeded
     */
    public void validateTarStream(
            InputStream tarInputStream,
            long maxSizeBytes,
            int maxFiles,
            long maxFileSizeBytes) throws IOException {

        if (tarInputStream == null) {
            throw new IllegalArgumentException("Tar input stream cannot be null");
        }

        Set<String> seenEntries = new HashSet<>();
        long totalBytes = 0;
        int totalEntries = 0;

        try (TarArchiveInputStream tarIn = new TarArchiveInputStream(tarInputStream)) {
            TarArchiveEntry entry;
            while ((entry = tarIn.getNextTarEntry()) != null) {
                totalEntries++;
                if (totalEntries > maxFiles) {
                    throw new IllegalArgumentException("Archive exceeds maximum entry count of " + maxFiles);
                }

                validateEntry(entry, seenEntries, maxFileSizeBytes);

                long size = entry.getSize();
                if (size > 0) {
                    totalBytes += size;
                    if (totalBytes > maxSizeBytes) {
                        throw new IllegalArgumentException("Archive exceeds maximum total size of " + maxSizeBytes + " bytes");
                    }
                }
            }
        }
    }

    /**
     * Convenience method to validate a single entry with a default 100MB file limit.
     */
    public void validateEntry(TarArchiveEntry entry) {
        validateEntry(entry, new HashSet<>(), 100L * 1024 * 1024);
    }

    /**
     * Convenience method to validate a single entry with seenEntries tracking and default 100MB limit.
     */
    public void validateEntry(TarArchiveEntry entry, Set<String> seenEntries) {
        validateEntry(entry, seenEntries, 100L * 1024 * 1024);
    }

    /**
     * Validates a single TarArchiveEntry against all security rules.
     */
    public void validateEntry(TarArchiveEntry entry, Set<String> seenEntries, long maxFileSizeBytes) {
        if (entry == null) {
            throw new IllegalArgumentException("Tar archive entry cannot be null");
        }

        String rawName = entry.getName();
        if (rawName == null || rawName.isBlank()) {
            throw new SecurityException("Archive entry name cannot be null or blank");
        }

        // 1. Check for malformed headers / negative size
        if (entry.getSize() < 0) {
            throw new SecurityException("Archive entry has negative or malformed size (" + entry.getSize() + "): " + rawName);
        }
        if (entry.getSize() > maxFileSizeBytes) {
            throw new IllegalArgumentException("Archive entry exceeds max individual file size limit of "
                    + maxFileSizeBytes + " bytes (entry: " + rawName + ", size: " + entry.getSize() + ")");
        }

        // 2. Reject symbolic links
        if (entry.isSymbolicLink()) {
            throw new SecurityException("Symbolic link archive entry strictly rejected: " + rawName + " -> " + entry.getLinkName());
        }

        // 3. Reject hard links
        if (entry.isLink()) {
            throw new SecurityException("Hard link archive entry strictly rejected: " + rawName + " -> " + entry.getLinkName());
        }

        // 4. Reject special files (character devices, block devices, FIFOs)
        if (entry.isBlockDevice() || entry.isCharacterDevice() || entry.isFIFO()) {
            throw new SecurityException("Special device or FIFO archive entry strictly rejected: " + rawName);
        }

        // 5. Sanitize and validate path name
        String normalized = rawName.trim().replace('\\', '/');

        // Check for null bytes
        if (normalized.contains("\0")) {
            throw new SecurityException("Archive entry name contains forbidden null byte: " + rawName);
        }

        // Reject absolute paths
        if (normalized.startsWith("/") || WINDOWS_DRIVE_PATTERN.matcher(normalized).matches()) {
            throw new SecurityException("Absolute path in archive entry strictly rejected: " + rawName);
        }

        // Reject path traversal ('..')
        String[] segments = normalized.split("/");
        for (String segment : segments) {
            if ("..".equals(segment)) {
                throw new SecurityException("Path traversal ('..') in archive entry strictly rejected: " + rawName);
            }
        }

        // 6. Reject duplicate entry paths (overwrite attack prevention)
        String canonicalEntryKey = normalized.replaceAll("/+$", "");
        if (!canonicalEntryKey.isEmpty()) {
            if (!seenEntries.add(canonicalEntryKey)) {
                throw new SecurityException("Duplicate archive entry path strictly rejected: " + rawName);
            }
        }
    }

    /**
     * Validates that an extraction target path resolves strictly within the target directory.
     */
    public Path resolveAndValidateExtractionTarget(Path targetDir, String entryName) {
        if (targetDir == null) {
            throw new IllegalArgumentException("Target directory cannot be null");
        }
        if (entryName == null || entryName.isBlank()) {
            throw new IllegalArgumentException("Entry name cannot be null or blank");
        }

        String normalizedName = entryName.trim().replace('\\', '/');
        if (normalizedName.startsWith("/") || WINDOWS_DRIVE_PATTERN.matcher(normalizedName).matches() || normalizedName.contains("..")) {
            throw new SecurityException("Path traversal or absolute path in entry name: " + entryName);
        }

        Path resolved = targetDir.resolve(normalizedName).normalize();
        Path normalizedTargetDir = targetDir.toAbsolutePath().normalize();

        if (!resolved.toAbsolutePath().normalize().startsWith(normalizedTargetDir)) {
            throw new SecurityException("Zip Slip path escape: entry " + entryName + " escapes target dir " + targetDir);
        }

        return resolved;
    }
}

