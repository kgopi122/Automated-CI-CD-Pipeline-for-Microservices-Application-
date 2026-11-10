package com.platform.cicd.github;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GithubWebhookSignatureServiceTest {

    private static final String SECRET = "test-webhook-secret-123456";

    private String computeHmacHex(String secret, byte[] payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HexFormat.of().formatHex(mac.doFinal(payload));
    }

    @Test
    @DisplayName("Should successfully verify valid signature")
    void verifySignature_Valid() throws Exception {
        GithubWebhookSignatureService service = new GithubWebhookSignatureService(SECRET);
        byte[] payload = "{\"ref\":\"refs/heads/main\"}".getBytes(StandardCharsets.UTF_8);
        String hex = computeHmacHex(SECRET, payload);
        String header = "sha256=" + hex;

        assertTrue(service.verifySignature(payload, header));
    }

    @Test
    @DisplayName("Should reject tampered payload")
    void verifySignature_TamperedPayload() throws Exception {
        GithubWebhookSignatureService service = new GithubWebhookSignatureService(SECRET);
        byte[] payload = "{\"ref\":\"refs/heads/main\"}".getBytes(StandardCharsets.UTF_8);
        byte[] tamperedPayload = "{\"ref\":\"refs/heads/malicious\"}".getBytes(StandardCharsets.UTF_8);
        String hex = computeHmacHex(SECRET, payload);
        String header = "sha256=" + hex;

        assertFalse(service.verifySignature(tamperedPayload, header));
    }

    @Test
    @DisplayName("Should reject invalid signature")
    void verifySignature_InvalidSignature() {
        GithubWebhookSignatureService service = new GithubWebhookSignatureService(SECRET);
        byte[] payload = "{\"ref\":\"refs/heads/main\"}".getBytes(StandardCharsets.UTF_8);
        String header = "sha256=abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789";

        assertFalse(service.verifySignature(payload, header));
    }

    @Test
    @DisplayName("Should reject header missing sha256 prefix")
    void verifySignature_MissingPrefix() throws Exception {
        GithubWebhookSignatureService service = new GithubWebhookSignatureService(SECRET);
        byte[] payload = "{\"ref\":\"refs/heads/main\"}".getBytes(StandardCharsets.UTF_8);
        String hex = computeHmacHex(SECRET, payload);

        assertFalse(service.verifySignature(payload, hex));
    }

    @Test
    @DisplayName("Should reject null or empty signature header")
    void verifySignature_NullOrEmptyHeader() {
        GithubWebhookSignatureService service = new GithubWebhookSignatureService(SECRET);
        byte[] payload = "{}".getBytes(StandardCharsets.UTF_8);

        assertFalse(service.verifySignature(payload, null));
        assertFalse(service.verifySignature(payload, ""));
        assertFalse(service.verifySignature(payload, "   "));
    }

    @Test
    @DisplayName("Should reject null payload")
    void verifySignature_NullPayload() {
        GithubWebhookSignatureService service = new GithubWebhookSignatureService(SECRET);

        assertFalse(service.verifySignature(null, "sha256=123456"));
    }

    @Test
    @DisplayName("Should reject if secret is not configured")
    void verifySignature_UnconfiguredSecret() {
        GithubWebhookSignatureService service = new GithubWebhookSignatureService("");
        byte[] payload = "{}".getBytes(StandardCharsets.UTF_8);

        assertFalse(service.verifySignature(payload, "sha256=123456"));
    }
}

