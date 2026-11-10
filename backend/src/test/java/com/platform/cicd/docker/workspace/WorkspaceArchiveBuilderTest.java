package com.platform.cicd.docker.workspace;

import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkspaceArchiveBuilderTest {

    private WorkspaceTransferProperties properties;
    private WorkspaceArchiveValidator validator;
    private WorkspaceArchiveBuilder builder;

    @BeforeEach
    void setUp() {
        properties = new WorkspaceTransferProperties();
        properties.setMaxWorkspaceSizeBytes(50L * 1024 * 1024); // 50 MB
        properties.setMaxIndividualFileSizeBytes(10L * 1024 * 1024); // 10 MB
        properties.setMaxFileCount(100);
        properties.setRejectSymlinks(true);
        properties.setRejectSpecialFiles(true);
        properties.setSecretExclusionPatterns(Set.of(
                ".env", ".env.*", ".git/credentials", "id_rsa", "*.pem", "*.key"
        ));
        validator = new WorkspaceArchiveValidator();
        builder = new WorkspaceArchiveBuilder(properties, validator);
    }

    @Test
    @DisplayName("Build valid archive: Successfully archives files and directories")
    void shouldBuildArchiveSuccessfully(@TempDir Path tempDir) throws IOException {
        Path src = tempDir.resolve("src");
        Files.createDirectories(src);
        Files.writeString(src.resolve("App.java"), "public class App {}");
        Files.writeString(src.resolve("README.md"), "# Project");
        Files.writeString(src.resolve("Dockerfile"), "FROM alpine\nRUN echo hello");

        try (WorkspaceArchiveResult result = builder.buildArchive(tempDir)) {
            assertThat(result.getTotalFiles()).isEqualTo(3);
            assertThat(result.getIncludedFiles()).contains("src/App.java", "src/README.md", "src/Dockerfile");
            assertThat(result.getArchiveFile()).isNotNull();
            assertThat(Files.exists(result.getArchiveFile())).isTrue();

            // Verify tar unpacks matching entries
            List<String> entryNames = new ArrayList<>();
            try (InputStream in = result.getArchiveInputStream();
                 TarArchiveInputStream tarIn = new TarArchiveInputStream(in)) {
                TarArchiveEntry entry;
                while ((entry = tarIn.getNextTarEntry()) != null) {
                    entryNames.add(entry.getName());
                }
            }
            assertThat(entryNames).contains("src/", "src/App.java", "src/README.md", "src/Dockerfile");
        }
    }

    @Test
    @DisplayName("Memory safety: Spools archive to disk and cleans up on close")
    void shouldSpoolToDiskAndCleanOnClose(@TempDir Path tempDir) throws IOException {
        Files.writeString(tempDir.resolve("test.txt"), "sample content");

        Path tempArchiveFile;
        try (WorkspaceArchiveResult result = builder.buildArchive(tempDir)) {
            tempArchiveFile = result.getArchiveFile();
            assertThat(tempArchiveFile).isNotNull();
            assertThat(Files.exists(tempArchiveFile)).isTrue();
        }

        // After close, temporary archive file must be deleted
        assertThat(Files.exists(tempArchiveFile)).isFalse();
    }

    @Test
    @DisplayName("Secret scrubbing: Excludes .env, credentials, and private keys")
    void shouldScrubSensitiveSecretFiles(@TempDir Path tempDir) throws IOException {
        Files.writeString(tempDir.resolve("Dockerfile"), "FROM alpine");
        Files.writeString(tempDir.resolve(".env"), "SECRET_KEY=12345");
        Files.writeString(tempDir.resolve(".env.production"), "DB_PASS=secret");
        Files.writeString(tempDir.resolve("id_rsa"), "-----BEGIN RSA PRIVATE KEY-----");
        Files.writeString(tempDir.resolve("server.pem"), "-----BEGIN CERTIFICATE-----");
        Files.writeString(tempDir.resolve("api.key"), "SECRET_API_KEY");

        try (WorkspaceArchiveResult result = builder.buildArchive(tempDir)) {
            assertThat(result.getIncludedFiles()).containsExactly("Dockerfile");
            assertThat(result.getExcludedFiles()).contains(".env", ".env.production", "id_rsa", "server.pem", "api.key");

            // Verify none of the secret files are in the archive
            try (InputStream in = result.getArchiveInputStream();
                 TarArchiveInputStream tarIn = new TarArchiveInputStream(in)) {
                TarArchiveEntry entry;
                while ((entry = tarIn.getNextTarEntry()) != null) {
                    assertThat(entry.getName()).doesNotContain(".env")
                            .doesNotContain("id_rsa")
                            .doesNotContain(".pem")
                            .doesNotContain(".key");
                }
            }
        }
    }

    @Test
    @DisplayName("Symlink rejection: Reject symbolic links in workspace")
    void shouldRejectSymbolicLinks(@TempDir Path tempDir) throws IOException {
        Path target = tempDir.resolve("target.txt");
        Files.writeString(target, "secret content");

        Path link = tempDir.resolve("link.txt");
        try {
            Files.createSymbolicLink(link, target);
        } catch (UnsupportedOperationException | IOException e) {
            return;
        }

        assertThatThrownBy(() -> builder.buildArchive(tempDir))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Symbolic link file rejected");
    }

    @Test
    @DisplayName("Quota limit: Reject file exceeding max individual file size")
    void shouldRejectOversizedIndividualFile(@TempDir Path tempDir) throws IOException {
        properties.setMaxIndividualFileSizeBytes(1024); // 1 KB limit
        Path largeFile = tempDir.resolve("large.bin");
        Files.write(largeFile, new byte[2048]); // 2 KB

        assertThatThrownBy(() -> builder.buildArchive(tempDir))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exceeds max individual file size limit");
    }

    @Test
    @DisplayName("Quota limit: Reject workspace exceeding max total size")
    void shouldRejectOversizedWorkspaceTotal(@TempDir Path tempDir) throws IOException {
        properties.setMaxWorkspaceSizeBytes(3000); // 3 KB limit
        properties.setMaxIndividualFileSizeBytes(2000); // 2 KB individual limit

        Files.write(tempDir.resolve("file1.bin"), new byte[1800]);
        Files.write(tempDir.resolve("file2.bin"), new byte[1800]);

        assertThatThrownBy(() -> builder.buildArchive(tempDir))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exceeds max total size limit");
    }

    @Test
    @DisplayName("Quota limit: Reject workspace exceeding max file count")
    void shouldRejectExcessiveFileCount(@TempDir Path tempDir) throws IOException {
        properties.setMaxFileCount(2);

        Files.writeString(tempDir.resolve("f1.txt"), "1");
        Files.writeString(tempDir.resolve("f2.txt"), "2");
        Files.writeString(tempDir.resolve("f3.txt"), "3");

        assertThatThrownBy(() -> builder.buildArchive(tempDir))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("exceeds max file count limit");
    }
}
