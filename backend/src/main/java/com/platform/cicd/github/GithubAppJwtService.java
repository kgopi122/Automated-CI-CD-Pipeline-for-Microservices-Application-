package com.platform.cicd.github;

import io.jsonwebtoken.Jwts;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;

@Slf4j
@Service
public class GithubAppJwtService {

    private static final Duration JWT_EXPIRATION = Duration.ofMinutes(10);
    private static final Duration CLOCK_DRIFT = Duration.ofSeconds(60);

    private final String appId;
    private final PrivateKey privateKey;

    @Autowired
    public GithubAppJwtService(
            @Value("${app.github.app.id:${GITHUB_APP_ID:}}") String appId,
            @Value("${app.github.app.private-key:${GITHUB_APP_PRIVATE_KEY:}}") String privateKeyPem) {
        this.appId = appId != null ? appId.trim() : "";
        if (privateKeyPem != null && !privateKeyPem.isBlank() && isValidPemFormat(privateKeyPem)) {
            this.privateKey = parsePrivateKeyFromPem(privateKeyPem);
        } else {
            if (privateKeyPem != null && !privateKeyPem.isBlank()) {
                log.warn("GitHub App private key is not a valid PEM (appears to be unconfigured or placeholder). GitHub App authentication will remain unconfigured.");
            }
            this.privateKey = null;
        }
    }

    private static boolean isValidPemFormat(String pem) {
        return pem != null && pem.contains("PRIVATE KEY");
    }

    // Testing constructor for injecting App ID and PrivateKey directly
    public GithubAppJwtService(String appId, PrivateKey privateKey) {
        this.appId = appId != null ? appId.trim() : "";
        this.privateKey = privateKey;
    }

    public String generateAppJwt() {
        if (appId == null || appId.isBlank()) {
            throw new IllegalStateException("GitHub App ID is not configured");
        }
        if (privateKey == null) {
            throw new IllegalStateException("GitHub App Private Key is not configured");
        }

        Instant now = Instant.now();
        Instant issuedAt = now.minus(CLOCK_DRIFT);
        Instant expiration = now.plus(JWT_EXPIRATION);

        return Jwts.builder()
                .issuer(appId)
                .issuedAt(Date.from(issuedAt))
                .expiration(Date.from(expiration))
                .signWith(privateKey, Jwts.SIG.RS256)
                .compact();
    }

    public String getAppId() {
        return appId;
    }

    public boolean isConfigured() {
        return !appId.isBlank() && privateKey != null;
    }

    private static PrivateKey parsePrivateKeyFromPem(String pem) {
        try {
            String sanitized = pem.replace("-----BEGIN RSA PRIVATE KEY-----", "")
                    .replace("-----END RSA PRIVATE KEY-----", "")
                    .replace("-----BEGIN PRIVATE KEY-----", "")
                    .replace("-----END PRIVATE KEY-----", "")
                    .replaceAll("\\s+", "");

            byte[] decoded = Base64.getDecoder().decode(sanitized);

            KeyFactory keyFactory = KeyFactory.getInstance("RSA");

            try {
                // Try PKCS#8 specification
                PKCS8EncodedKeySpec keySpec = new PKCS8EncodedKeySpec(decoded);
                return keyFactory.generatePrivate(keySpec);
            } catch (Exception pkcs8Ex) {
                // Wrap PKCS#1 DER bytes into PKCS#8 structure
                byte[] pkcs8Bytes = wrapPkcs1InPkcs8(decoded);
                PKCS8EncodedKeySpec keySpec = new PKCS8EncodedKeySpec(pkcs8Bytes);
                return keyFactory.generatePrivate(keySpec);
            }
        } catch (Exception e) {
            log.error("Failed to parse GitHub App private key: {}", e.getMessage());
            throw new IllegalArgumentException("Invalid GitHub App private key format. Must be valid RSA PEM.", e);
        }
    }

    private static byte[] wrapPkcs1InPkcs8(byte[] pkcs1Bytes) {
        // Standard PKCS#8 prefix for RSA 1.2.840.113549.1.1.1
        byte[] rsaOidPrefix = new byte[]{
                0x30, 0x0d, 0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01, 0x01, 0x05, 0x00
        };

        int pkcs1Len = pkcs1Bytes.length;
        byte[] octetHeader = encodeLengthPrefix(0x04, pkcs1Len);

        int innerLen = 3 + rsaOidPrefix.length + octetHeader.length + pkcs1Len;
        byte[] seqHeader = encodeLengthPrefix(0x30, innerLen);

        byte[] pkcs8 = new byte[seqHeader.length + 3 + rsaOidPrefix.length + octetHeader.length + pkcs1Len];
        int pos = 0;

        System.arraycopy(seqHeader, 0, pkcs8, pos, seqHeader.length);
        pos += seqHeader.length;

        // Version = 0 (INTEGER)
        pkcs8[pos++] = 0x02;
        pkcs8[pos++] = 0x01;
        pkcs8[pos++] = 0x00;

        System.arraycopy(rsaOidPrefix, 0, pkcs8, pos, rsaOidPrefix.length);
        pos += rsaOidPrefix.length;

        System.arraycopy(octetHeader, 0, pkcs8, pos, octetHeader.length);
        pos += octetHeader.length;

        System.arraycopy(pkcs1Bytes, 0, pkcs8, pos, pkcs1Len);

        return pkcs8;
    }

    private static byte[] encodeLengthPrefix(int tag, int length) {
        if (length < 128) {
            return new byte[]{(byte) tag, (byte) length};
        } else if (length < 256) {
            return new byte[]{(byte) tag, (byte) 0x81, (byte) length};
        } else {
            return new byte[]{(byte) tag, (byte) 0x82, (byte) (length >> 8), (byte) (length & 0xff)};
        }
    }
}

