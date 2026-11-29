package com.platform.cicd.security;

import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class EncryptionService {

    private static final String ALGORITHM = "AES";
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";
    private static final int GCM_IV_LENGTH_BYTES = 12; // 96 bits standard nonce for GCM
    private static final int GCM_TAG_LENGTH_BITS = 128; // 128 bits authentication tag
    private static final int EXPECTED_KEY_LENGTH_BYTES = 32; // 256 bits

    private final SecureRandom secureRandom = new SecureRandom();
    private final Map<Integer, SecretKey> keyRegistry = new ConcurrentHashMap<>();
    private int activeVersion = 1;

    public EncryptionService() {
        // Default constructor for Spring lifecycle
    }

    @Autowired
    public EncryptionService(@Value("${app.encryption.key:${ENCRYPTION_KEY:}}") String keyString,
                             @Value("${app.encryption.version:1}") int version) {
        if (keyString != null && !keyString.isBlank()) {
            registerKey(version, keyString);
            this.activeVersion = version;
        }
    }

    public EncryptionService(String singleKey) {
        registerKey(1, singleKey);
        this.activeVersion = 1;
    }

    @PostConstruct
    public void validateConfiguration() {
        if (keyRegistry.isEmpty()) {
            throw new IllegalStateException("EncryptionService failed initialization: no 256-bit AES encryption key configured");
        }
        if (!keyRegistry.containsKey(activeVersion)) {
            throw new IllegalStateException("Active encryption key version " + activeVersion + " is not registered");
        }
    }

    public synchronized void registerKey(int version, String keyString) {
        if (keyString == null || keyString.isBlank()) {
            throw new IllegalArgumentException("Encryption key cannot be null or empty");
        }

        byte[] keyBytes = null;
        String trimmed = keyString.trim();

        // 1. Check if the key is 64 hex characters (32 bytes = 256 bits)
        if (trimmed.length() == 64 && trimmed.matches("^[0-9a-fA-F]{64}$")) {
            try {
                keyBytes = java.util.HexFormat.of().parseHex(trimmed);
            } catch (IllegalArgumentException ignored) {
            }
        }

        // 2. Check if the key is Base64 encoded (32 bytes = 256 bits)
        if (keyBytes == null) {
            try {
                byte[] decoded = Base64.getDecoder().decode(trimmed);
                if (decoded.length == EXPECTED_KEY_LENGTH_BYTES) {
                    keyBytes = decoded;
                }
            } catch (IllegalArgumentException ignored) {
            }
        }

        // 3. Fall back to raw UTF-8 bytes
        if (keyBytes == null) {
            keyBytes = keyString.getBytes(StandardCharsets.UTF_8);
        }

        if (keyBytes.length != EXPECTED_KEY_LENGTH_BYTES) {
            throw new IllegalArgumentException("Invalid AES key length: expected " + EXPECTED_KEY_LENGTH_BYTES +
                    " bytes (256 bits), but got " + keyBytes.length + " bytes");
        }

        SecretKey secretKey = new SecretKeySpec(keyBytes, ALGORITHM);
        keyRegistry.put(version, secretKey);
    }

    public synchronized void setActiveVersion(int version) {
        if (!keyRegistry.containsKey(version)) {
            throw new IllegalArgumentException("Cannot set active version: key version " + version + " is not registered");
        }
        this.activeVersion = version;
    }

    public String encrypt(String plaintext) {
        if (plaintext == null) {
            return null;
        }
        if (plaintext.isEmpty()) {
            return "";
        }

        SecretKey key = keyRegistry.get(activeVersion);
        if (key == null) {
            throw new IllegalStateException("No encryption key available for active version: " + activeVersion);
        }

        try {
            byte[] iv = new byte[GCM_IV_LENGTH_BYTES];
            secureRandom.nextBytes(iv);

            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));

            byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));

            String ivBase64 = Base64.getEncoder().encodeToString(iv);
            String cipherBase64 = Base64.getEncoder().encodeToString(ciphertext);

            return "v" + activeVersion + ":" + ivBase64 + ":" + cipherBase64;
        } catch (GeneralSecurityException e) {
            throw new SecurityException("Failed to encrypt data", e);
        }
    }

    public String decrypt(String ciphertext) {
        if (ciphertext == null) {
            return null;
        }
        if (ciphertext.isEmpty()) {
            return "";
        }

        String[] parts = ciphertext.split(":", 3);
        if (parts.length != 3 || !parts[0].startsWith("v")) {
            throw new SecurityException("Invalid ciphertext format: missing version or components");
        }

        int version;
        try {
            version = Integer.parseInt(parts[0].substring(1));
        } catch (NumberFormatException e) {
            throw new SecurityException("Invalid ciphertext version identifier");
        }

        SecretKey key = keyRegistry.get(version);
        if (key == null) {
            throw new SecurityException("Unknown encryption key version: " + version);
        }

        try {
            byte[] iv = Base64.getDecoder().decode(parts[1]);
            if (iv.length != GCM_IV_LENGTH_BYTES) {
                throw new SecurityException("Invalid nonce length in ciphertext");
            }

            byte[] cipherBytes = Base64.getDecoder().decode(parts[2]);

            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(GCM_TAG_LENGTH_BITS, iv));

            byte[] plaintextBytes = cipher.doFinal(cipherBytes);
            return new String(plaintextBytes, StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            // GeneralSecurityException covers AEADBadTagException, BadPaddingException, IllegalBlockSizeException
            throw new SecurityException("Decryption failed: corrupted ciphertext or authentication tag mismatch", e);
        }
    }
}

