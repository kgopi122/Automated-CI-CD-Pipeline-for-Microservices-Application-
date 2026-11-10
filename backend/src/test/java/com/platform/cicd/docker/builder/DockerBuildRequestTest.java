package com.platform.cicd.docker.builder;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DockerBuildRequestTest {

    private final DockerResourceLimits defaultLimits = DockerResourceLimits.builder()
            .cpuLimit(2.0)
            .memoryLimitBytes(2048L * 1024L * 1024L)
            .diskLimitBytes(10240L * 1024L * 1024L)
            .timeout(Duration.ofSeconds(900))
            .networkMode("bridge")
            .build();

    private DockerBuildRequest.DockerBuildRequestBuilder createValidRequestBuilder() {
        return DockerBuildRequest.builder()
                .buildId(1L)
                .repositoryId(10L)
                .userId(100L)
                .repositoryUrl("https://github.com/test-user/test-repo.git")
                .branch("main")
                .commitSha("0123456789abcdef0123456789abcdef01234567")
                .dockerfilePath("Dockerfile")
                .buildContextPath(".")
                .targetImageName("cicd-u100-r10")
                .targetImageTag("b1-0123456")
                .resourceLimits(defaultLimits)
                .workspacePath("target/workspaces/builds/users/100/repos/10/builds/1");
    }

    @Test
    @DisplayName("Should successfully validate a well-formed build request")
    void shouldValidateValidRequest() {
        DockerBuildRequest request = createValidRequestBuilder().build();
        assertThatCode(request::validate).doesNotThrowAnyException();
        assertThat(request.getFullImageRef()).isEqualTo("cicd-u100-r10:b1-0123456");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "invalid-sha",
            "12345",
            "0123456789abcdef0123456789abcdef0123456g", // invalid non-hex char
            "0123456789abcdef0123456789abcdef012345678", // 41 chars
            "0123456789abcdef0123456789abcdef012345"    // 38 chars
    })
    @DisplayName("Should reject invalid commit SHA formats")
    void shouldRejectInvalidCommitSha(String invalidSha) {
        DockerBuildRequest request = createValidRequestBuilder()
                .commitSha(invalidSha)
                .build();

        assertThatThrownBy(request::validate)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Commit SHA must be a valid 40-character hexadecimal string");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "../Dockerfile",
            "../../etc/passwd",
            "..\\Dockerfile",
            "/Dockerfile",
            "\\Dockerfile",
            "C:\\Dockerfile",
            "D:/workspace/Dockerfile",
            "Dockerfile\0evil"
    })
    @DisplayName("Should reject directory traversal or absolute paths in dockerfilePath")
    void shouldRejectPathTraversalInDockerfilePath(String unsafePath) {
        DockerBuildRequest request = createValidRequestBuilder()
                .dockerfilePath(unsafePath)
                .build();

        assertThatThrownBy(request::validate)
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "..",
            "../context",
            "/var/run",
            "\\app",
            "C:\\context"
    })
    @DisplayName("Should reject directory traversal or absolute paths in buildContextPath")
    void shouldRejectPathTraversalInBuildContextPath(String unsafeContext) {
        DockerBuildRequest request = createValidRequestBuilder()
                .buildContextPath(unsafeContext)
                .build();

        assertThatThrownBy(request::validate)
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "Dockerfile",
            "docker/Dockerfile",
            "deploy/production.Dockerfile",
            "src/main/docker/Dockerfile.jvm"
    })
    @DisplayName("Should accept safe relative dockerfile paths")
    void shouldAcceptSafeRelativeDockerfilePath(String safePath) {
        DockerBuildRequest request = createValidRequestBuilder()
                .dockerfilePath(safePath)
                .build();

        assertThatCode(request::validate).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Should reject missing resource limits")
    void shouldRejectMissingResourceLimits() {
        DockerBuildRequest request = createValidRequestBuilder()
                .resourceLimits(null)
                .build();

        assertThatThrownBy(request::validate)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Resource limits");
    }

    @Test
    @DisplayName("Should reject missing or invalid IDs")
    void shouldRejectInvalidIds() {
        assertThatThrownBy(() -> createValidRequestBuilder().buildId(null).build().validate())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> createValidRequestBuilder().repositoryId(0L).build().validate())
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> createValidRequestBuilder().userId(-5L).build().validate())
                .isInstanceOf(IllegalArgumentException.class);
    }
}
