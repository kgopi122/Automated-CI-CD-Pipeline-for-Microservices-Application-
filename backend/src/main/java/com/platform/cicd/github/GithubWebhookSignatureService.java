package com.platform.cicd.github;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.InvalidKeyException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

@Service
@Slf4j
public class GithubWebhookSignatureService {

    private static final String HMAC_SHA256_ALGORITHM = "HmacSHA256";
    private static final String SIGNATURE_PREFIX = "sha256=";

    private final String webhookSecret;

    public GithubWebhookSignatureService(@Value("${app.github.webhook-secret:}") String webhookSecret) {
        this.webhookSecret = webhookSecret;
    }

    /**
     * Verifies the HMAC-SHA256 signature header against the raw request body bytes.
     * Uses constant-time comparison to protect against timing attacks.
     * Never logs sensitive secret or signature information.
     *
     * @param payloadBytes Exact raw request body bytes
     * @param signatureHeader X-Hub-Signature-256 header value
     * @return true if signature is valid and verified, false otherwise
     */
    public boolean verifySignature(byte[] payloadBytes, String signatureHeader) {
        if (webhookSecret == null || webhookSecret.isBlank()) {
            log.warn("GitHub webhook secret is not configured; rejecting incoming webhook delivery");
            return false;
        }

        if (payloadBytes == null || signatureHeader == null || signatureHeader.isBlank()) {
            return false;
        }

        if (!signatureHeader.startsWith(SIGNATURE_PREFIX)) {
            return false;
        }

        String expectedHex = signatureHeader.substring(SIGNATURE_PREFIX.length()).trim();
        if (expectedHex.isEmpty()) {
            return false;
        }

        try {
            Mac mac = Mac.getInstance(HMAC_SHA256_ALGORITHM);
            SecretKeySpec secretKeySpec = new SecretKeySpec(webhookSecret.getBytes(StandardCharsets.UTF_8), HMAC_SHA256_ALGORITHM);
            mac.init(secretKeySpec);

            byte[] computedHmac = mac.doFinal(payloadBytes);
            String computedHex = HexFormat.of().formatHex(computedHmac);

            return MessageDigest.isEqual(
                    computedHex.getBytes(StandardCharsets.UTF_8),
                    expectedHex.toLowerCase().getBytes(StandardCharsets.UTF_8)
            );
        } catch (NoSuchAlgorithmException | InvalidKeyException e) {
            log.error("Failed to calculate HMAC signature: {}", e.getMessage());
            return false;
        }
    }
}

