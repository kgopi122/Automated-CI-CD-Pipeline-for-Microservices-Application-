package com.platform.cicd.docker.workspace;

import lombok.Builder;
import lombok.Getter;
import lombok.ToString;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Result descriptor containing a validated, sanitized bounded tar archive of a workspace.
 *
 * <p>Supports temporary file-backed storage to prevent unbounded heap memory consumption
 * during large workspace transfers. Implements AutoCloseable to guarantee temp file cleanup.
 */
@Getter
@Builder
@ToString(exclude = {"archiveBytes", "archiveFile"})
public class WorkspaceArchiveResult implements AutoCloseable {

    private final Path archiveFile;
    private final byte[] archiveBytes;
    private final int totalFiles;
    private final int totalDirectories;
    private final long totalBytes;
    private final List<String> includedFiles;
    private final List<String> excludedFiles;

    /**
     * Creates an InputStream to read the generated tar archive.
     */
    public InputStream getArchiveInputStream() throws IOException {
        if (archiveFile != null && Files.exists(archiveFile)) {
            return Files.newInputStream(archiveFile);
        }
        if (archiveBytes != null) {
            return new ByteArrayInputStream(archiveBytes);
        }
        return InputStream.nullInputStream();
    }

    /**
     * Safely deletes the temporary archive file on disk if one was generated.
     */
    @Override
    public void close() {
        if (archiveFile != null) {
            try {
                Files.deleteIfExists(archiveFile);
            } catch (IOException ignored) {
            }
        }
    }
}
