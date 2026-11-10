package com.platform.cicd.common;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;

class SecureLogSanitizerTest {

    @Test
    @DisplayName("1. Passwords and generic tokens in key-value formats are redacted")
    void shouldRedactPasswordsAndTokens() {
        String input = "Connecting with password=SuperSecretPassword123 and token: ghp_123456789012345678901234567890123456";
        String sanitized = SecureLogSanitizer.sanitize(input);

        assertThat(sanitized).doesNotContain("SuperSecretPassword123");
        assertThat(sanitized).doesNotContain("ghp_123456789012345678901234567890123456");
        assertThat(sanitized).contains("password=***REDACTED***");
        assertThat(sanitized).contains("token: ***REDACTED***");
    }

    @Test
    @DisplayName("2. Authorization and Bearer headers are redacted")
    void shouldRedactAuthorizationHeaders() {
        String input = "Request failed: Authorization: Bearer eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.e30.t-IDc735";
        String sanitized = SecureLogSanitizer.sanitize(input);

        assertThat(sanitized).doesNotContain("eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9");
        assertThat(sanitized).contains("Authorization: ***REDACTED***");
    }

    @Test
    @DisplayName("3. Absolute Windows and Unix filesystem paths are redacted")
    void shouldRedactFilesystemPaths() {
        String windowsPath = "Failed to open config at C:\\Users\\Administrator\\AppData\\Local\\Temp\\build.log";
        String sanitizedWin = SecureLogSanitizer.sanitize(windowsPath);
        assertThat(sanitizedWin).doesNotContain("C:\\Users\\Administrator");
        assertThat(sanitizedWin).contains("[REDACTED_PATH]");

        String unixPath = "Failed to bind workspace at /var/log/cicd-platform/build_100.log";
        String sanitizedUnix = SecureLogSanitizer.sanitize(unixPath);
        assertThat(sanitizedUnix).doesNotContain("/var/log/cicd-platform");
        assertThat(sanitizedUnix).contains("[REDACTED_PATH]");
    }

    @Test
    @DisplayName("4. Database connection strings and URI credentials are redacted")
    void shouldRedactConnectionStringsAndUriCredentials() {
        String dbUrl = "Unable to connect to jdbc:mysql://db-prod.internal:3306/cicd?user=root&password=secretDbPassword";
        String sanitizedDb = SecureLogSanitizer.sanitize(dbUrl);
        assertThat(sanitizedDb).doesNotContain("db-prod.internal");
        assertThat(sanitizedDb).doesNotContain("secretDbPassword");
        assertThat(sanitizedDb).contains("jdbc:[REDACTED_DB_URL]");

        String httpUri = "Git clone failed from https://dev-user:ghp_personalSecretToken12345@github.com/org/repo.git";
        String sanitizedUri = SecureLogSanitizer.sanitize(httpUri);
        assertThat(sanitizedUri).doesNotContain("ghp_personalSecretToken12345");
        assertThat(sanitizedUri).contains("https://***:***@github.com");
    }

    @Test
    @DisplayName("5. Docker daemon endpoints (unix, tcp, npipe) are redacted")
    void shouldRedactDockerEndpoints() {
        String unixDocker = "Cannot reach Docker daemon at unix:///var/run/docker.sock";
        String sanitizedUnix = SecureLogSanitizer.sanitize(unixDocker);
        assertThat(sanitizedUnix).doesNotContain("/var/run/docker.sock");
        assertThat(sanitizedUnix).contains("[REDACTED_DOCKER_ENDPOINT]");

        String tcpDocker = "Connecting to remote worker at tcp://192.168.1.100:2375";
        String sanitizedTcp = SecureLogSanitizer.sanitize(tcpDocker);
        assertThat(sanitizedTcp).doesNotContain("192.168.1.100:2375");
        assertThat(sanitizedTcp).contains("[REDACTED_DOCKER_ENDPOINT]");
    }

    @Test
    @DisplayName("6. Jenkins API credentials and tokens are redacted")
    void shouldRedactJenkinsCredentials() {
        String input = "Trigger failed with jenkins_api_token=11a2b3c4d5e6f7a8b9c0 and jenkins_crumb=9988776655";
        String sanitized = SecureLogSanitizer.sanitize(input);

        assertThat(sanitized).doesNotContain("11a2b3c4d5e6f7a8b9c0");
        assertThat(sanitized).doesNotContain("9988776655");
        assertThat(sanitized).contains("jenkins_api_token=***REDACTED***");
        assertThat(sanitized).contains("jenkins_crumb=***REDACTED***");
    }

    @Test
    @DisplayName("7. Sensitive environment variables are redacted")
    void shouldRedactSensitiveEnvironmentVariables() {
        String input = "Env set: DB_PASSWORD=mySuperSecretPass, GITHUB_TOKEN=ghp_abc12345678901234567890123456789, NORMAL_VAR=hello";
        String sanitized = SecureLogSanitizer.sanitize(input);

        assertThat(sanitized).doesNotContain("mySuperSecretPass");
        assertThat(sanitized).doesNotContain("ghp_abc12345678901234567890123456789");
        assertThat(sanitized).contains("DB_PASSWORD=***REDACTED***");
        assertThat(sanitized).contains("GITHUB_TOKEN=***REDACTED***");
        assertThat(sanitized).contains("NORMAL_VAR=hello");
    }

    @Test
    @DisplayName("8. Safe exception summary extracts type and sanitized message without stack traces")
    void shouldExtractSafeExceptionSummaryWithoutStackTrace() {
        Exception sensitiveEx = new RuntimeException("Connection to tcp://docker:2375 failed with password=topsecret and file /tmp/secrets.txt");
        String summary = SecureLogSanitizer.safeExceptionSummary(sensitiveEx);

        assertThat(summary).startsWith("RuntimeException:");
        assertThat(summary).doesNotContain("topsecret");
        assertThat(summary).doesNotContain("/tmp/secrets.txt");
        assertThat(summary).doesNotContain("tcp://docker:2375");
        assertThat(summary).doesNotContain("\tat ");
        assertThat(summary).contains("password=***REDACTED***");
        assertThat(summary).contains("[REDACTED_DOCKER_ENDPOINT]");
        assertThat(summary).contains("[REDACTED_PATH]");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("9. Null and blank inputs are handled safely")
    void shouldHandleNullAndBlankSafely(String blank) {
        assertThat(SecureLogSanitizer.sanitize(blank)).isEqualTo(blank);
        assertThat(SecureLogSanitizer.sanitize(null)).isNull();
        assertThat(SecureLogSanitizer.safeExceptionSummary(null)).isEqualTo("none");
    }
}

