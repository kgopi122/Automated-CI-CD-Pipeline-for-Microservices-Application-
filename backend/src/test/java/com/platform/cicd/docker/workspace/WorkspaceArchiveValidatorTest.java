package com.platform.cicd.docker.workspace;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkspaceArchiveValidatorTest {

    private WorkspaceArchiveValidator validator;

    @BeforeEach
    void setUp() {
        validator = new WorkspaceArchiveValidator();
    }

    @Test
    @DisplayName("Symbolic links: Strictly reject TAR symbolic link entries")
    void shouldRejectTarSymbolicLinks() {
        TarArchiveEntry symlinkEntry = new TarArchiveEntry("symlink_file", TarArchiveEntry.LF_SYMLINK);
        symlinkEntry.setLinkName("/etc/passwd");

        assertThatThrownBy(() -> validator.validateEntry(symlinkEntry, new HashSet<>(), 1024 * 1024))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Symbolic link archive entry strictly rejected");
    }

    @Test
    @DisplayName("Hard links: Strictly reject TAR hard link entries")
    void shouldRejectTarHardLinks() {
        TarArchiveEntry hardlinkEntry = new TarArchiveEntry("hardlink_file", TarArchiveEntry.LF_LINK);
        hardlinkEntry.setLinkName("target_file");

        assertThatThrownBy(() -> validator.validateEntry(hardlinkEntry, new HashSet<>(), 1024 * 1024))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Hard link archive entry strictly rejected");
    }

    @Test
    @DisplayName("Special files: Strictly reject FIFO and character/block devices")
    void shouldRejectSpecialFiles() {
        TarArchiveEntry fifoEntry = new TarArchiveEntry("my_fifo", TarArchiveEntry.LF_FIFO);
        assertThatThrownBy(() -> validator.validateEntry(fifoEntry, new HashSet<>(), 1024 * 1024))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Special device or FIFO archive entry strictly rejected");

        TarArchiveEntry charDevEntry = new TarArchiveEntry("char_dev", TarArchiveEntry.LF_CHR);
        assertThatThrownBy(() -> validator.validateEntry(charDevEntry, new HashSet<>(), 1024 * 1024))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Special device or FIFO archive entry strictly rejected");

        TarArchiveEntry blockDevEntry = new TarArchiveEntry("block_dev", TarArchiveEntry.LF_BLK);
        assertThatThrownBy(() -> validator.validateEntry(blockDevEntry, new HashSet<>(), 1024 * 1024))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Special device or FIFO archive entry strictly rejected");
    }

    @Test
    @DisplayName("Absolute paths: Strictly reject root and drive letter paths")
    void shouldRejectAbsolutePaths() {
        TarArchiveEntry absUnix = new TarArchiveEntry("/etc/shadow", true);
        assertThatThrownBy(() -> validator.validateEntry(absUnix, new HashSet<>(), 1024 * 1024))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Absolute path in archive entry strictly rejected");

        TarArchiveEntry absWin = new TarArchiveEntry("C:/Windows/System32/cmd.exe", true);
        assertThatThrownBy(() -> validator.validateEntry(absWin, new HashSet<>(), 1024 * 1024))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Absolute path in archive entry strictly rejected");
    }

    @Test
    @DisplayName("Path traversal: Strictly reject Zip Slip directory traversal sequences")
    void shouldRejectPathTraversal() {
        TarArchiveEntry slip1 = new TarArchiveEntry("../etc/passwd");
        assertThatThrownBy(() -> validator.validateEntry(slip1, new HashSet<>(), 1024 * 1024))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Path traversal ('..')");

        TarArchiveEntry slip2 = new TarArchiveEntry("app/../../secret.txt");
        assertThatThrownBy(() -> validator.validateEntry(slip2, new HashSet<>(), 1024 * 1024))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Path traversal ('..')");
    }

    @Test
    @DisplayName("Duplicate entry paths: Strictly reject duplicate entries to prevent overwrite attacks")
    void shouldRejectDuplicateEntryPaths() {
        HashSet<String> seen = new HashSet<>();
        TarArchiveEntry entry1 = new TarArchiveEntry("app/main.py");
        validator.validateEntry(entry1, seen, 1024 * 1024);

        TarArchiveEntry entry2 = new TarArchiveEntry("app/main.py");
        assertThatThrownBy(() -> validator.validateEntry(entry2, seen, 1024 * 1024))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Duplicate archive entry path strictly rejected");
    }

    @Test
    @DisplayName("Malformed headers: Reject null bytes in entry name and oversized files")
    void shouldRejectMalformedHeaders() {
        TarArchiveEntry oversized = new TarArchiveEntry("file.txt");
        oversized.setSize(2048);
        assertThatThrownBy(() -> validator.validateEntry(oversized, new HashSet<>(), 1024))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exceeds max individual file size limit");

        TarArchiveEntry nullByte = new TarArchiveEntry("evil\0file.txt");
        assertThatThrownBy(() -> validator.validateEntry(nullByte, new HashSet<>(), 1024 * 1024))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("forbidden null byte");
    }

    @Test
    @DisplayName("Stream validation: Validates end-to-end stream with quota bounds")
    void shouldValidateTarStreamSuccessfully() throws IOException {
        ByteArrayOutputStream byteOut = new ByteArrayOutputStream();
        try (TarArchiveOutputStream tarOut = new TarArchiveOutputStream(byteOut)) {
            TarArchiveEntry e1 = new TarArchiveEntry("file1.txt");
            byte[] c1 = "hello".getBytes();
            e1.setSize(c1.length);
            tarOut.putArchiveEntry(e1);
            tarOut.write(c1);
            tarOut.closeArchiveEntry();

            TarArchiveEntry e2 = new TarArchiveEntry("file2.txt");
            byte[] c2 = "world".getBytes();
            e2.setSize(c2.length);
            tarOut.putArchiveEntry(e2);
            tarOut.write(c2);
            tarOut.closeArchiveEntry();

            tarOut.finish();
        }

        // Validate safe stream
        validator.validateTarStream(new ByteArrayInputStream(byteOut.toByteArray()), 1000, 10, 500);

        // Validate max entries exceeded
        assertThatThrownBy(() -> validator.validateTarStream(new ByteArrayInputStream(byteOut.toByteArray()), 1000, 1, 500))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Archive exceeds maximum entry count");

        // Validate max total size exceeded
        assertThatThrownBy(() -> validator.validateTarStream(new ByteArrayInputStream(byteOut.toByteArray()), 5, 10, 500))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Archive exceeds maximum total size");
    }

    @Test
    @DisplayName("Extraction target validation: Prevents Zip Slip outside target directory")
    void shouldValidateExtractionTarget(@TempDir Path targetDir) {
        Path valid = validator.resolveAndValidateExtractionTarget(targetDir, "src/main.py");
        assertThat(valid.startsWith(targetDir.toAbsolutePath().normalize())).isTrue();

        assertThatThrownBy(() -> validator.resolveAndValidateExtractionTarget(targetDir, "../../outside.txt"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Path traversal");
    }
}

