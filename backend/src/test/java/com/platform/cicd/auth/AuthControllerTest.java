package com.platform.cicd.auth;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.cicd.common.GlobalExceptionHandler;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.security.CustomUserDetails;
import com.platform.cicd.user.User;
import com.platform.cicd.user.UserRole;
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
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class AuthControllerTest {

    private MockMvc mockMvc;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Mock
    private AuthService authService;

    @InjectMocks
    private AuthController authController;

    private CustomUserDetails mockPrincipal;

    @BeforeEach
    void setUp() {
        User user = User.builder()
                .id(1L)
                .publicId("pub-1")
                .username("john_doe")
                .email("john@example.com")
                .role(UserRole.ROLE_USER)
                .status(UserStatus.ACTIVE)
                .build();
        mockPrincipal = new CustomUserDetails(user);

        // Custom argument resolver to inject mockPrincipal for @AuthenticationPrincipal in standalone setup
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
                return mockPrincipal;
            }
        };

        mockMvc = MockMvcBuilders.standaloneSetup(authController)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(principalResolver)
                .build();
    }

    @Test
    @DisplayName("POST /api/auth/register should return 201 Created on valid input")
    void testRegisterValidInput() throws Exception {
        RegisterRequest request = RegisterRequest.builder()
                .username("alice_test")
                .email("alice@example.com")
                .password("SecurePassword123")
                .fullName("Alice Test")
                .build();

        AuthResponse authResponse = AuthResponse.builder()
                .token("jwt.alice.token")
                .tokenType("Bearer")
                .user(UserProfileResponse.builder()
                        .id(2L)
                        .username("alice_test")
                        .email("alice@example.com")
                        .role(UserRole.ROLE_USER)
                        .status(UserStatus.ACTIVE)
                        .build())
                .build();

        when(authService.register(any(RegisterRequest.class))).thenReturn(authResponse);

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.token").value("jwt.alice.token"))
                .andExpect(jsonPath("$.tokenType").value("Bearer"))
                .andExpect(jsonPath("$.user.username").value("alice_test"));
    }

    @Test
    @DisplayName("POST /api/auth/register should return 400 Bad Request on invalid inputs")
    void testRegisterInvalidInputValidationFailure() throws Exception {
        RegisterRequest invalidRequest = RegisterRequest.builder()
                .username("a") // too short
                .email("invalid-email-format") // invalid email
                .password("short") // too short
                .build();

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(invalidRequest)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.message").value("Validation failed"))
                .andExpect(jsonPath("$.validationErrors.username").exists())
                .andExpect(jsonPath("$.validationErrors.email").exists())
                .andExpect(jsonPath("$.validationErrors.password").exists());
    }

    @Test
    @DisplayName("POST /api/auth/register should return 409 Conflict on duplicate email or username")
    void testRegisterDuplicateReturnsConflict() throws Exception {
        RegisterRequest request = RegisterRequest.builder()
                .username("existing_user")
                .email("existing@example.com")
                .password("SecurePassword123")
                .build();

        when(authService.register(any(RegisterRequest.class)))
                .thenThrow(new ResourceConflictException("Email already in use: existing@example.com"));

        mockMvc.perform(post("/api/auth/register")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.message").value("Email already in use: existing@example.com"));
    }

    @Test
    @DisplayName("POST /api/auth/login should return 200 OK with token on valid credentials")
    void testLoginValidCredentials() throws Exception {
        LoginRequest request = LoginRequest.builder()
                .usernameOrEmail("john_doe")
                .password("Password123")
                .build();

        AuthResponse authResponse = AuthResponse.builder()
                .token("jwt.login.token")
                .tokenType("Bearer")
                .user(UserProfileResponse.builder()
                        .id(1L)
                        .username("john_doe")
                        .email("john@example.com")
                        .role(UserRole.ROLE_USER)
                        .status(UserStatus.ACTIVE)
                        .build())
                .build();

        when(authService.login(any(LoginRequest.class))).thenReturn(authResponse);

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.token").value("jwt.login.token"))
                .andExpect(jsonPath("$.user.username").value("john_doe"));
    }

    @Test
    @DisplayName("POST /api/auth/login should return 401 Unauthorized on invalid credentials")
    void testLoginInvalidCredentialsReturns401() throws Exception {
        LoginRequest request = LoginRequest.builder()
                .usernameOrEmail("john_doe")
                .password("WrongPassword")
                .build();

        when(authService.login(any(LoginRequest.class)))
                .thenThrow(new BadCredentialsException("Bad credentials"));

        mockMvc.perform(post("/api/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401))
                .andExpect(jsonPath("$.message").value("Invalid username/email or password"));
    }

    @Test
    @DisplayName("GET /api/auth/me should return 200 OK with current user profile")
    void testGetCurrentUser() throws Exception {
        UserProfileResponse profileResponse = UserProfileResponse.builder()
                .id(1L)
                .publicId("pub-1")
                .username("john_doe")
                .email("john@example.com")
                .role(UserRole.ROLE_USER)
                .status(UserStatus.ACTIVE)
                .build();

        when(authService.getCurrentUserProfile(any())).thenReturn(profileResponse);

        mockMvc.perform(get("/api/auth/me"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(1))
                .andExpect(jsonPath("$.username").value("john_doe"))
                .andExpect(jsonPath("$.email").value("john@example.com"));
    }
}

