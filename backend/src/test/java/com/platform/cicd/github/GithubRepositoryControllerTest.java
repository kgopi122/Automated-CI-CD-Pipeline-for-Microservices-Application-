package com.platform.cicd.github;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.cicd.common.GlobalExceptionHandler;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.repository.Repository;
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
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.support.WebDataBinderFactory;
import org.springframework.web.context.request.NativeWebRequest;
import org.springframework.web.method.support.HandlerMethodArgumentResolver;
import org.springframework.web.method.support.ModelAndViewContainer;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class GithubRepositoryControllerTest {

    private MockMvc mockMvc;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Mock
    private GithubRepositoryService githubRepositoryService;

    @InjectMocks
    private GithubRepositoryController githubRepositoryController;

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

        mockMvc = MockMvcBuilders.standaloneSetup(githubRepositoryController)
                .setControllerAdvice(new GlobalExceptionHandler())
                .setCustomArgumentResolvers(principalResolver)
                .build();
    }

    @Test
    @DisplayName("GET /api/github/repositories should return 200 with page of discovered repositories")
    void testDiscoverRepositories() throws Exception {
        GithubRepoDto repo = GithubRepoDto.builder().id(101L).name("sample-app").fullName("user/sample-app").isLinked(false).build();
        GithubRepoPageResponse pageResponse = GithubRepoPageResponse.builder()
                .page(1)
                .perPage(30)
                .totalReturned(1)
                .repositories(List.of(repo))
                .build();

        when(githubRepositoryService.discoverRepositories(1L, 1, 30)).thenReturn(pageResponse);

        mockMvc.perform(get("/api/github/repositories")
                        .param("page", "1")
                        .param("per_page", "30"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.page").value(1))
                .andExpect(jsonPath("$.perPage").value(30))
                .andExpect(jsonPath("$.repositories[0].id").value(101))
                .andExpect(jsonPath("$.repositories[0].name").value("sample-app"));
    }

    @Test
    @DisplayName("GET /api/github/repositories should return 401 when unauthenticated")
    void testDiscoverRepositoriesUnauthenticatedReturns401() throws Exception {
        injectPrincipal = false;

        mockMvc.perform(get("/api/github/repositories"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.status").value(401));
    }

    @Test
    @DisplayName("POST /api/github/repositories/link should return 201 with linked repository")
    void testLinkRepositorySuccess() throws Exception {
        LinkRepositoryRequest request = LinkRepositoryRequest.builder()
                .githubRepoId(500L)
                .build();

        Repository repository = Repository.builder()
                .id(12L)
                .githubRepoId(500L)
                .fullName("user/linked-repo")
                .defaultBranch("main")
                .isActive(true)
                .build();

        when(githubRepositoryService.linkRepository(eq(1L), any(LinkRepositoryRequest.class))).thenReturn(repository);

        mockMvc.perform(post("/api/github/repositories/link")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.id").value(12))
                .andExpect(jsonPath("$.githubRepoId").value(500))
                .andExpect(jsonPath("$.fullName").value("user/linked-repo"));
    }

    @Test
    @DisplayName("POST /api/github/repositories/link should return 409 Conflict when repository is already linked")
    void testLinkRepositoryDuplicateReturns409() throws Exception {
        LinkRepositoryRequest request = LinkRepositoryRequest.builder()
                .githubRepoId(500L)
                .build();

        when(githubRepositoryService.linkRepository(eq(1L), any(LinkRepositoryRequest.class)))
                .thenThrow(new ResourceConflictException("Repository is already linked to your account"));

        mockMvc.perform(post("/api/github/repositories/link")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(request)))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value(409))
                .andExpect(jsonPath("$.message").value("Repository is already linked to your account"));
    }

    @Test
    @DisplayName("GET /api/github/repositories/linked should return 200 with list of linked repositories without lazy/secret fields")
    void testGetLinkedRepositories() throws Exception {
        User user = User.builder().id(1L).username("user1").email("user1@example.com").build();
        Repository repository = Repository.builder()
                .id(15L)
                .user(user)
                .githubRepoId(700L)
                .fullName("user/my-repo")
                .webhookSecretEncrypted("encrypted-secret")
                .build();

        when(githubRepositoryService.getLinkedRepositories(1L)).thenReturn(List.of(repository));

        mockMvc.perform(get("/api/github/repositories/linked"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(15))
                .andExpect(jsonPath("$[0].fullName").value("user/my-repo"))
                .andExpect(jsonPath("$[0].user").doesNotExist())
                .andExpect(jsonPath("$[0].configuration").doesNotExist())
                .andExpect(jsonPath("$[0].webhookSecretEncrypted").doesNotExist());
    }

    @Test
    @DisplayName("POST /api/github/repositories/{repoId}/sync should return 200 with synced repository")
    void testSyncRepository() throws Exception {
        Repository repository = Repository.builder()
                .id(15L)
                .githubRepoId(700L)
                .fullName("user/my-repo")
                .defaultBranch("main")
                .isActive(true)
                .build();

        when(githubRepositoryService.syncRepository(1L, 15L)).thenReturn(repository);

        mockMvc.perform(post("/api/github/repositories/15/sync"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(15))
                .andExpect(jsonPath("$.fullName").value("user/my-repo"));
    }

    @Test
    @DisplayName("DELETE /api/github/repositories/{repoId} should return 204 No Content")
    void testUnlinkRepository() throws Exception {
        mockMvc.perform(delete("/api/github/repositories/15"))
                .andExpect(status().isNoContent());

        verify(githubRepositoryService).unlinkRepository(1L, 15L);
    }
}

