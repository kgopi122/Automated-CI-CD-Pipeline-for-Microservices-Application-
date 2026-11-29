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
import org.springframework.security.core.userdetails.UsernameNotFoundException;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class CustomUserDetailsServiceTest {

    @Mock
    private UserRepository userRepository;

    private CustomUserDetailsService userDetailsService;

    @BeforeEach
    void setUp() {
        userDetailsService = new CustomUserDetailsService(userRepository);
    }

    @Test
    @DisplayName("Should load user by username using persisted password_hash from database")
    void testLoadUserByUsernameWithDatabasePasswordHash() {
        User user = User.builder()
                .id(1L)
                .username("john_doe")
                .email("john@example.com")
                .passwordHash("$2a$10$persistentDbHash123")
                .role(UserRole.ROLE_USER)
                .status(UserStatus.ACTIVE)
                .build();

        when(userRepository.findByUsername("john_doe")).thenReturn(Optional.of(user));

        CustomUserDetails userDetails = userDetailsService.loadUserByUsername("john_doe");

        assertNotNull(userDetails);
        assertEquals("john_doe", userDetails.getUsername());
        assertEquals("$2a$10$persistentDbHash123", userDetails.getPassword());
        assertTrue(userDetails.isEnabled());
    }

    @Test
    @DisplayName("Should fall back to credentialStore if user.passwordHash is null in database")
    void testLoadUserByUsernameFallbackToCredentialStore() {
        User user = User.builder()
                .id(2L)
                .username("legacy_user")
                .email("legacy@example.com")
                .passwordHash(null)
                .role(UserRole.ROLE_USER)
                .status(UserStatus.ACTIVE)
                .build();

        userDetailsService.registerCredential(2L, "$2a$10$inMemoryFallbackHash");
        when(userRepository.findByUsername("legacy_user")).thenReturn(Optional.of(user));

        CustomUserDetails userDetails = userDetailsService.loadUserByUsername("legacy_user");

        assertNotNull(userDetails);
        assertEquals("$2a$10$inMemoryFallbackHash", userDetails.getPassword());
    }

    @Test
    @DisplayName("Should load user by email")
    void testLoadUserByEmail() {
        User user = User.builder()
                .id(3L)
                .username("email_user")
                .email("user@domain.com")
                .passwordHash("$2a$10$emailHash456")
                .role(UserRole.ROLE_USER)
                .status(UserStatus.ACTIVE)
                .build();

        when(userRepository.findByUsername("user@domain.com")).thenReturn(Optional.empty());
        when(userRepository.findByEmail("user@domain.com")).thenReturn(Optional.of(user));

        CustomUserDetails userDetails = userDetailsService.loadUserByUsername("user@domain.com");

        assertNotNull(userDetails);
        assertEquals("email_user", userDetails.getUsername());
        assertEquals("$2a$10$emailHash456", userDetails.getPassword());
    }

    @Test
    @DisplayName("Should throw UsernameNotFoundException when user is not found")
    void testLoadUserNotFoundThrowsException() {
        when(userRepository.findByUsername("unknown")).thenReturn(Optional.empty());
        when(userRepository.findByEmail("unknown")).thenReturn(Optional.empty());

        assertThrows(UsernameNotFoundException.class, () -> userDetailsService.loadUserByUsername("unknown"));
    }

    @Test
    @DisplayName("Should throw LockedException when user is suspended")
    void testSuspendedUserThrowsLockedException() {
        User user = User.builder()
                .id(4L)
                .username("suspended")
                .email("suspended@example.com")
                .passwordHash("$2a$10$someHash")
                .role(UserRole.ROLE_USER)
                .status(UserStatus.SUSPENDED)
                .build();

        when(userRepository.findByUsername("suspended")).thenReturn(Optional.of(user));

        assertThrows(LockedException.class, () -> userDetailsService.loadUserByUsername("suspended"));
    }

    @Test
    @DisplayName("Should throw DisabledException when user is deleted")
    void testDeletedUserThrowsDisabledException() {
        User user = User.builder()
                .id(5L)
                .username("deleted")
                .email("deleted@example.com")
                .passwordHash("$2a$10$someHash")
                .role(UserRole.ROLE_USER)
                .status(UserStatus.DELETED)
                .build();

        when(userRepository.findByUsername("deleted")).thenReturn(Optional.of(user));

        assertThrows(DisabledException.class, () -> userDetailsService.loadUserByUsername("deleted"));
    }

    @Test
    @DisplayName("Should persist passwordHash to user entity on registerCredential")
    void testRegisterCredentialPersistsToUser() {
        User user = User.builder()
                .id(6L)
                .username("cred_user")
                .email("cred@example.com")
                .role(UserRole.ROLE_USER)
                .status(UserStatus.ACTIVE)
                .build();

        when(userRepository.findById(6L)).thenReturn(Optional.of(user));

        userDetailsService.registerCredential(6L, "$2a$10$newlyRegisteredHash");

        assertEquals("$2a$10$newlyRegisteredHash", user.getPasswordHash());
        verify(userRepository).save(user);
    }
}
