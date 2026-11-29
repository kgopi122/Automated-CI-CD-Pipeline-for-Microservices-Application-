package com.platform.cicd.github;

import com.platform.cicd.auth.GithubAccountService;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.repository.RepositoryRepository;
import com.platform.cicd.repository.RepositoryService;
import com.platform.cicd.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class GithubRepositoryServiceTest {

    @Mock
    private GithubApiClient githubApiClient;

    @Mock
    private RepositoryService repositoryService;

    @Mock
    private RepositoryRepository repositoryRepository;

    @Mock
    private GithubAppService githubAppService;

    @Mock
    private GithubAccountService githubAccountService;

    private GithubRepositoryService githubRepositoryService;

    private static final Long TRUSTED_USER_ID = 1L;
    private static final Long INSTALLATION_ID = 5555L;
    private static final String INSTALLATION_TOKEN = "ghs_mock_installation_token";

    @BeforeEach
    void setUp() {
        githubRepositoryService = new GithubRepositoryService(
                githubApiClient,
                repositoryService,
                repositoryRepository,
                githubAppService,
                githubAccountService
        );
        lenient().when(githubAppService.isConfigured()).thenReturn(true);
    }

    @Test
    @DisplayName("Should discover repositories through GitHub App installation and tag linked repos")
    void testDiscoverRepositoriesUsesGitHubAppInstallation() {
        GithubAppInstallationDto inst = GithubAppInstallationDto.builder().id(INSTALLATION_ID).build();
        when(githubAppService.getUserInstallations(TRUSTED_USER_ID)).thenReturn(List.of(inst));

        GithubRepoDto repo1 = GithubRepoDto.builder().id(101L).name("app-one").fullName("org/app-one").build();
        GithubRepoDto repo2 = GithubRepoDto.builder().id(102L).name("app-two").fullName("org/app-two").build();

        GithubInstallationRepositoriesResponse instRepos = GithubInstallationRepositoriesResponse.builder()
                .totalCount(2)
                .repositories(List.of(repo1, repo2))
                .build();

        when(githubAppService.getInstallationRepositories(TRUSTED_USER_ID, INSTALLATION_ID, 1, 10))
                .thenReturn(instRepos);

        // User already linked repo 101L
        Repository linkedRepo = Repository.builder().id(1L).githubRepoId(101L).fullName("org/app-one").build();
        when(repositoryRepository.findByUserId(TRUSTED_USER_ID)).thenReturn(List.of(linkedRepo));

        GithubRepoPageResponse response = githubRepositoryService.discoverRepositories(TRUSTED_USER_ID, 1, 10);

        assertNotNull(response);
        assertEquals(1, response.getPage());
        assertEquals(10, response.getPerPage());
        assertEquals(2, response.getTotalReturned());

        assertTrue(response.getRepositories().get(0).getIsLinked());
        assertFalse(response.getRepositories().get(1).getIsLinked());

        verify(githubApiClient, never()).getUserRepositories(any(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("Should reject repository discovery with clear error when user has no GitHub App installations")
    void testDiscoverRepositoriesRejectsWhenNoInstallationFound() {
        when(githubAppService.getUserInstallations(TRUSTED_USER_ID)).thenReturn(Collections.emptyList());

        ResourceNotFoundException ex = assertThrows(
                ResourceNotFoundException.class,
                () -> githubRepositoryService.discoverRepositories(TRUSTED_USER_ID, 1, 30)
        );

        assertTrue(ex.getMessage().contains("No authorized GitHub App installation found"));
        // Ensure no fallback to user OAuth token
        verify(githubApiClient, never()).getUserRepositories(any(), anyInt(), anyInt());
    }

    @Test
    @DisplayName("Should successfully link repository using explicitly provided GitHub App installation")
    void testLinkRepositoryWithExplicitInstallationIdSuccess() {
        LinkRepositoryRequest request = LinkRepositoryRequest.builder()
                .githubRepoId(202L)
                .installationId(INSTALLATION_ID)
                .build();

        when(repositoryRepository.existsByUserIdAndGithubRepoId(TRUSTED_USER_ID, 202L)).thenReturn(false);
        when(githubAppService.getInstallationAccessToken(INSTALLATION_ID)).thenReturn(INSTALLATION_TOKEN);

        GithubRepoDto.GithubOwnerDto owner = GithubRepoDto.GithubOwnerDto.builder().login("octo").build();
        GithubRepoDto githubRepo = GithubRepoDto.builder()
                .id(202L)
                .name("ci-service")
                .fullName("octo/ci-service")
                .owner(owner)
                .cloneUrl("https://github.com/octo/ci-service.git")
                .defaultBranch("main")
                .isPrivate(true)
                .build();

        when(githubApiClient.getRepositoryById(INSTALLATION_TOKEN, 202L)).thenReturn(githubRepo);

        Repository createdRepo = Repository.builder()
                .id(10L)
                .githubRepoId(202L)
                .ownerName("octo")
                .repoName("ci-service")
                .fullName("octo/ci-service")
                .defaultBranch("main")
                .isPrivate(true)
                .isActive(true)
                .build();

        when(repositoryService.linkRepository(
                eq(TRUSTED_USER_ID),
                eq(202L),
                eq("octo"),
                eq("ci-service"),
                eq("octo/ci-service"),
                eq("https://github.com/octo/ci-service.git"),
                eq("main"),
                eq(true)
        )).thenReturn(createdRepo);

        Repository result = githubRepositoryService.linkRepository(TRUSTED_USER_ID, request);

        assertNotNull(result);
        assertEquals(10L, result.getId());
        assertEquals("octo/ci-service", result.getFullName());
        verify(githubAppService).verifyUserInstallationAccess(TRUSTED_USER_ID, INSTALLATION_ID);
    }

    @Test
    @DisplayName("Should auto-resolve authorized installation for repository when installationId is omitted")
    void testLinkRepositoryAutoResolvesInstallationSuccess() {
        LinkRepositoryRequest request = LinkRepositoryRequest.builder()
                .githubRepoId(202L)
                .build();

        when(repositoryRepository.existsByUserIdAndGithubRepoId(TRUSTED_USER_ID, 202L)).thenReturn(false);

        GithubAppInstallationDto inst = GithubAppInstallationDto.builder().id(INSTALLATION_ID).build();
        when(githubAppService.getUserInstallations(TRUSTED_USER_ID)).thenReturn(List.of(inst));
        when(githubAppService.getInstallationAccessToken(INSTALLATION_ID)).thenReturn(INSTALLATION_TOKEN);
        when(githubApiClient.hasRepositoryAccess(INSTALLATION_TOKEN, 202L)).thenReturn(true);

        GithubRepoDto githubRepo = GithubRepoDto.builder()
                .id(202L)
                .name("ci-service")
                .fullName("octo/ci-service")
                .owner(GithubRepoDto.GithubOwnerDto.builder().login("octo").build())
                .defaultBranch("main")
                .cloneUrl("https://github.com/octo/ci-service.git")
                .isPrivate(false)
                .build();
        when(githubApiClient.getRepositoryById(INSTALLATION_TOKEN, 202L)).thenReturn(githubRepo);

        Repository createdRepo = Repository.builder().id(15L).fullName("octo/ci-service").build();
        when(repositoryService.linkRepository(any(), any(), any(), any(), any(), any(), any(), anyBoolean()))
                .thenReturn(createdRepo);

        Repository result = githubRepositoryService.linkRepository(TRUSTED_USER_ID, request);

        assertNotNull(result);
        assertEquals(15L, result.getId());
    }

    @Test
    @DisplayName("Should reject linking repository when no authorized GitHub App installation covers it")
    void testLinkRepositoryRejectsWhenNoInstallationCoversRepo() {
        LinkRepositoryRequest request = LinkRepositoryRequest.builder()
                .githubRepoId(999L)
                .build();

        when(repositoryRepository.existsByUserIdAndGithubRepoId(TRUSTED_USER_ID, 999L)).thenReturn(false);

        GithubAppInstallationDto inst = GithubAppInstallationDto.builder().id(INSTALLATION_ID).build();
        when(githubAppService.getUserInstallations(TRUSTED_USER_ID)).thenReturn(List.of(inst));
        when(githubAppService.getInstallationAccessToken(INSTALLATION_ID)).thenReturn(INSTALLATION_TOKEN);
        when(githubApiClient.hasRepositoryAccess(INSTALLATION_TOKEN, 999L)).thenReturn(false);

        ResourceNotFoundException ex = assertThrows(
                ResourceNotFoundException.class,
                () -> githubRepositoryService.linkRepository(TRUSTED_USER_ID, request)
        );

        assertTrue(ex.getMessage().contains("No authorized GitHub App installation found with access"));
        verify(repositoryService, never()).linkRepository(any(), any(), any(), any(), any(), any(), any(), anyBoolean());
    }

    @Test
    @DisplayName("Should prevent linking a repository that is already linked by the user")
    void testLinkRepositoryDuplicateThrowsConflict() {
        LinkRepositoryRequest request = LinkRepositoryRequest.builder().githubRepoId(202L).build();
        when(repositoryRepository.existsByUserIdAndGithubRepoId(TRUSTED_USER_ID, 202L)).thenReturn(true);

        assertThrows(
                ResourceConflictException.class,
                () -> githubRepositoryService.linkRepository(TRUSTED_USER_ID, request)
        );

        verifyNoInteractions(githubApiClient);
        verify(repositoryService, never()).linkRepository(any(), any(), any(), any(), any(), any(), any(), anyBoolean());
    }

    @Test
    @DisplayName("Should successfully synchronize repository metadata using GitHub App installation token")
    void testSyncRepositorySuccess() {
        Repository existingRepo = Repository.builder()
                .id(5L)
                .githubRepoId(303L)
                .ownerName("old-owner")
                .repoName("old-name")
                .fullName("old-owner/old-name")
                .defaultBranch("master")
                .cloneUrl("http://old")
                .isPrivate(false)
                .isActive(true)
                .build();

        when(repositoryRepository.findByIdAndUserId(5L, TRUSTED_USER_ID)).thenReturn(Optional.of(existingRepo));

        GithubAppInstallationDto inst = GithubAppInstallationDto.builder().id(INSTALLATION_ID).build();
        when(githubAppService.getUserInstallations(TRUSTED_USER_ID)).thenReturn(List.of(inst));
        when(githubAppService.getInstallationAccessToken(INSTALLATION_ID)).thenReturn(INSTALLATION_TOKEN);
        when(githubApiClient.hasRepositoryAccess(INSTALLATION_TOKEN, 303L)).thenReturn(true);

        GithubRepoDto.GithubOwnerDto owner = GithubRepoDto.GithubOwnerDto.builder().login("new-owner").build();
        GithubRepoDto refreshedGithubRepo = GithubRepoDto.builder()
                .id(303L)
                .name("new-name")
                .fullName("new-owner/new-name")
                .owner(owner)
                .defaultBranch("main")
                .cloneUrl("https://github.com/new-owner/new-name.git")
                .isPrivate(true)
                .build();

        when(githubApiClient.getRepositoryById(INSTALLATION_TOKEN, 303L)).thenReturn(refreshedGithubRepo);

        Repository synced = githubRepositoryService.syncRepository(TRUSTED_USER_ID, 5L);

        assertNotNull(synced);
        assertEquals("new-name", existingRepo.getRepoName());
        assertEquals("new-owner", existingRepo.getOwnerName());
        assertEquals("new-owner/new-name", existingRepo.getFullName());
        assertEquals("main", existingRepo.getDefaultBranch());
        assertTrue(existingRepo.getIsPrivate());
        assertTrue(existingRepo.getIsActive());

        verify(repositoryRepository).save(existingRepo);
    }

    @Test
    @DisplayName("Should safely mark repository inactive without deleting builds when deleted or installation revoked on GitHub")
    void testSyncRepositoryDeletedSafelyMarkedInactive() {
        Repository existingRepo = Repository.builder()
                .id(6L)
                .githubRepoId(404L)
                .fullName("org/deleted-repo")
                .isActive(true)
                .build();

        when(repositoryRepository.findByIdAndUserId(6L, TRUSTED_USER_ID)).thenReturn(Optional.of(existingRepo));

        GithubAppInstallationDto inst = GithubAppInstallationDto.builder().id(INSTALLATION_ID).build();
        when(githubAppService.getUserInstallations(TRUSTED_USER_ID)).thenReturn(List.of(inst));
        when(githubAppService.getInstallationAccessToken(INSTALLATION_ID)).thenReturn(INSTALLATION_TOKEN);
        // Repository not accessible under any installation (revoked or deleted)
        when(githubApiClient.hasRepositoryAccess(INSTALLATION_TOKEN, 404L)).thenReturn(false);

        Repository synced = githubRepositoryService.syncRepository(TRUSTED_USER_ID, 6L);

        assertNotNull(synced);
        assertFalse(existingRepo.getIsActive(), "Repository must be marked inactive instead of being deleted");
        verify(repositoryRepository).save(existingRepo);
        verify(repositoryRepository, never()).delete(any());
    }

    @Test
    @DisplayName("Should enforce tenant isolation when retrieving linked repositories")
    void testTenantIsolationOnGetLinkedRepositories() {
        User user = User.builder().id(TRUSTED_USER_ID).build();
        Repository repo = Repository.builder().id(1L).user(user).fullName("user/repo").build();

        when(repositoryService.getUserRepositories(TRUSTED_USER_ID)).thenReturn(List.of(repo));

        List<Repository> repos = githubRepositoryService.getLinkedRepositories(TRUSTED_USER_ID);

        assertEquals(1, repos.size());
        assertEquals("user/repo", repos.get(0).getFullName());
        verify(repositoryService).getUserRepositories(TRUSTED_USER_ID);
    }

    @Test
    @DisplayName("Should discover repositories via OAuth token when user has connected GitHub account")
    void testDiscoverRepositoriesUsesOAuthWhenConnected() {
        when(githubAccountService.hasConnectedAccount(TRUSTED_USER_ID)).thenReturn(true);
        when(githubAccountService.getDecryptedAccessToken(TRUSTED_USER_ID)).thenReturn("gho_oauth_test_token");

        GithubRepoDto repo1 = GithubRepoDto.builder().id(501L).name("my-repo").fullName("user/my-repo").build();
        when(githubApiClient.getUserRepositories("gho_oauth_test_token", 1, 20)).thenReturn(List.of(repo1));
        when(repositoryRepository.findByUserId(TRUSTED_USER_ID)).thenReturn(Collections.emptyList());

        GithubRepoPageResponse response = githubRepositoryService.discoverRepositories(TRUSTED_USER_ID, 1, 20);

        assertNotNull(response);
        assertEquals(1, response.getTotalReturned());
        assertEquals(501L, response.getRepositories().get(0).getId());
        assertFalse(response.getRepositories().get(0).getIsLinked());
        verify(githubAppService, never()).getUserInstallations(any());
    }

    @Test
    @DisplayName("Should fall back to OAuth token when linking repository if no GitHub App installation exists")
    void testLinkRepositoryFallsBackToOAuthToken() {
        LinkRepositoryRequest request = LinkRepositoryRequest.builder()
                .githubRepoId(601L)
                .build();

        when(repositoryRepository.existsByUserIdAndGithubRepoId(TRUSTED_USER_ID, 601L)).thenReturn(false);
        when(githubAccountService.hasConnectedAccount(TRUSTED_USER_ID)).thenReturn(true);
        when(githubAccountService.getDecryptedAccessToken(TRUSTED_USER_ID)).thenReturn("gho_oauth_test_token");
        when(githubApiClient.hasRepositoryAccess("gho_oauth_test_token", 601L)).thenReturn(true);

        GithubRepoDto githubRepo = GithubRepoDto.builder()
                .id(601L)
                .name("oauth-app")
                .fullName("user/oauth-app")
                .owner(GithubRepoDto.GithubOwnerDto.builder().login("user").build())
                .defaultBranch("main")
                .cloneUrl("https://github.com/user/oauth-app.git")
                .isPrivate(false)
                .build();
        when(githubApiClient.getRepositoryById("gho_oauth_test_token", 601L)).thenReturn(githubRepo);

        Repository savedRepo = Repository.builder().id(20L).fullName("user/oauth-app").build();
        when(repositoryService.linkRepository(any(), any(), any(), any(), any(), any(), any(), anyBoolean()))
                .thenReturn(savedRepo);

        Repository result = githubRepositoryService.linkRepository(TRUSTED_USER_ID, request);

        assertNotNull(result);
        assertEquals(20L, result.getId());
        assertEquals("user/oauth-app", result.getFullName());
    }

    @Test
    @DisplayName("OAuth-First: Should link repository using OAuth token without attempting GitHub App when OAuth has access")
    void testLinkRepositoryOAuthSufficientDoesNotCallGitHubApp() {
        LinkRepositoryRequest request = LinkRepositoryRequest.builder()
                .githubRepoId(701L)
                .build();

        when(repositoryRepository.existsByUserIdAndGithubRepoId(TRUSTED_USER_ID, 701L)).thenReturn(false);
        when(githubAccountService.hasConnectedAccount(TRUSTED_USER_ID)).thenReturn(true);
        when(githubAccountService.getDecryptedAccessToken(TRUSTED_USER_ID)).thenReturn("gho_oauth_sufficient_token");
        when(githubApiClient.hasRepositoryAccess("gho_oauth_sufficient_token", 701L)).thenReturn(true);

        GithubRepoDto githubRepo = GithubRepoDto.builder()
                .id(701L)
                .name("oauth-first-repo")
                .fullName("user/oauth-first-repo")
                .owner(GithubRepoDto.GithubOwnerDto.builder().login("user").build())
                .defaultBranch("main")
                .cloneUrl("https://github.com/user/oauth-first-repo.git")
                .isPrivate(false)
                .build();
        when(githubApiClient.getRepositoryById("gho_oauth_sufficient_token", 701L)).thenReturn(githubRepo);

        Repository savedRepo = Repository.builder().id(30L).fullName("user/oauth-first-repo").build();
        when(repositoryService.linkRepository(any(), any(), any(), any(), any(), any(), any(), anyBoolean()))
                .thenReturn(savedRepo);

        Repository result = githubRepositoryService.linkRepository(TRUSTED_USER_ID, request);

        assertNotNull(result);
        assertEquals(30L, result.getId());
        // Verify GitHub App is NEVER called because OAuth was sufficient
        verify(githubAppService, never()).getUserInstallations(any());
        verify(githubAppService, never()).getInstallationAccessToken(any());
    }

    @Test
    @DisplayName("OAuth-First: Should sync repository using OAuth token without calling GitHub App when App is unconfigured")
    void testSyncRepositoryOAuthSufficientWithUnconfiguredApp() {
        Repository existingRepo = Repository.builder()
                .id(50L)
                .githubRepoId(702L)
                .fullName("user/sync-repo")
                .isActive(true)
                .build();

        when(repositoryRepository.findByIdAndUserId(50L, TRUSTED_USER_ID)).thenReturn(Optional.of(existingRepo));
        when(githubAccountService.hasConnectedAccount(TRUSTED_USER_ID)).thenReturn(true);
        when(githubAccountService.getDecryptedAccessToken(TRUSTED_USER_ID)).thenReturn("gho_oauth_token");
        when(githubApiClient.hasRepositoryAccess("gho_oauth_token", 702L)).thenReturn(true);

        GithubRepoDto refreshed = GithubRepoDto.builder()
                .id(702L)
                .name("sync-repo")
                .fullName("user/sync-repo")
                .owner(GithubRepoDto.GithubOwnerDto.builder().login("user").build())
                .defaultBranch("main")
                .cloneUrl("https://github.com/user/sync-repo.git")
                .isPrivate(false)
                .build();
        when(githubApiClient.getRepositoryById("gho_oauth_token", 702L)).thenReturn(refreshed);

        Repository synced = githubRepositoryService.syncRepository(TRUSTED_USER_ID, 50L);

        assertNotNull(synced);
        verify(repositoryRepository).save(existingRepo);
        verify(githubAppService, never()).getUserInstallations(any());
    }

    @Test
    @DisplayName("Fallback: Should fall back to GitHub App when OAuth token lacks access to requested repository")
    void testLinkRepositoryOAuthLacksAccessFallsBackToGitHubApp() {
        LinkRepositoryRequest request = LinkRepositoryRequest.builder()
                .githubRepoId(703L)
                .build();

        when(repositoryRepository.existsByUserIdAndGithubRepoId(TRUSTED_USER_ID, 703L)).thenReturn(false);
        // OAuth connected but token lacks access
        when(githubAccountService.hasConnectedAccount(TRUSTED_USER_ID)).thenReturn(true);
        when(githubAccountService.getDecryptedAccessToken(TRUSTED_USER_ID)).thenReturn("gho_limited_token");
        when(githubApiClient.hasRepositoryAccess("gho_limited_token", 703L)).thenReturn(false);

        // GitHub App fallback succeeds
        when(githubAppService.isConfigured()).thenReturn(true);
        GithubAppInstallationDto inst = GithubAppInstallationDto.builder().id(INSTALLATION_ID).build();
        when(githubAppService.getUserInstallations(TRUSTED_USER_ID)).thenReturn(List.of(inst));
        when(githubAppService.getInstallationAccessToken(INSTALLATION_ID)).thenReturn(INSTALLATION_TOKEN);
        when(githubApiClient.hasRepositoryAccess(INSTALLATION_TOKEN, 703L)).thenReturn(true);

        GithubRepoDto githubRepo = GithubRepoDto.builder()
                .id(703L)
                .name("org-repo")
                .fullName("org/org-repo")
                .owner(GithubRepoDto.GithubOwnerDto.builder().login("org").build())
                .defaultBranch("main")
                .cloneUrl("https://github.com/org/org-repo.git")
                .isPrivate(true)
                .build();
        when(githubApiClient.getRepositoryById(INSTALLATION_TOKEN, 703L)).thenReturn(githubRepo);

        Repository savedRepo = Repository.builder().id(40L).fullName("org/org-repo").build();
        when(repositoryService.linkRepository(any(), any(), any(), any(), any(), any(), any(), anyBoolean()))
                .thenReturn(savedRepo);

        Repository result = githubRepositoryService.linkRepository(TRUSTED_USER_ID, request);

        assertNotNull(result);
        assertEquals(40L, result.getId());
        verify(githubAppService).getUserInstallations(TRUSTED_USER_ID);
    }

    @Test
    @DisplayName("Error: Should throw clear ResourceNotFoundException when neither OAuth nor GitHub App is available")
    void testLinkRepositoryNeitherOAuthNorAppAvailableThrowsClearError() {
        LinkRepositoryRequest request = LinkRepositoryRequest.builder()
                .githubRepoId(704L)
                .build();

        when(repositoryRepository.existsByUserIdAndGithubRepoId(TRUSTED_USER_ID, 704L)).thenReturn(false);
        when(githubAccountService.hasConnectedAccount(TRUSTED_USER_ID)).thenReturn(false);
        when(githubAppService.isConfigured()).thenReturn(false);

        ResourceNotFoundException ex = assertThrows(ResourceNotFoundException.class, () ->
                githubRepositoryService.linkRepository(TRUSTED_USER_ID, request)
        );

        assertTrue(ex.getMessage().contains("No authorized GitHub App installation found")
                || ex.getMessage().contains("No authorized GitHub account"));
    }

    @Test
    @DisplayName("Error: Should reject explicit installationId when GitHub App is not configured on server")
    void testLinkRepositoryExplicitInstallationIdWhenAppNotConfigured() {
        LinkRepositoryRequest request = LinkRepositoryRequest.builder()
                .githubRepoId(705L)
                .installationId(9999L)
                .build();

        when(repositoryRepository.existsByUserIdAndGithubRepoId(TRUSTED_USER_ID, 705L)).thenReturn(false);
        when(githubAppService.isConfigured()).thenReturn(false);

        ResourceNotFoundException ex = assertThrows(ResourceNotFoundException.class, () ->
                githubRepositoryService.linkRepository(TRUSTED_USER_ID, request)
        );

        assertTrue(ex.getMessage().contains("GitHub App authentication is not configured"));
    }
}
