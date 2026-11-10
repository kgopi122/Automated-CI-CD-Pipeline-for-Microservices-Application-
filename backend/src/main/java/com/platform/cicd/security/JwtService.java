package com.platform.cicd.security;

import com.platform.cicd.user.User;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.ExpiredJwtException;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import jakarta.annotation.PostConstruct;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Function;

@Service
public class JwtService {

    private final String secretKeyString;
    private final long expirationMs;
    private SecretKey signingKey;

    @Autowired
    public JwtService(@Value("${app.jwt.secret:${JWT_SECRET:}}") String secretKeyString,
                      @Value("${app.jwt.expiration-ms:${JWT_EXPIRATION_MS:86400000}}") long expirationMs) {
        this.secretKeyString = secretKeyString;
        this.expirationMs = expirationMs;
        if (secretKeyString != null && !secretKeyString.isBlank()) {
            initSigningKey(secretKeyString);
        }
    }

    public JwtService(String secretKeyString) {
        this(secretKeyString, 86400000L);
    }

    @PostConstruct
    public void validate() {
        if (signingKey == null) {
            if (secretKeyString == null || secretKeyString.isBlank()) {
                throw new IllegalStateException("JWT signing secret key is not configured");
            }
            initSigningKey(secretKeyString);
        }
    }

    private void initSigningKey(String secret) {
        byte[] keyBytes = secret.getBytes(StandardCharsets.UTF_8);
        if (keyBytes.length < 32) {
            throw new IllegalArgumentException("JWT signing secret key must be at least 32 bytes (256 bits), got " + keyBytes.length);
        }
        this.signingKey = Keys.hmacShaKeyFor(keyBytes);
    }

    public String generateToken(CustomUserDetails userDetails) {
        Map<String, Object> extraClaims = new HashMap<>();
        extraClaims.put("publicId", userDetails.getPublicId());
        extraClaims.put("username", userDetails.getUsername());
        extraClaims.put("email", userDetails.getEmail());
        if (userDetails.getRole() != null) {
            extraClaims.put("role", userDetails.getRole().name());
        }
        return buildToken(extraClaims, String.valueOf(userDetails.getId()), expirationMs);
    }

    public String generateToken(User user) {
        return generateToken(new CustomUserDetails(user));
    }

    public String buildToken(Map<String, Object> extraClaims, String subject, long expirationTimeMs) {
        Instant now = Instant.now();
        return Jwts.builder()
                .claims(extraClaims)
                .subject(subject)
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusMillis(expirationTimeMs)))
                .signWith(signingKey, Jwts.SIG.HS256)
                .compact();
    }

    public Long extractUserId(String token) {
        String subject = extractClaim(token, Claims::getSubject);
        return Long.parseLong(subject);
    }

    public String extractUsername(String token) {
        return extractClaim(token, claims -> claims.get("username", String.class));
    }

    public <T> T extractClaim(String token, Function<Claims, T> claimsResolver) {
        final Claims claims = extractAllClaims(token);
        return claimsResolver.apply(claims);
    }

    public Claims extractAllClaims(String token) {
        return Jwts.parser()
                .verifyWith(signingKey)
                .build()
                .parseSignedClaims(token)
                .getPayload();
    }

    public boolean isTokenValid(String token, UserDetails userDetails) {
        try {
            if (isTokenExpired(token)) {
                return false;
            }
            Long userId = extractUserId(token);
            if (userDetails instanceof CustomUserDetails customUser) {
                boolean matchesUser = customUser.getId().equals(userId);
                return matchesUser && userDetails.isAccountNonLocked() && userDetails.isEnabled();
            }
            return false;
        } catch (JwtException | IllegalArgumentException e) {
            return false;
        }
    }

    public boolean isTokenExpired(String token) {
        try {
            Date expiration = extractClaim(token, Claims::getExpiration);
            return expiration.before(new Date());
        } catch (ExpiredJwtException e) {
            return true;
        } catch (JwtException | IllegalArgumentException e) {
            return true;
        }
    }
}

