package com.platform.cicd.security;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class EncryptionServiceTest {

    // 32-byte (256-bit) test keys
    private static final String TEST_KEY_V1 = "0123456789abcdef0123456789abcdef";
    private static final String TEST_KEY_V2 = "fedcba9876543210fedcba9876543210";

    private EncryptionService encryptionService;

    @BeforeEach
    void setUp() {
        encryptionService = new EncryptionService(TEST_KEY_V1, 1);
        encryptionService.validateConfiguration();
    }

    @Test
    @DisplayName("Should successfully encrypt and decrypt plaintext back to original")
    void testEncryptAndDecryptSuccess() {
        String plaintext = "github_pat_11AEXAMPLE_TOKEN_VALUE_FOR_TESTING_12345";
        String ciphertext = encryptionService.encrypt(plaintext);

        assertNotNull(ciphertext);
        assertNotEquals(plaintext, ciphertext);
        assertTrue(ciphertext.startsWith("v1:"));

        String decrypted = encryptionService.decrypt(ciphertext);
        assertEquals(plaintext, decrypted);
    }

    @Test
    @DisplayName("Should generate different nonces (and different ciphertexts) for identical plaintext")
    void testDifferentNoncesForSamePlaintext() {
        String plaintext = "my-super-secret-password";

        String ciphertext1 = encryptionService.encrypt(plaintext);
        String ciphertext2 = encryptionService.encrypt(plaintext);

        assertNotEquals(ciphertext1, ciphertext2, "Ciphertexts must differ due to fresh randomized nonces");

        String[] parts1 = ciphertext1.split(":", 3);
        String[] parts2 = ciphertext2.split(":", 3);

        assertNotEquals(parts1[1], parts2[1], "Nonces (IVs) must be unique per encryption operation");

        assertEquals(plaintext, encryptionService.decrypt(ciphertext1));
        assertEquals(plaintext, encryptionService.decrypt(ciphertext2));
    }

    @Test
    @DisplayName("Should throw SecurityException when ciphertext is tampered (AEAD tag mismatch)")
    void testTamperedCiphertextThrowsSecurityException() {
        String plaintext = "webhook_secret_hmac_key_value";
        String ciphertext = encryptionService.encrypt(plaintext);

        String[] parts = ciphertext.split(":", 3);
        byte[] cipherBytes = Base64.getDecoder().decode(parts[2]);

        // Tamper with the last byte (part of the 128-bit authentication tag)
        cipherBytes[cipherBytes.length - 1] ^= 0x01;
        String tamperedCipherBase64 = Base64.getEncoder().encodeToString(cipherBytes);
        String tamperedCiphertext = parts[0] + ":" + parts[1] + ":" + tamperedCipherBase64;

        assertThrows(SecurityException.class, () -> encryptionService.decrypt(tamperedCiphertext));
    }

    @Test
    @DisplayName("Should throw SecurityException when nonce (IV) is tampered")
    void testTamperedIvThrowsSecurityException() {
        String plaintext = "some-confidential-environment-variable=production";
        String ciphertext = encryptionService.encrypt(plaintext);

        String[] parts = ciphertext.split(":", 3);
        byte[] ivBytes = Base64.getDecoder().decode(parts[1]);

        // Tamper with an IV byte
        ivBytes[0] ^= 0xFF;
        String tamperedIvBase64 = Base64.getEncoder().encodeToString(ivBytes);
        String tamperedCiphertext = parts[0] + ":" + tamperedIvBase64 + ":" + parts[2];

        assertThrows(SecurityException.class, () -> encryptionService.decrypt(tamperedCiphertext));
    }

    @Test
    @DisplayName("Should reject keys that are not 256 bits (32 bytes)")
    void testInvalidKeyLengthThrowsIllegalArgumentException() {
        // 16 bytes (128-bit) key
        assertThrows(IllegalArgumentException.class, () -> new EncryptionService("1234567890123456"));

        // 24 bytes (192-bit) key
        assertThrows(IllegalArgumentException.class, () -> new EncryptionService("123456789012345678901234"));

        // Empty key
        assertThrows(IllegalArgumentException.class, () -> new EncryptionService(""));

        // Null key
        assertThrows(IllegalArgumentException.class, () -> new EncryptionService(null));
    }

    @Test
    @DisplayName("Should handle null and empty input safely")
    void testEmptyAndNullInputHandling() {
        assertNull(encryptionService.encrypt(null));
        assertEquals("", encryptionService.encrypt(""));

        assertNull(encryptionService.decrypt(null));
        assertEquals("", encryptionService.decrypt(""));
    }

    @Test
    @DisplayName("Should reject malformed ciphertext without proper versioned format")
    void testMalformedCiphertextFormat() {
        assertThrows(SecurityException.class, () -> encryptionService.decrypt("plain_unencrypted_text"));
        assertThrows(SecurityException.class, () -> encryptionService.decrypt("v1:only_two_parts"));
        assertThrows(SecurityException.class, () -> encryptionService.decrypt("x1:invalid_version_prefix:abc"));
    }

    @Test
    @DisplayName("Should support 64-character hex key (256 bits)")
    void testHexKeySupport() {
        String hexKey = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
        EncryptionService service = new EncryptionService(hexKey, 1);
        service.validateConfiguration();

        String plaintext = "secret-token-encrypted-with-hex-key";
        String ciphertext = service.encrypt(plaintext);
        assertNotNull(ciphertext);
        assertEquals(plaintext, service.decrypt(ciphertext));
    }

    @Test
    @DisplayName("Should support 44-character Base64 key (256 bits)")
    void testBase64KeySupport() {
        // Base64 encoding of 32 bytes (256 bits)
        String base64Key = Base64.getEncoder().encodeToString("0123456789abcdef0123456789abcdef".getBytes(java.nio.charset.StandardCharsets.UTF_8));
        EncryptionService service = new EncryptionService(base64Key, 1);
        service.validateConfiguration();

        String plaintext = "secret-token-encrypted-with-base64-key";
        String ciphertext = service.encrypt(plaintext);
        assertNotNull(ciphertext);
        assertEquals(plaintext, service.decrypt(ciphertext));
    }

    @Test
    @DisplayName("Should support key rotation across versions (v1 -> v2)")
    void testKeyRotationSupport() {
        // Encrypt with v1
        String plaintext = "persisted-token-before-rotation";
        String v1Ciphertext = encryptionService.encrypt(plaintext);
        assertTrue(v1Ciphertext.startsWith("v1:"));

        // Register v2 key and set it as active
        encryptionService.registerKey(2, TEST_KEY_V2);
        encryptionService.setActiveVersion(2);

        // New encryptions use v2
        String v2Ciphertext = encryptionService.encrypt("new-token-after-rotation");
        assertTrue(v2Ciphertext.startsWith("v2:"));

        // Existing v1 ciphertext can still be successfully decrypted using v1 key
        assertEquals(plaintext, encryptionService.decrypt(v1Ciphertext));

        // New v2 ciphertext can be decrypted using v2 key
        assertEquals("new-token-after-rotation", encryptionService.decrypt(v2Ciphertext));
    }
}

