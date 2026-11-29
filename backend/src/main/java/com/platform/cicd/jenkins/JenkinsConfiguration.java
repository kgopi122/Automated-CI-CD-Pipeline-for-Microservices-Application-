package com.platform.cicd.jenkins;

import jakarta.annotation.PostConstruct;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.util.Set;

@Configuration
@ConfigurationProperties(prefix = "app.jenkins")
@Getter
@Setter
public class JenkinsConfiguration {

    private static final Set<String> KNOWN_PLACEHOLDERS = Set.of(
            "placeholder_jenkins_api_token",
            "placeholder_jenkins_username",
            "placeholder",
            "changeme",
            "your_jenkins_api_token",
            "your_jenkins_username",
            "<jenkins_api_token>",
            "<jenkins_username>",
            "todo"
    );

    private String url = "http://localhost:8080";
    private String username;
    private String apiToken;
    private int connectTimeoutMs = 5000;
    private int readTimeoutMs = 10000;
    private int staleTriggerTimeoutSeconds = 300;

    public java.time.Duration getStaleTriggerTimeout() {
        return java.time.Duration.ofSeconds(staleTriggerTimeoutSeconds > 0 ? staleTriggerTimeoutSeconds : 300);
    }

    /**
     * Validates Jenkins service credentials at application startup.
     * Fails startup if credentials are missing, blank, or match known placeholder patterns.
     * Never logs or exposes credential values in error messages.
     */
    @PostConstruct
    public void validateCredentials() {
        if (username == null || username.isBlank()) {
            throw new IllegalStateException(
                    "Jenkins configuration error: JENKINS_USERNAME must be explicitly configured through environment variables and cannot be blank."
            );
        }
        if (isPlaceholder(username)) {
            throw new IllegalStateException(
                    "Jenkins configuration error: JENKINS_USERNAME contains an unresolved placeholder value. Please configure a valid Jenkins service username."
            );
        }

        if (apiToken == null || apiToken.isBlank()) {
            throw new IllegalStateException(
                    "Jenkins configuration error: JENKINS_API_TOKEN must be explicitly configured through environment variables and cannot be blank."
            );
        }
        if (isPlaceholder(apiToken)) {
            throw new IllegalStateException(
                    "Jenkins configuration error: JENKINS_API_TOKEN contains an unresolved placeholder value. Please configure a valid Jenkins API token."
            );
        }
    }

    private boolean isPlaceholder(String value) {
        String trimmed = value.trim().toLowerCase();
        return KNOWN_PLACEHOLDERS.contains(trimmed)
                || trimmed.startsWith("placeholder")
                || (trimmed.startsWith("<") && trimmed.endsWith(">"));
    }

    /**
     * Returns sanitized base URL without trailing slashes.
     */
    public String getCleanBaseUrl() {
        if (url == null || url.isBlank()) {
            return "http://localhost:8080";
        }
        String clean = url.trim();
        while (clean.endsWith("/")) {
            clean = clean.substring(0, clean.length() - 1);
        }
        return clean;
    }
}
