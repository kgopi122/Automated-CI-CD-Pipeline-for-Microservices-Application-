package com.platform.cicd.auth;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.*;

class GithubOAuthStateServiceTest {

    private GithubOAuthStateService stateService;

    @BeforeEach
    void setUp() {
        stateService = new GithubOAuthStateService(Duration.ofMinutes(10));
    }

    @Test
    @DisplayName("Should generate a secure non-blank state bound to user ID")
    void testGenerateStateSuccess() {
        String state = stateService.generateState(100L);

        assertNotNull(state);
        assertFalse(state.isBlank());
        assertTrue(state.length() >= 32);
        assertEquals(1, stateService.getActiveStateCount());
    }

    @Test
    @DisplayName("Should validate and consume valid state successfully")
    void testValidateAndConsumeStateSuccess() {
        String state = stateService.generateState(100L);

        Long boundUserId = stateService.validateAndConsumeState(state, 100L);

        assertEquals(100L, boundUserId);
        assertEquals(0, stateService.getActiveStateCount());
    }

    @Test
    @DisplayName("Should prevent replay attacks by rejecting already consumed state")
    void testReplayedStateRejected() {
        String state = stateService.generateState(100L);

        // First consumption succeeds
        stateService.validateAndConsumeState(state, 100L);

        // Second consumption (replay) must fail
        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> stateService.validateAndConsumeState(state, 100L)
        );
        assertTrue(ex.getMessage().contains("Invalid or already used"));
    }

    @Test
    @DisplayName("Should reject state if current user ID does not match bound user ID")
    void testUserMismatchRejected() {
        String state = stateService.generateState(100L);

        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> stateService.validateAndConsumeState(state, 999L)
        );
        assertTrue(ex.getMessage().contains("initiated by a different user"));
    }

    @Test
    @DisplayName("Should reject expired state")
    void testExpiredStateRejected() {
        // Create service with negative TTL (already expired)
        GithubOAuthStateService shortLivedService = new GithubOAuthStateService(Duration.ofMillis(-100));
        String state = shortLivedService.generateState(100L);

        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> shortLivedService.validateAndConsumeState(state, 100L)
        );
        assertTrue(ex.getMessage().contains("expired"));
    }

    @Test
    @DisplayName("Should reject missing or empty state parameter")
    void testMissingStateRejected() {
        assertThrows(
                IllegalArgumentException.class,
                () -> stateService.validateAndConsumeState(null, 100L)
        );
        assertThrows(
                IllegalArgumentException.class,
                () -> stateService.validateAndConsumeState("", 100L)
        );
    }
}

