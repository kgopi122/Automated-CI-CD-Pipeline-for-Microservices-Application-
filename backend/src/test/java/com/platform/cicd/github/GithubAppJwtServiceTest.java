package com.platform.cicd.github;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.Jwts;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.util.Base64;
import java.util.Date;

import static org.junit.jupiter.api.Assertions.*;

class GithubAppJwtServiceTest {

    private KeyPair keyPair;
    private RSAPrivateKey privateKey;
    private RSAPublicKey publicKey;
    private String privateKeyPem;

    private static final String APP_ID = "123456";

    @BeforeEach
    void setUp() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        keyPair = generator.generateKeyPair();
        privateKey = (RSAPrivateKey) keyPair.getPrivate();
        publicKey = (RSAPublicKey) keyPair.getPublic();

        String base64Key = Base64.getEncoder().encodeToString(privateKey.getEncoded());
        privateKeyPem = "-----BEGIN PRIVATE KEY-----\n" + base64Key + "\n-----END PRIVATE KEY-----";
    }

    @Test
    @DisplayName("Should generate valid signed RS256 JWT with correct issuer and expiration")
    void testGenerateAppJwtSuccess() {
        GithubAppJwtService jwtService = new GithubAppJwtService(APP_ID, privateKeyPem);

        String jwt = jwtService.generateAppJwt();

        assertNotNull(jwt);
        assertFalse(jwt.isBlank());

        // Validate using public key
        Jws<Claims> claimsJws = Jwts.parser()
                .verifyWith(publicKey)
                .build()
                .parseSignedClaims(jwt);

        Claims claims = claimsJws.getPayload();
        assertEquals(APP_ID, claims.getIssuer());

        Date now = new Date();
        // Issued at should be roughly 60 seconds before now
        assertTrue(claims.getIssuedAt().before(now));
        // Expiration should be in the future (within ~10 minutes)
        assertTrue(claims.getExpiration().after(now));
    }

    @Test
    @DisplayName("Should accept KeyPair directly in constructor for tests")
    void testDirectPrivateKeyConstructor() {
        GithubAppJwtService jwtService = new GithubAppJwtService(APP_ID, privateKey);

        String jwt = jwtService.generateAppJwt();
        assertNotNull(jwt);

        Jws<Claims> claimsJws = Jwts.parser()
                .verifyWith(publicKey)
                .build()
                .parseSignedClaims(jwt);

        assertEquals(APP_ID, claimsJws.getPayload().getIssuer());
    }

    @Test
    @DisplayName("Should throw IllegalStateException if App ID or Private Key is not configured")
    void testUnconfiguredServiceThrowsException() {
        GithubAppJwtService missingAppId = new GithubAppJwtService("", privateKeyPem);
        assertThrows(IllegalStateException.class, missingAppId::generateAppJwt);

        GithubAppJwtService missingKey = new GithubAppJwtService(APP_ID, (String) null);
        assertThrows(IllegalStateException.class, missingKey::generateAppJwt);
    }
}

