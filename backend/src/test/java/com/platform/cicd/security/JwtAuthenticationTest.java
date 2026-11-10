package com.platform.cicd.security;

import com.platform.cicd.user.User;
import com.platform.cicd.user.UserRepository;
import com.platform.cicd.user.UserRole;
import com.platform.cicd.user.UserStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.LockedException;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class JwtAuthenticationTest {

    private static final String TEST_SECRET = "my_jwt_super_secret_test_key_at_least_32_bytes_long!";
    private static final long EXPIRATION_MS = 3600000L; // 1 hour

    @Mock
    private UserRepository userRepository;

    private JwtService jwtService;
    private CustomUserDetailsService userDetailsService;
    private User activeUser;

    @BeforeEach
    void setUp() {
        jwtService = new JwtService(TEST_SECRET, EXPIRATION_MS);
        userDetailsService = new CustomUserDetailsService(userRepository);

        activeUser = User.builder()
                .id(1L)
                .publicId("usr-uuid-1234")
                .username("john_doe")
                .email("john@example.com")
                .role(UserRole.ROLE_USER)
                .status(UserStatus.ACTIVE)
                .build();
    }

    @Test
    @DisplayName("Should generate a valid JWT and correctly extract claims and user ID")
    void testGenerateAndValidateTokenSuccess() {
        CustomUserDetails userDetails = new CustomUserDetails(activeUser);
        String token = jwtService.generateToken(userDetails);

        assertNotNull(token);
        assertFalse(token.isBlank());

        Long extractedId = jwtService.extractUserId(token);
        assertEquals(1L, extractedId);

        String extractedUsername = jwtService.extractUsername(token);
        assertEquals("john_doe", extractedUsername);

        assertTrue(jwtService.isTokenValid(token, userDetails));
        assertFalse(jwtService.isTokenExpired(token));
    }

    @Test
    @DisplayName("Should detect expired JWT tokens")
    void testExpiredTokenValidationFails() {
        // Build token that expired 10 seconds ago
        JwtService shortLivedJwtService = new JwtService(TEST_SECRET, -10000L);
        CustomUserDetails userDetails = new CustomUserDetails(activeUser);
        String expiredToken = shortLivedJwtService.generateToken(userDetails);

        assertTrue(shortLivedJwtService.isTokenExpired(expiredToken));
        assertFalse(shortLivedJwtService.isTokenValid(expiredToken, userDetails));
    }

    @Test
    @DisplayName("Should reject token with invalid or tampered signature")
    void testTamperedSignatureTokenFails() {
        CustomUserDetails userDetails = new CustomUserDetails(activeUser);
        String validToken = jwtService.generateToken(userDetails);

        // Tamper with signature
        String tamperedToken = validToken.substring(0, validToken.length() - 5) + "ABCDE";

        assertFalse(jwtService.isTokenValid(tamperedToken, userDetails));

        // Different signing key service
        JwtService anotherKeyService = new JwtService("another_totally_different_32_byte_secret_key!", EXPIRATION_MS);
        assertFalse(anotherKeyService.isTokenValid(validToken, userDetails));
    }

    @Test
    @DisplayName("Should reject suspended users with LockedException and invalid token status")
    void testSuspendedUserRejected() {
        User suspendedUser = User.builder()
                .id(2L)
                .publicId("usr-uuid-suspended")
                .username("suspended_user")
                .email("suspended@example.com")
                .role(UserRole.ROLE_USER)
                .status(UserStatus.SUSPENDED)
                .build();

        CustomUserDetails suspendedDetails = new CustomUserDetails(suspendedUser);
        assertFalse(suspendedDetails.isAccountNonLocked());
        assertFalse(suspendedDetails.isEnabled());

        String token = jwtService.generateToken(suspendedDetails);
        assertFalse(jwtService.isTokenValid(token, suspendedDetails));

        when(userRepository.findById(2L)).thenReturn(Optional.of(suspendedUser));
        assertThrows(LockedException.class, () -> userDetailsService.loadUserById(2L));
    }

    @Test
    @DisplayName("Should reject deleted users with DisabledException and invalid token status")
    void testDeletedUserRejected() {
        User deletedUser = User.builder()
                .id(3L)
                .publicId("usr-uuid-deleted")
                .username("deleted_user")
                .email("deleted@example.com")
                .role(UserRole.ROLE_USER)
                .status(UserStatus.DELETED)
                .build();

        CustomUserDetails deletedDetails = new CustomUserDetails(deletedUser);
        assertFalse(deletedDetails.isEnabled());

        String token = jwtService.generateToken(deletedDetails);
        assertFalse(jwtService.isTokenValid(token, deletedDetails));

        when(userRepository.findById(3L)).thenReturn(Optional.of(deletedUser));
        assertThrows(DisabledException.class, () -> userDetailsService.loadUserById(3L));
    }

    @Test
    @DisplayName("Should handle malformed token strings gracefully")
    void testMalformedTokenHandledSafely() {
        CustomUserDetails userDetails = new CustomUserDetails(activeUser);
        assertFalse(jwtService.isTokenValid("not.a.valid.jwt", userDetails));
        assertFalse(jwtService.isTokenValid("", userDetails));
        assertFalse(jwtService.isTokenValid(null, userDetails));
    }

    @Test
    @DisplayName("Should reject secrets with less than 256 bits (32 bytes)")
    void testWeakSigningKeyRejected() {
        assertThrows(IllegalArgumentException.class, () -> new JwtService("short_key"));
    }

    @Test
    @DisplayName("Should confirm JwtAuthenticationFilter strictly ignores query parameter token and requires Authorization header")
    void testJwtFilterIgnoresQueryParamToken() throws Exception {
        JwtAuthenticationFilter filter = new JwtAuthenticationFilter(jwtService, userDetailsService);

        org.springframework.mock.web.MockHttpServletRequest request1 = new org.springframework.mock.web.MockHttpServletRequest();
        org.springframework.mock.web.MockHttpServletResponse response1 = new org.springframework.mock.web.MockHttpServletResponse();
        org.springframework.mock.web.MockFilterChain chain1 = new org.springframework.mock.web.MockFilterChain();

        CustomUserDetails userDetails = new CustomUserDetails(activeUser);
        String validToken = jwtService.generateToken(userDetails);

        // Put token only in query parameter, no Authorization header
        request1.setParameter("token", validToken);

        org.springframework.security.core.context.SecurityContextHolder.clearContext();
        filter.doFilter(request1, response1, chain1);

        // SecurityContext should remain unauthenticated
        assertNull(org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication());

        // Now provide header in a fresh request and filter chain
        org.springframework.mock.web.MockHttpServletRequest request2 = new org.springframework.mock.web.MockHttpServletRequest();
        org.springframework.mock.web.MockHttpServletResponse response2 = new org.springframework.mock.web.MockHttpServletResponse();
        org.springframework.mock.web.MockFilterChain chain2 = new org.springframework.mock.web.MockFilterChain();

        request2.addHeader("Authorization", "Bearer " + validToken);
        when(userRepository.findById(1L)).thenReturn(Optional.of(activeUser));

        filter.doFilter(request2, response2, chain2);
        assertNotNull(org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication());
        org.springframework.security.core.context.SecurityContextHolder.clearContext();
    }
}

