package com.platform.cicd.common;

import java.util.List;
import java.util.regex.Pattern;

/**
 * Centralized utility for sanitizing sensitive data from log statements,
 * error messages, diagnostics, and structured build log streams.
 *
 * <p>Redacts:
 * <ul>
 *   <li>Passwords, API keys, bearer tokens, private keys, and secrets.</li>
 *   <li>GitHub personal and installation access tokens.</li>
 *   <li>Authorization and proxy-authorization HTTP headers.</li>
 *   <li>Database connection strings and embedded URI credentials.</li>
 *   <li>Docker daemon endpoints (unix socket, npipe, tcp).</li>
 *   <li>Jenkins user credentials, API tokens, and crumbs.</li>
 *   <li>Sensitive environment variable assignments (e.g. SECRET_KEY=...).</li>
 *   <li>Absolute host filesystem paths (Windows drive letters and Unix standard roots).</li>
 * </ul>
 */
public final class SecureLogSanitizer {

    private SecureLogSanitizer() {
        // Utility class
    }

    // 1. Authorization and Bearer headers
    private static final Pattern AUTH_HEADER_PATTERN = Pattern.compile(
            "(?i)(authorization|proxy-authorization|x-auth-token|x-api-key)(\\s*[:=]\\s*)(?:Bearer\\s+)?[^\\s,;\"'<>]+",
            Pattern.CASE_INSENSITIVE
    );

    private static final Pattern BEARER_TOKEN_PATTERN = Pattern.compile(
            "(?i)\\bBearer\\s+[a-zA-Z0-9_\\-\\.]{10,}",
            Pattern.CASE_INSENSITIVE
    );

    // 2. GitHub specific token prefixes (ghp, gho, ghu, ghs, ghr)
    private static final Pattern GITHUB_TOKEN_PATTERN = Pattern.compile(
            "\\bgh[pousr]_[a-zA-Z0-9]{30,255}\\b"
    );

    // 3. Generic key-value credentials: password=xyz, token: xyz, secret=xyz
    private static final Pattern KEY_VALUE_SECRET_PATTERN = Pattern.compile(
            "(?i)(password|passwd|pwd|token|accesstoken|refreshtoken|secret|api[_-]?key|client[_-]?secret|private[_-]?key)(\\s*[:=]\\s*)[^\\s,;\"'<>]+",
            Pattern.CASE_INSENSITIVE
    );

    // 4. JSON-formatted credentials: "password": "xyz"
    private static final Pattern JSON_SECRET_PATTERN = Pattern.compile(
            "(?i)\"(password|secret|token|accesstoken|refreshtoken|key|authorization|credentials)\"\\s*:\\s*\"[^\"]+\"",
            Pattern.CASE_INSENSITIVE
    );

    // 5. Embedded URI credentials: http://user:pass@host:port
    private static final Pattern URI_CREDENTIAL_PATTERN = Pattern.compile(
            "([a-zA-Z][a-zA-Z0-9+.-]*://)([^:@\\s]+):([^@\\s]+)@"
    );

    // 6. JDBC Connection strings
    private static final Pattern JDBC_PATTERN = Pattern.compile(
            "(?i)jdbc:(?:mysql|postgresql|oracle|mariadb)://[^\\s,;\"'<>]+"
    );

    // 7. Docker endpoints (unix://, npipe://, tcp://)
    private static final Pattern DOCKER_SOCKET_PATTERN = Pattern.compile(
            "(?i)(unix://[\\w/.-]+|npipe://[\\w/.-]+|tcp://[\\w/.:-]+)"
    );

    // 8. Jenkins credentials
    private static final Pattern JENKINS_CREDENTIAL_PATTERN = Pattern.compile(
            "(?i)(jenkins[_-]?(?:api[_-]?token|crumb|password|user|token))(\\s*[:=]\\s*)[^\\s,;\"'<>]+",
            Pattern.CASE_INSENSITIVE
    );

    // 9. Environment variables with sensitive names: SECRET_KEY=xyz (ignoring already redacted values)
    private static final Pattern SENSITIVE_ENV_PATTERN = Pattern.compile(
            "(?i)\\b([A-Z0-9_]{0,64}?(?:PASSWORD|SECRET|TOKEN|KEY|CREDENTIAL|AUTH)[A-Z0-9_]{0,64})=([^\\*\\s,;\"'<>][^\\s,;\"']*)",
            Pattern.CASE_INSENSITIVE
    );

    // 10. Absolute filesystem paths (Windows: C:\... or C:/..., Unix: /home/..., /var/..., etc.)
    private static final Pattern WINDOWS_PATH_PATTERN = Pattern.compile(
            "(?<![a-zA-Z0-9])([A-Za-z]:[\\\\/][^\\s,;\"'<>]*(?<![:/]))"
    );

    private static final Pattern UNIX_PATH_PATTERN = Pattern.compile(
            "(?<![a-zA-Z0-9_])(/(?:home|root|etc|var|tmp|usr|opt|mnt|app|proc|sys|Users|Program Files)[^\\s,;\"'<>]*(?<![:/]))"
    );

    /**
     * Sanitizes input string by replacing all discovered secrets, credentials,
     * sensitive endpoints, and host filesystem paths with safe redact markers.
     *
     * @param input Raw text to sanitize
     * @return Sanitized text with sensitive data redacted
     */
    public static String sanitize(String input) {
        if (input == null || input.isBlank()) {
            return input;
        }

        String result = input;

        // 1. Redact authorization headers
        if (result.contains(":") || result.contains("=")) {
            result = AUTH_HEADER_PATTERN.matcher(result).replaceAll("$1$2***REDACTED***");
        }
        if (result.contains("Bearer ") || result.contains("bearer ")) {
            result = BEARER_TOKEN_PATTERN.matcher(result).replaceAll("Bearer [REDACTED]");
        }

        // 2. Redact GitHub tokens
        if (result.contains("ghp_") || result.contains("gho_") || result.contains("ghu_") || result.contains("ghs_") || result.contains("ghr_")) {
            result = GITHUB_TOKEN_PATTERN.matcher(result).replaceAll("[REDACTED_TOKEN]");
        }

        // 3. Redact key-value secrets
        if (result.contains("=") || result.contains(":")) {
            result = KEY_VALUE_SECRET_PATTERN.matcher(result).replaceAll("$1$2***REDACTED***");
        }

        // 4. Redact JSON secrets
        if (result.contains("\":") || result.contains("\" :")) {
            result = JSON_SECRET_PATTERN.matcher(result).replaceAll("\"$1\":\"[REDACTED]\"");
        }

        // 5. Redact embedded credentials in URIs
        if (result.contains("://") && result.contains("@")) {
            result = URI_CREDENTIAL_PATTERN.matcher(result).replaceAll("$1***:***@");
        }

        // 6. Redact JDBC connection strings
        if (result.contains("jdbc:")) {
            result = JDBC_PATTERN.matcher(result).replaceAll("jdbc:[REDACTED_DB_URL]");
        }

        // 7. Redact Jenkins credentials
        if (result.toLowerCase().contains("jenkins") && (result.contains("=") || result.contains(":"))) {
            result = JENKINS_CREDENTIAL_PATTERN.matcher(result).replaceAll("$1$2***REDACTED***");
        }

        // 8. Redact sensitive environment variables
        if (result.indexOf('=') >= 0) {
            result = SENSITIVE_ENV_PATTERN.matcher(result).replaceAll("$1=***REDACTED***");
        }

        // 9. Redact Docker endpoints
        if (result.contains("unix://") || result.contains("npipe://") || result.contains("tcp://")) {
            result = DOCKER_SOCKET_PATTERN.matcher(result).replaceAll("[REDACTED_DOCKER_ENDPOINT]");
        }

        // 10. Redact absolute filesystem paths
        if (result.contains(":\\") || result.contains(":/")) {
            result = WINDOWS_PATH_PATTERN.matcher(result).replaceAll("[REDACTED_PATH]");
        }
        if (result.contains("/")) {
            result = UNIX_PATH_PATTERN.matcher(result).replaceAll("[REDACTED_PATH]");
        }

        return result.trim();
    }

    /**
     * Extracts a safe diagnostic summary from an exception without logging the full stack trace.
     *
     * @param t Throwable
     * @return Safe string containing exception simple name and sanitized message
     */
    public static String safeExceptionSummary(Throwable t) {
        if (t == null) {
            return "none";
        }
        String className = t.getClass().getSimpleName();
        String rawMsg = t.getMessage();
        if (rawMsg == null || rawMsg.isBlank()) {
            return className;
        }
        return className + ": " + sanitize(rawMsg);
    }
}
