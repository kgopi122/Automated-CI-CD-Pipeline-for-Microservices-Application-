package com.platform.cicd.github;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.cicd.common.GlobalExceptionHandler;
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
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

import java.util.List;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class GithubAppControllerTest {

    private MockMvc mockMvc;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Mock
    private GithubAppService githubAppService;

    @InjectMocks
    private GithubAppController githubAppController;

    private CustomUserDetails mockPrincipal;
    private boolean injectPrincipal = true;

    @BeforeEach
    void setUp() {
        injectPrincipal = true;
        User user = User.builder()
                .id(1L)
                .publicId("usr-pub-1")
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

        mockMvc = MockMvcBuilders.standaloneSetup(githubAppController)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(principalResolver)
                .build();
    }

    @Test
    @DisplayName("GET /api/github/app/info should return 200 with public App information")
    void testGetAppInfo() throws Exception {
        GithubAppInfoDto appInfo = GithubAppInfoDto.builder()
                .appId("1000")
                .appName("my-cicd-app")
                .clientId("client-123")
                .installationUrl("https://github.com/apps/my-cicd-app/installations/new")
                .build();

        when(githubAppService.getAppInfo()).thenReturn(appInfo);

        mockMvc.perform(get("/api/github/app/info"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.appId").value("1000"))
                .andExpect(jsonPath("$.appName").value("my-cicd-app"))
                .andExpect(jsonPath("$.clientId").value("client-123"))
                .andExpect(jsonPath("$.installationUrl").value("https://github.com/apps/my-cicd-app/installations/new"));
    }

    @Test
    @DisplayName("GET /api/github/app/installations should return 200 with user's installations")
    void testGetUserInstallationsAuthenticated() throws Exception {
        GithubAppInstallationDto inst = GithubAppInstallationDto.builder()
                .id(555L)
                .account(GithubAppInstallationDto.AccountDto.builder().id(123L).login("john_doe").type("User").build())
                .build();

        when(githubAppService.getUserInstallations(1L)).thenReturn(List.of(inst));

        mockMvc.perform(get("/api/github/app/installations"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(555))
                .andExpect(jsonPath("$[0].accountLogin").value("john_doe"));
    }

    @Test
    @DisplayName("GET /api/github/app/installations should return 401 when unauthenticated")
    void testGetUserInstallationsUnauthenticatedReturns401() throws Exception {
        injectPrincipal = false;

        mockMvc.perform(get("/api/github/app/installations"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    @DisplayName("GET /api/github/app/installations/{id}/repositories should return 200 with paginated repos")
    void testGetInstallationRepositoriesSuccess() throws Exception {
        GithubRepoDto repo = GithubRepoDto.builder().id(1001L).name("app-repo").fullName("john_doe/app-repo").build();
        GithubInstallationRepositoriesResponse response = GithubInstallationRepositoriesResponse.builder()
                .totalCount(1)
                .repositorySelection("all")
                .repositories(List.of(repo))
                .build();

        when(githubAppService.getInstallationRepositories(eq(1L), eq(555L), eq(1), eq(30)))
                .thenReturn(response);

        mockMvc.perform(get("/api/github/app/installations/555/repositories")
                        .param("page", "1")
                        .param("per_page", "30"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.total_count").value(1))
                .andExpect(jsonPath("$.repositories[0].id").value(1001))
                .andExpect(jsonPath("$.repositories[0].name").value("app-repo"));
    }

    @Test
    @DisplayName("GET /api/github/app/installations/{id}/repositories should return 403 when user is unauthorized")
    void testGetInstallationRepositoriesUnauthorizedReturns403() throws Exception {
        when(githubAppService.getInstallationRepositories(eq(1L), eq(999L), eq(1), eq(30)))
                .thenThrow(new AccessDeniedException("User is not authorized to access installation ID: 999"));

        mockMvc.perform(get("/api/github/app/installations/999/repositories"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.status").value(403))
                .andExpect(jsonPath("$.message").value("Access denied"));
    }
}

