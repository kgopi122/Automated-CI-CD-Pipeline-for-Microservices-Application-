package com.platform.cicd.auth;

import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

@Service
public class GithubOAuthStateService {

    private static final Duration DEFAULT_STATE_TTL = Duration.ofMinutes(10);
    private static final int STATE_BYTE_LENGTH = 32; // 256 bits of cryptographic entropy

    private final SecureRandom secureRandom = new SecureRandom();
    private final Duration stateTtl;
    private final Map<String, OAuthStateMetadata> stateStore = new ConcurrentHashMap<>();

    public record OAuthStateMetadata(Long userId, Instant expiresAt) {}

    public GithubOAuthStateService() {
        this(DEFAULT_STATE_TTL);
    }

    public GithubOAuthStateService(Duration stateTtl) {
        this.stateTtl = stateTtl != null ? stateTtl : DEFAULT_STATE_TTL;
    }

    public String generateState(Long userId) {
        if (userId == null) {
            throw new IllegalArgumentException("User ID must not be null when generating OAuth state");
        }

        cleanupExpiredStates();

        byte[] randomBytes = new byte[STATE_BYTE_LENGTH];
        secureRandom.nextBytes(randomBytes);
        String state = Base64.getUrlEncoder().withoutPadding().encodeToString(randomBytes);

        Instant expiresAt = Instant.now().plus(stateTtl);
        stateStore.put(state, new OAuthStateMetadata(userId, expiresAt));

        return state;
    }

    public Long validateAndConsumeState(String state, Long currentUserId) {
        if (state == null || state.isBlank()) {
            throw new IllegalArgumentException("OAuth state parameter is missing or empty");
        }

        // Single-use: atomic remove prevents replay attacks
        OAuthStateMetadata metadata = stateStore.remove(state);
        if (metadata == null) {
            throw new IllegalArgumentException("Invalid or already used OAuth state");
        }

        if (Instant.now().isAfter(metadata.expiresAt())) {
            throw new IllegalArgumentException("OAuth state has expired");
        }

        if (currentUserId != null && !metadata.userId().equals(currentUserId)) {
            throw new IllegalArgumentException("OAuth state was initiated by a different user");
        }

        return metadata.userId();
    }

    public int getActiveStateCount() {
        return stateStore.size();
    }

    public void clearAllStates() {
        stateStore.clear();
    }

    private void cleanupExpiredStates() {
        Instant now = Instant.now();
        stateStore.entrySet().removeIf(entry -> now.isAfter(entry.getValue().expiresAt()));
    }
}

