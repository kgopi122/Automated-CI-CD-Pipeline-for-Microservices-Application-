package com.platform.cicd.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.cicd.common.GlobalExceptionHandler;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.security.CustomUserDetails;
import com.platform.cicd.user.User;
import com.platform.cicd.user.UserRole;
import com.platform.cicd.user.UserService;
import com.platform.cicd.user.UserStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

import java.time.Instant;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class GithubOAuthControllerTest {

    private MockMvc mockMvc;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Mock
    private GithubOAuthService githubOAuthService;

    @Mock
    private GithubAccountService githubAccountService;

    @Mock
    private UserService userService;

    @InjectMocks
    private GithubOAuthController githubOAuthController;

    private CustomUserDetails mockPrincipal;
    private boolean injectPrincipal = true;

    @BeforeEach
    void setUp() {
        injectPrincipal = true;
        User user = User.builder()
                .id(1L)
                .publicId("usr-uuid-1")
                .username("john_doe")
                .email("john@example.com")
                .role(UserRole.ROLE_USER)
                .status(UserStatus.ACTIVE)
                .build();
        mockPrincipal = new CustomUserDetails(user);

        HandlerMethodArgumentResolver principalResolver = new HandlerMethodArgumentResolver() {
            @Override
            public boolean supportsParameter(MethodParameter parameter) {
                return parameter.hasParameterAnnotation(AuthenticationPrincipal.class);
            }

            @Override
            public Object resolveArgument(MethodParameter parameter,
                                          ModelAndViewContainer mavContainer,
                                          NativeWebRequest webRequest,
                                          WebDataBinderFactory binderFactory) {
                return injectPrincipal ? mockPrincipal : null;
            }
        };

        mockMvc = MockMvcBuilders.standaloneSetup(githubOAuthController)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(principalResolver)
                .build();
    }

    @Test
    @DisplayName("GET /api/auth/github/connect should return 200 with authorization URL when authenticated")
    void testConnectInitiationAuthenticated() throws Exception {
        GithubConnectResponse connectResponse = GithubConnectResponse.builder()
                .authorizationUrl("https://github.com/login/oauth/authorize?client_id=123&state=xyz")
                .state("xyz")
                .build();

        when(githubOAuthService.initiateAuthorization(1L)).thenReturn(connectResponse);

        mockMvc.perform(get("/api/auth/github/connect"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.authorizationUrl").value("https://github.com/login/oauth/authorize?client_id=123&state=xyz"))
                .andExpect(jsonPath("$.state").value("xyz"));
    }

    @Test
    @DisplayName("GET /api/auth/github/connect should return 401 when unauthenticated")
    void testConnectInitiationUnauthenticated() throws Exception {
        injectPrincipal = false;

        mockMvc.perform(get("/api/auth/github/connect"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    @DisplayName("GET /api/auth/github/callback should return 200 with connected account details on valid code")
    void testGetCallbackSuccess() throws Exception {
        ConnectedGithubAccountResponse accountResponse = ConnectedGithubAccountResponse.builder()
                .id(10L)
                .userId(1L)
                .githubUserId("12345")
                .githubUsername("octocat")
                .avatarUrl("https://avatars.github.com/u/12345")
                .email("octo@github.com")
                .tokenScope("read:user,user:email")
                .linkedAt(Instant.now())
                .build();

        when(githubOAuthService.handleCallback(eq("test-code"), eq("test-state"), isNull(), isNull(), eq(1L)))
                .thenReturn(accountResponse);

        mockMvc.perform(get("/api/auth/github/callback")
                        .param("code", "test-code")
                        .param("state", "test-state"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.githubUserId").value("12345"))
                .andExpect(jsonPath("$.githubUsername").value("octocat"))
                .andExpect(jsonPath("$.email").value("octo@github.com"));
    }

    @Test
    @DisplayName("POST /api/auth/github/callback should return 200 on valid JSON payload")
    void testPostCallbackSuccess() throws Exception {
        GithubCallbackRequest request = GithubCallbackRequest.builder()
                .code("test-code")
                .state("test-state")
                .build();

        ConnectedGithubAccountResponse accountResponse = ConnectedGithubAccountResponse.builder()
                .id(10L)
                .userId(1L)
                .githubUserId("12345")
                .githubUsername("octocat")
                .build();

        when(githubOAuthService.handleCallback(eq("test-code"), eq("test-state"), isNull(), isNull(), eq(1L)))
                .thenReturn(accountResponse);

        mockMvc.perform(post("/api/auth/github/callback")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.githubUserId").value("12345"))
                .andExpect(jsonPath("$.githubUsername").value("octocat"));
    }

    @Test
    @DisplayName("GET /api/auth/github/callback should return 400 when user denies authorization")
    void testCallbackDeniedReturns400() throws Exception {
        when(githubOAuthService.handleCallback(isNull(), eq("test-state"), eq("access_denied"), any(), eq(1L)))
                .thenThrow(new IllegalArgumentException("GitHub authorization denied: The user has denied authorization"));

        mockMvc.perform(get("/api/auth/github/callback")
                        .param("state", "test-state")
                        .param("error", "access_denied")
                        .param("error_description", "The user has denied authorization"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").value("GitHub authorization denied: The user has denied authorization"));
    }

    @Test
    @DisplayName("GET /api/auth/github/callback should return 409 when GitHub account is already linked to another user")
    void testCallbackDuplicateAccountReturns409() throws Exception {
        when(githubOAuthService.handleCallback(eq("test-code"), eq("test-state"), isNull(), isNull(), eq(1L)))
                .thenThrow(new ResourceConflictException("GitHub account is already linked to another platform user"));

        mockMvc.perform(get("/api/auth/github/callback")
                        .param("code", "test-code")
                        .param("state", "test-state"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.message").value("GitHub account is already linked to another platform user"));
    }

    @Test
    @DisplayName("GET /api/auth/github/status should return 200 with connected account details")
    void testGetStatus() throws Exception {
        User user = User.builder().id(1L).email("john@example.com").avatarUrl("http://avatar.png").build();
        ConnectedGithubAccount account = ConnectedGithubAccount.builder()
                .id(2L)
                .user(user)
                .githubUserId("999")
                .githubUsername("gh_john")
                .tokenScope("read:user")
                .build();

        when(githubAccountService.getAccount(1L)).thenReturn(account);
        when(userService.getUserById(1L)).thenReturn(user);

        mockMvc.perform(get("/api/auth/github/status"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.githubUserId").value("999"))
                .andExpect(jsonPath("$.githubUsername").value("gh_john"));
    }

    @Test
    @DisplayName("DELETE /api/auth/github/disconnect should return 204 No Content")
    void testDisconnectAccount() throws Exception {
        mockMvc.perform(delete("/api/auth/github/disconnect"))
                .andExpect(status().isNoContent());

        verify(githubAccountService).disconnectAccount(1L);
    }
}

