package com.platform.cicd.auth;

import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.security.EncryptionService;
import com.platform.cicd.user.User;
import com.platform.cicd.user.UserRepository;
import com.platform.cicd.user.UserRole;
import com.platform.cicd.user.UserService;
import com.platform.cicd.user.UserStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.client.RestTemplate;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class GithubOAuthServiceTest {

    @Mock
    private GithubOAuthStateService stateService;

    @Mock
    private GithubAccountService githubAccountService;

    @Mock
    private UserService userService;

    @Mock
    private RestTemplate restTemplate;

    private GithubOAuthService githubOAuthService;

    private static final String CLIENT_ID = "test-client-id";
    private static final String CLIENT_SECRET = "test-client-secret";
    private static final String REDIRECT_URI = "http://localhost:8080/api/auth/github/callback";
    private static final String SCOPE = "read:user,user:email";
    private static final String API_URL = "https://api.github.com";
    private static final String OAUTH_URL = "https://github.com/login/oauth";

    @BeforeEach
    void setUp() {
        githubOAuthService = new GithubOAuthService(
                stateService,
                githubAccountService,
                userService,
                CLIENT_ID,
                CLIENT_SECRET,
                REDIRECT_URI,
                SCOPE,
                API_URL,
                OAUTH_URL,
                restTemplate
        );
    }

    @Test
    @DisplayName("Should generate valid authorization URL containing client ID, redirect URI, scope, and state")
    void testInitiateAuthorizationSuccess() {
        User user = User.builder().id(10L).username("testuser").status(UserStatus.ACTIVE).build();
        when(userService.getUserById(10L)).thenReturn(user);
        when(stateService.generateState(10L)).thenReturn("random-cryptographic-state-12345");

        GithubConnectResponse response = githubOAuthService.initiateAuthorization(10L);

        assertNotNull(response);
        assertEquals("random-cryptographic-state-12345", response.getState());
        assertTrue(response.getAuthorizationUrl().contains("client_id=" + CLIENT_ID));
        assertTrue(response.getAuthorizationUrl().contains("redirect_uri="));
        assertTrue(response.getAuthorizationUrl().contains("state=random-cryptographic-state-12345"));
        assertTrue(response.getAuthorizationUrl().contains("scope=read:user,user:email"));
    }

    @Test
    @DisplayName("Should exchange code, fetch profile, link account, and return sanitized response on valid callback")
    void testHandleCallbackSuccess() {
        String code = "valid-oauth-code";
        String state = "valid-state";
        Long userId = 5L;

        when(stateService.validateAndConsumeState(state, userId)).thenReturn(userId);

        // Mock token exchange
        GithubOAuthService.GithubTokenResponse tokenResponse = new GithubOAuthService.GithubTokenResponse();
        tokenResponse.setAccessToken("gho_raw_secret_token_value");
        tokenResponse.setTokenType("bearer");
        tokenResponse.setScope("read:user,user:email");
        when(restTemplate.postForEntity(eq(OAUTH_URL + "/access_token"), any(HttpEntity.class), eq(GithubOAuthService.GithubTokenResponse.class)))
                .thenReturn(new ResponseEntity<>(tokenResponse, HttpStatus.OK));

        // Mock user profile fetch
        GithubOAuthService.GithubUserResponse userResponse = new GithubOAuthService.GithubUserResponse();
        userResponse.setId(998877L);
        userResponse.setLogin("octocat_user");
        userResponse.setAvatarUrl("https://github.com/images/avatar.png");
        userResponse.setEmail("octocat@example.com");
        when(restTemplate.exchange(eq(API_URL + "/user"), eq(HttpMethod.GET), any(HttpEntity.class), eq(GithubOAuthService.GithubUserResponse.class)))
                .thenReturn(new ResponseEntity<>(userResponse, HttpStatus.OK));

        // Mock connected account persistence
        User user = User.builder().id(userId).username("platform_user").status(UserStatus.ACTIVE).build();
        when(userService.getUserById(userId)).thenReturn(user);

        ConnectedGithubAccount savedAccount = ConnectedGithubAccount.builder()
                .id(1L)
                .user(user)
                .githubUserId("998877")
                .githubUsername("octocat_user")
                .tokenScope("read:user,user:email")
                .build();
        when(githubAccountService.connectAccount(eq(userId), eq("998877"), eq("octocat_user"), eq("gho_raw_secret_token_value"), isNull(), any(), any()))
                .thenReturn(savedAccount);

        ConnectedGithubAccountResponse result = githubOAuthService.handleCallback(code, state, null, null, userId);

        assertNotNull(result);
        assertEquals("998877", result.getGithubUserId());
        assertEquals("octocat_user", result.getGithubUsername());
        assertEquals("https://github.com/images/avatar.png", result.getAvatarUrl());
        assertEquals("octocat@example.com", result.getEmail());

        verify(githubAccountService).connectAccount(eq(userId), eq("998877"), eq("octocat_user"), eq("gho_raw_secret_token_value"), isNull(), any(), any());
    }

    @Test
    @DisplayName("Should reject callback when user denies authorization on GitHub")
    void testHandleCallbackDeniedAuthorization() {
        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> githubOAuthService.handleCallback(null, "state123", "access_denied", "The user has denied authorization", 1L)
        );

        assertTrue(ex.getMessage().contains("denied"));
        verifyNoInteractions(restTemplate);
        verifyNoInteractions(githubAccountService);
    }

    @Test
    @DisplayName("Should reject callback when OAuth state is invalid or replayed")
    void testHandleCallbackInvalidOrReplayedState() {
        when(stateService.validateAndConsumeState("replayed-state", 1L))
                .thenThrow(new IllegalArgumentException("Invalid or already used OAuth state"));

        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> githubOAuthService.handleCallback("valid-code", "replayed-state", null, null, 1L)
        );

        assertTrue(ex.getMessage().contains("Invalid or already used"));
        verifyNoInteractions(restTemplate);
        verifyNoInteractions(githubAccountService);
    }

    @Test
    @DisplayName("Should reject callback and propagate conflict when GitHub account is already linked to another platform user")
    void testHandleCallbackDuplicateGitHubAccount() {
        String code = "valid-code";
        String state = "valid-state";
        Long userId = 5L;

        when(stateService.validateAndConsumeState(state, userId)).thenReturn(userId);

        GithubOAuthService.GithubTokenResponse tokenResponse = new GithubOAuthService.GithubTokenResponse();
        tokenResponse.setAccessToken("gho_token_123");
        when(restTemplate.postForEntity(anyString(), any(HttpEntity.class), eq(GithubOAuthService.GithubTokenResponse.class)))
                .thenReturn(new ResponseEntity<>(tokenResponse, HttpStatus.OK));

        GithubOAuthService.GithubUserResponse userResponse = new GithubOAuthService.GithubUserResponse();
        userResponse.setId(12345L);
        userResponse.setLogin("existing_github_user");
        when(restTemplate.exchange(eq(API_URL + "/user"), eq(HttpMethod.GET), any(HttpEntity.class), eq(GithubOAuthService.GithubUserResponse.class)))
                .thenReturn(new ResponseEntity<>(userResponse, HttpStatus.OK));

        when(githubAccountService.connectAccount(any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new ResourceConflictException("GitHub account is already linked to another platform user"));

        assertThrows(
                ResourceConflictException.class,
                () -> githubOAuthService.handleCallback(code, state, null, null, userId)
        );
    }

    @Test
    @DisplayName("Should verify that access token is encrypted before persistence in GithubAccountService")
    void testTokenEncryptionIntegration() {
        // Test with real GithubAccountService and EncryptionService to verify encryption occurs
        EncryptionService encryptionService = new EncryptionService("0123456789abcdef0123456789abcdef", 1);
        ConnectedGithubAccountRepository repository = mock(ConnectedGithubAccountRepository.class);
        UserRepository userRepo = mock(UserRepository.class);

        GithubAccountService realAccountService = new GithubAccountService(repository, userRepo, encryptionService);

        User user = User.builder().id(1L).username("testuser").status(UserStatus.ACTIVE).build();
        when(userRepo.findById(1L)).thenReturn(Optional.of(user));
        when(repository.findByGithubUserId("99999")).thenReturn(Optional.empty());
        when(repository.findByUserId(1L)).thenReturn(Optional.empty());

        ArgumentCaptor<ConnectedGithubAccount> captor = ArgumentCaptor.forClass(ConnectedGithubAccount.class);
        when(repository.save(captor.capture())).thenAnswer(invocation -> invocation.getArgument(0));

        String rawToken = "gho_super_secret_github_access_token";
        ConnectedGithubAccount sanitizedResult = realAccountService.connectAccount(
                1L, "99999", "octocat", rawToken, null, null, "read:user"
        );

        ConnectedGithubAccount persistedAccount = captor.getValue();
        assertNotNull(persistedAccount.getAccessTokenEncrypted());
        assertNotEquals(rawToken, persistedAccount.getAccessTokenEncrypted());
        assertTrue(persistedAccount.getAccessTokenEncrypted().startsWith("v1:"));

        // Verify it can be decrypted back to the original token
        assertEquals(rawToken, encryptionService.decrypt(persistedAccount.getAccessTokenEncrypted()));

        // Sanitized result must never have the encrypted token
        assertNull(sanitizedResult.getAccessTokenEncrypted());
    }

    @Test
    @DisplayName("Should throw IllegalArgumentException when authorization code is missing")
    void testMissingAuthorizationCodeThrowsException() {
        when(stateService.validateAndConsumeState("valid-state", 1L)).thenReturn(1L);

        assertThrows(
                IllegalArgumentException.class,
                () -> githubOAuthService.handleCallback(null, "valid-state", null, null, 1L)
        );
    }
}

