package com.platform.cicd.auth;

import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.security.CustomUserDetails;
import com.platform.cicd.security.CustomUserDetailsService;
import com.platform.cicd.security.JwtService;
import com.platform.cicd.user.User;
import com.platform.cicd.user.UserRepository;
import com.platform.cicd.user.UserRole;
import com.platform.cicd.user.UserStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.AuthenticationManager;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.authentication.DisabledException;
import org.springframework.security.authentication.LockedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AuthServiceTest {

    @Mock
    private UserRepository userRepository;

    @Mock
    private PasswordEncoder passwordEncoder;

    @Mock
    private AuthenticationManager authenticationManager;

    @Mock
    private JwtService jwtService;

    @Mock
    private CustomUserDetailsService userDetailsService;

    private AuthService authService;

    @BeforeEach
    void setUp() {
        authService = new AuthService(
                userRepository,
                passwordEncoder,
                authenticationManager,
                jwtService,
                userDetailsService
        );
    }

    @Test
    @DisplayName("Should register new user with ROLE_USER, ACTIVE status, and hashed password")
    void testRegisterSuccess() {
        RegisterRequest request = RegisterRequest.builder()
                .username("new_user")
                .email("new@example.com")
                .password("StrongPass123!")
                .fullName("New User")
                .build();

        when(userRepository.existsByEmail("new@example.com")).thenReturn(false);
        when(userRepository.existsByUsername("new_user")).thenReturn(false);
        when(passwordEncoder.encode("StrongPass123!")).thenReturn("$2a$10$hashedPasswordValue");

        User savedUser = User.builder()
                .id(10L)
                .publicId("usr-pub-10")
                .username("new_user")
                .email("new@example.com")
                .fullName("New User")
                .role(UserRole.ROLE_USER)
                .status(UserStatus.ACTIVE)
                .build();

        when(userRepository.save(any(User.class))).thenReturn(savedUser);
        when(jwtService.generateToken(any(CustomUserDetails.class))).thenReturn("jwt.token.mock");

        AuthResponse response = authService.register(request);

        assertNotNull(response);
        assertEquals("jwt.token.mock", response.getToken());
        assertEquals("Bearer", response.getTokenType());
        assertEquals(10L, response.getUser().getId());
        assertEquals("new_user", response.getUser().getUsername());
        assertEquals("new@example.com", response.getUser().getEmail());
        assertEquals(UserRole.ROLE_USER, response.getUser().getRole());
        assertEquals(UserStatus.ACTIVE, response.getUser().getStatus());

        ArgumentCaptor<User> captor = ArgumentCaptor.forClass(User.class);
        verify(userRepository).save(captor.capture());
        User persistedUser = captor.getValue();
        assertEquals(UserRole.ROLE_USER, persistedUser.getRole());
        assertEquals(UserStatus.ACTIVE, persistedUser.getStatus());
        assertEquals("$2a$10$hashedPasswordValue", persistedUser.getPasswordHash());
        verify(userDetailsService).registerCredential(eq(10L), eq("$2a$10$hashedPasswordValue"));
    }

    @Test
    @DisplayName("Should reject registration when email already exists")
    void testRegisterDuplicateEmailThrowsConflict() {
        RegisterRequest request = RegisterRequest.builder()
                .username("unique_user")
                .email("existing@example.com")
                .password("Password123!")
                .build();

        when(userRepository.existsByEmail("existing@example.com")).thenReturn(true);

        assertThrows(ResourceConflictException.class, () -> authService.register(request));
        verify(userRepository, never()).save(any());
        verify(userDetailsService, never()).registerCredential(any(), any());
    }

    @Test
    @DisplayName("Should reject registration when username already exists")
    void testRegisterDuplicateUsernameThrowsConflict() {
        RegisterRequest request = RegisterRequest.builder()
                .username("existing_user")
                .email("unique@example.com")
                .password("Password123!")
                .build();

        when(userRepository.existsByEmail("unique@example.com")).thenReturn(false);
        when(userRepository.existsByUsername("existing_user")).thenReturn(true);

        assertThrows(ResourceConflictException.class, () -> authService.register(request));
        verify(userRepository, never()).save(any());
    }

    @Test
    @DisplayName("Should authenticate and return JWT token on successful login")
    void testLoginSuccess() {
        LoginRequest request = LoginRequest.builder()
                .usernameOrEmail("user1")
                .password("Secret123!")
                .build();

        User user = User.builder()
                .id(1L)
                .publicId("usr-pub-1")
                .username("user1")
                .email("user1@example.com")
                .role(UserRole.ROLE_USER)
                .status(UserStatus.ACTIVE)
                .build();

        CustomUserDetails userDetails = new CustomUserDetails(user, "$2a$10$hashedPassword");
        Authentication authentication = mock(Authentication.class);
        when(authentication.getPrincipal()).thenReturn(userDetails);

        when(authenticationManager.authenticate(any(UsernamePasswordAuthenticationToken.class))).thenReturn(authentication);
        when(userRepository.findById(1L)).thenReturn(Optional.of(user));
        when(jwtService.generateToken(userDetails)).thenReturn("jwt.login.token");

        AuthResponse response = authService.login(request);

        assertNotNull(response);
        assertEquals("jwt.login.token", response.getToken());
        assertEquals("Bearer", response.getTokenType());
        assertEquals("user1", response.getUser().getUsername());
    }

    @Test
    @DisplayName("Should propagate BadCredentialsException when credentials fail authentication")
    void testLoginBadCredentialsThrowsException() {
        LoginRequest request = LoginRequest.builder()
                .usernameOrEmail("user1")
                .password("WrongPassword")
                .build();

        when(authenticationManager.authenticate(any(UsernamePasswordAuthenticationToken.class)))
                .thenThrow(new BadCredentialsException("Bad credentials"));

        assertThrows(BadCredentialsException.class, () -> authService.login(request));
        verify(jwtService, never()).generateToken(any(CustomUserDetails.class));
    }

    @Test
    @DisplayName("Should reject login for suspended accounts")
    void testLoginSuspendedAccountThrowsLockedException() {
        LoginRequest request = LoginRequest.builder()
                .usernameOrEmail("suspended_user")
                .password("Secret123!")
                .build();

        User user = User.builder()
                .id(2L)
                .username("suspended_user")
                .email("suspended@example.com")
                .status(UserStatus.SUSPENDED)
                .build();

        CustomUserDetails userDetails = new CustomUserDetails(user, "hash");
        Authentication authentication = mock(Authentication.class);
        when(authentication.getPrincipal()).thenReturn(userDetails);
        when(authenticationManager.authenticate(any(UsernamePasswordAuthenticationToken.class))).thenReturn(authentication);

        assertThrows(LockedException.class, () -> authService.login(request));
    }

    @Test
    @DisplayName("Should reject login for deleted accounts")
    void testLoginDeletedAccountThrowsDisabledException() {
        LoginRequest request = LoginRequest.builder()
                .usernameOrEmail("deleted_user")
                .password("Secret123!")
                .build();

        User user = User.builder()
                .id(3L)
                .username("deleted_user")
                .email("deleted@example.com")
                .status(UserStatus.DELETED)
                .build();

        CustomUserDetails userDetails = new CustomUserDetails(user, "hash");
        Authentication authentication = mock(Authentication.class);
        when(authentication.getPrincipal()).thenReturn(userDetails);
        when(authenticationManager.authenticate(any(UsernamePasswordAuthenticationToken.class))).thenReturn(authentication);

        assertThrows(DisabledException.class, () -> authService.login(request));
    }

    @Test
    @DisplayName("Should retrieve sanitized user profile using authenticated principal")
    void testGetCurrentUserProfileSuccess() {
        User user = User.builder()
                .id(5L)
                .publicId("usr-pub-5")
                .username("profile_user")
                .email("profile@example.com")
                .fullName("Profile User")
                .role(UserRole.ROLE_USER)
                .status(UserStatus.ACTIVE)
                .build();

        CustomUserDetails principal = new CustomUserDetails(user);

        when(userRepository.findById(5L)).thenReturn(Optional.of(user));

        UserProfileResponse response = authService.getCurrentUserProfile(principal);

        assertNotNull(response);
        assertEquals(5L, response.getId());
        assertEquals("usr-pub-5", response.getPublicId());
        assertEquals("profile_user", response.getUsername());
        assertEquals("profile@example.com", response.getEmail());
        assertEquals("Profile User", response.getFullName());
    }

    @Test
    @DisplayName("Should reject profile retrieval when principal is unauthenticated")
    void testGetCurrentUserProfileUnauthenticatedThrowsBadCredentials() {
        assertThrows(BadCredentialsException.class, () -> authService.getCurrentUserProfile(null));
    }
}
