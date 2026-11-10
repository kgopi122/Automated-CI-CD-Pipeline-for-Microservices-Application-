package com.platform.cicd.docker.workspace;

import com.platform.cicd.docker.builder.DockerWorkspaceManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.springframework.stereotype.Component;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/**
 * Builds secure, sanitized tar archives of validated repository workspaces.
 *
 * <p>Enforces strict defense-in-depth:
 * <ul>
 *   <li>Uses disk-backed temporary spooling to prevent unbounded JVM heap memory consumption.</li>
 *   <li>Rejects symbolic links, hard links, Windows junctions, and reparse points.</li>
 *   <li>Rejects special filesystem objects (FIFOs, sockets, device nodes).</li>
 *   <li>Enforces canonical path containment against the workspace root.</li>
 *   <li>Prevents Zip Slip, directory traversal, and duplicate path overwrite attacks.</li>
 *   <li>Scrubs credentials, environment secrets, and sensitive configuration.</li>
 *   <li>Enforces configurable quotas: total size, file count, and individual file size.</li>
 *   <li>Applies restrictive POSIX permissions: 0700 for directories, 0600 for files.</li>
 * </ul>
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class WorkspaceArchiveBuilder {

    private final WorkspaceTransferProperties properties;
    private final WorkspaceArchiveValidator validator;

    /**
     * Builds a sanitized, bounded tar archive of the validated source workspace.
     * Backed by a temporary file to avoid unbounded heap memory consumption.
     *
     * @param sourceWorkspace Path to the validated local workspace directory
     * @return WorkspaceArchiveResult containing the archive file reference and metadata
     * @throws SecurityException if malicious paths, symlinks, or special files are detected
     * @throws IllegalArgumentException if size or file count limits are exceeded
     */
    public WorkspaceArchiveResult buildArchive(Path sourceWorkspace) {
        if (sourceWorkspace == null) {
            throw new IllegalArgumentException("Source workspace path cannot be null");
        }
        if (!Files.exists(sourceWorkspace, LinkOption.NOFOLLOW_LINKS) || !Files.isDirectory(sourceWorkspace, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalArgumentException("Source workspace must be an existing directory: " + sourceWorkspace);
        }

        Path canonicalRoot;
        try {
            canonicalRoot = sourceWorkspace.toRealPath();
        } catch (IOException e) {
            throw new SecurityException("Failed to resolve canonical path of workspace root: " + sourceWorkspace, e);
        }

        Path tempArchiveFile = null;
        int totalFiles = 0;
        int totalDirs = 0;
        long totalBytes = 0;
        List<String> includedFiles = new ArrayList<>();
        List<String> excludedFiles = new ArrayList<>();
        Set<String> seenEntries = new HashSet<>();

        try {
            tempArchiveFile = Files.createTempFile("cicd-workspace-archive-", ".tar");

            try (OutputStream fileOut = Files.newOutputStream(tempArchiveFile);
                 BufferedOutputStream bufOut = new BufferedOutputStream(fileOut, 64 * 1024);
                 TarArchiveOutputStream tarOut = new TarArchiveOutputStream(bufOut)) {

                tarOut.setLongFileMode(TarArchiveOutputStream.LONGFILE_POSIX);
                tarOut.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_POSIX);

                // Collect and sort files for deterministic archive generation
                List<Path> allPaths = new ArrayList<>();
                Files.walkFileTree(sourceWorkspace, new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                        if (properties.isRejectSymlinks() && DockerWorkspaceManager.isSymbolicLinkOrReparse(dir)) {
                            throw new SecurityException("Symbolic link or junction directory rejected: " + dir);
                        }
                        Path canonicalDir = dir.toRealPath(LinkOption.NOFOLLOW_LINKS);
                        if (!canonicalDir.startsWith(canonicalRoot)) {
                            throw new SecurityException("Directory traversal detected outside workspace root: " + dir);
                        }
                        if (!dir.equals(sourceWorkspace)) {
                            allPaths.add(dir);
                        }
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                        if (properties.isRejectSymlinks() && DockerWorkspaceManager.isSymbolicLinkOrReparse(file)) {
                            throw new SecurityException("Symbolic link file rejected: " + file);
                        }
                        if (properties.isRejectSpecialFiles() && (attrs.isOther() || !attrs.isRegularFile())) {
                            throw new SecurityException("Special filesystem object (socket/FIFO/device) rejected: " + file);
                        }
                        Path canonicalFile = file.toRealPath(LinkOption.NOFOLLOW_LINKS);
                        if (!canonicalFile.startsWith(canonicalRoot)) {
                            throw new SecurityException("File canonical path traversal detected outside workspace root: " + file);
                        }
                        allPaths.add(file);
                        return FileVisitResult.CONTINUE;
                    }
                });

                // Process all collected paths
                for (Path path : allPaths) {
                    Path relative = sourceWorkspace.relativize(path);
                    String entryName = sanitizeAndValidateEntryName(relative);

                    // Secret & credential scrubbing
                    if (isExcludedSecret(entryName)) {
                        log.debug("Excluding sensitive secret file from build context archive: {}", entryName);
                        excludedFiles.add(entryName);
                        continue;
                    }

                    if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                        totalDirs++;
                        String dirEntryName = entryName + "/";
                        TarArchiveEntry entry = new TarArchiveEntry(dirEntryName);
                        entry.setMode(0700); // Restrictive directory permissions
                        entry.setModTime(Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis());

                        validator.validateEntry(entry, seenEntries, properties.getMaxIndividualFileSizeBytes());

                        tarOut.putArchiveEntry(entry);
                        tarOut.closeArchiveEntry();
                    } else if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                        long fileSize = Files.size(path);

                        if (fileSize > properties.getMaxIndividualFileSizeBytes()) {
                            throw new IllegalArgumentException("File [" + entryName + "] exceeds max individual file size limit of "
                                    + properties.getMaxIndividualFileSizeBytes() + " bytes (actual: " + fileSize + " bytes)");
                        }

                        if (totalFiles + 1 > properties.getMaxFileCount()) {
                            throw new IllegalArgumentException("Workspace exceeds max file count limit of "
                                    + properties.getMaxFileCount() + " files");
                        }

                        if (totalBytes + fileSize > properties.getMaxWorkspaceSizeBytes()) {
                            throw new IllegalArgumentException("Workspace exceeds max total size limit of "
                                    + properties.getMaxWorkspaceSizeBytes() + " bytes");
                        }

                        totalFiles++;
                        totalBytes += fileSize;
                        includedFiles.add(entryName);

                        TarArchiveEntry entry = new TarArchiveEntry(entryName);
                        entry.setSize(fileSize);
                        entry.setMode(0600); // Restrictive file permissions
                        entry.setModTime(Files.getLastModifiedTime(path, LinkOption.NOFOLLOW_LINKS).toMillis());

                        validator.validateEntry(entry, seenEntries, properties.getMaxIndividualFileSizeBytes());

                        tarOut.putArchiveEntry(entry);

                        try (InputStream in = Files.newInputStream(path, StandardOpenOption.READ)) {
                            in.transferTo(tarOut);
                        }
                        tarOut.closeArchiveEntry();
                    }
                }

                tarOut.finish();
            }

            long archiveFileSize = Files.size(tempArchiveFile);
            log.info("Built secure workspace archive: {} files ({} bytes, archive {} bytes), {} dirs, {} excluded secrets",
                    totalFiles, totalBytes, archiveFileSize, totalDirs, excludedFiles.size());

            return WorkspaceArchiveResult.builder()
                    .archiveFile(tempArchiveFile)
                    .totalFiles(totalFiles)
                    .totalDirectories(totalDirs)
                    .totalBytes(totalBytes)
                    .includedFiles(includedFiles)
                    .excludedFiles(excludedFiles)
                    .build();

        } catch (Exception e) {
            if (tempArchiveFile != null) {
                try {
                    Files.deleteIfExists(tempArchiveFile);
                } catch (IOException ignored) {
                }
            }
            if (e instanceof SecurityException || e instanceof IllegalArgumentException) {
                throw (RuntimeException) e;
            }
            throw new RuntimeException("Failed to package workspace archive for " + sourceWorkspace + ": " + e.getMessage(), e);
        }
    }

    /**
     * Sanitizes and validates an archive entry name, enforcing strict Zip Slip and traversal defenses.
     */
    public static String sanitizeAndValidateEntryName(Path relativePath) {
        if (relativePath == null) {
            throw new IllegalArgumentException("Relative path cannot be null");
        }
        String raw = relativePath.toString().replace('\\', '/');
        return validateEntryName(raw);
    }

    /**
     * Validates a string entry name against directory traversal, absolute paths, and null bytes.
     */
    public static String validateEntryName(String entryName) {
        if (entryName == null || entryName.isBlank()) {
            throw new IllegalArgumentException("Entry name cannot be null or blank");
        }

        String normalized = entryName.trim().replace('\\', '/');

        if (normalized.startsWith("/")) {
            throw new SecurityException("Absolute path in archive entry is strictly prohibited: " + entryName);
        }
        if (normalized.contains(":") || normalized.contains("\0")) {
            throw new SecurityException("Invalid characters (drive colon or null byte) in archive entry: " + entryName);
        }
        if (normalized.equals("..") || normalized.startsWith("../") || normalized.contains("/../") || normalized.endsWith("/..")) {
            throw new SecurityException("Path traversal ('..') in archive entry is strictly prohibited: " + entryName);
        }

        // Check each path segment
        String[] segments = normalized.split("/");
        for (String seg : segments) {
            if (seg.equals("..")) {
                throw new SecurityException("Path traversal segment in archive entry: " + entryName);
            }
        }

        return normalized;
    }

    /**
     * Checks if a relative path matches secret / credential exclusion patterns.
     */
    public boolean isExcludedSecret(String relativePath) {
        if (relativePath == null || relativePath.isBlank()) {
            return false;
        }
        String cleanPath = relativePath.replace('\\', '/').toLowerCase(Locale.ROOT);
        String fileName = Paths.get(cleanPath).getFileName().toString().toLowerCase(Locale.ROOT);

        for (String pattern : properties.getSecretExclusionPatterns()) {
            String cleanPattern = pattern.replace('\\', '/').toLowerCase(Locale.ROOT);

            if (cleanPattern.startsWith("*.")) {
                String suffix = cleanPattern.substring(1); // e.g. ".pem"
                if (fileName.endsWith(suffix)) {
                    return true;
                }
            } else if (cleanPattern.endsWith("/*")) {
                String dirPrefix = cleanPattern.substring(0, cleanPattern.length() - 2);
                if (cleanPath.startsWith(dirPrefix + "/") || cleanPath.equals(dirPrefix)) {
                    return true;
                }
            } else if (cleanPattern.contains("*")) {
                int starIdx = cleanPattern.indexOf('*');
                String prefix = cleanPattern.substring(0, starIdx);
                if (fileName.startsWith(prefix)) {
                    return true;
                }
            } else {
                if (cleanPath.equals(cleanPattern) || fileName.equals(cleanPattern)
                        || cleanPath.endsWith("/" + cleanPattern) || cleanPath.startsWith(cleanPattern + "/")) {
                    return true;
                }
            }
        }
        return false;
    }
}
