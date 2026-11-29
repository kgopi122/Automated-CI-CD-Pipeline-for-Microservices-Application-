package com.platform.cicd.github;

import com.platform.cicd.auth.ConnectedGithubAccount;
import com.platform.cicd.auth.ConnectedGithubAccountRepository;
import com.platform.cicd.auth.GithubAccountService;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.repository.RepositoryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.access.AccessDeniedException;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class GithubAppServiceTest {

    @Mock
    private GithubAppJwtService appJwtService;

    @Mock
    private GithubApiClient githubApiClient;

    @Mock
    private ConnectedGithubAccountRepository githubAccountRepository;

    @Mock
    private RepositoryRepository repositoryRepository;

    @Mock
    private GithubAccountService githubAccountService;

    private GithubAppService githubAppService;

    private static final Long TRUSTED_USER_ID = 1L;
    private static final Long INSTALLATION_ID = 998877L;

    @BeforeEach
    void setUp() {
        githubAppService = new GithubAppService(
                appJwtService,
                githubApiClient,
                githubAccountRepository,
                repositoryRepository,
                githubAccountService,
                "app-client-id",
                "test-cicd-app"
        );
        lenient().when(appJwtService.isConfigured()).thenReturn(true);
    }

    @Test
    @DisplayName("Should exchange App JWT for installation access token and cache it")
    void testExchangeInstallationTokenAndCache() {
        when(appJwtService.generateAppJwt()).thenReturn("mock.app.jwt");

        GithubInstallationTokenResponse tokenResponse = GithubInstallationTokenResponse.builder()
                .token("ghs_installation_token_123")
                .expiresAt(Instant.now().plusSeconds(3600))
                .repositorySelection("all")
                .build();

        when(githubApiClient.createInstallationAccessToken("mock.app.jwt", INSTALLATION_ID))
                .thenReturn(tokenResponse);

        // First call exchanges token
        String token1 = githubAppService.getInstallationAccessToken(INSTALLATION_ID);
        assertEquals("ghs_installation_token_123", token1);

        // Second call should return cached token without calling GitHub API again
        String token2 = githubAppService.getInstallationAccessToken(INSTALLATION_ID);
        assertEquals("ghs_installation_token_123", token2);

        verify(githubApiClient, times(1)).createInstallationAccessToken(anyString(), eq(INSTALLATION_ID));
    }

    @Test
    @DisplayName("Should refresh installation access token when token is expiring soon")
    void testInstallationTokenExpirationRefreshesToken() {
        when(appJwtService.generateAppJwt()).thenReturn("mock.app.jwt");

        // Expiring in 2 minutes (less than the 5-minute buffer)
        GithubInstallationTokenResponse expiringResponse = GithubInstallationTokenResponse.builder()
                .token("ghs_expiring_token")
                .expiresAt(Instant.now().plusSeconds(120))
                .build();

        GithubInstallationTokenResponse freshResponse = GithubInstallationTokenResponse.builder()
                .token("ghs_fresh_refreshed_token")
                .expiresAt(Instant.now().plusSeconds(3600))
                .build();

        when(githubApiClient.createInstallationAccessToken("mock.app.jwt", INSTALLATION_ID))
                .thenReturn(expiringResponse)
                .thenReturn(freshResponse);

        String token1 = githubAppService.getInstallationAccessToken(INSTALLATION_ID);
        assertEquals("ghs_expiring_token", token1);

        // Second call should detect expiration and fetch fresh token
        String token2 = githubAppService.getInstallationAccessToken(INSTALLATION_ID);
        assertEquals("ghs_fresh_refreshed_token", token2);

        verify(githubApiClient, times(2)).createInstallationAccessToken(anyString(), eq(INSTALLATION_ID));
    }

    @Test
    @DisplayName("Should filter installations based on user account ID or verified org membership")
    void testGetUserInstallationsFiltersForUser() {
        ConnectedGithubAccount account = ConnectedGithubAccount.builder()
                .githubUserId("12345")
                .githubUsername("octocat")
                .build();
        when(githubAccountRepository.findByUserId(TRUSTED_USER_ID)).thenReturn(Optional.of(account));
        when(appJwtService.generateAppJwt()).thenReturn("mock.app.jwt");
        when(githubAccountService.getDecryptedAccessToken(TRUSTED_USER_ID)).thenReturn("user-oauth-token");

        GithubAppInstallationDto inst1 = GithubAppInstallationDto.builder()
                .id(1001L)
                .account(GithubAppInstallationDto.AccountDto.builder().id(12345L).login("octocat").type("User").build())
                .build();

        GithubAppInstallationDto inst2 = GithubAppInstallationDto.builder()
                .id(1002L)
                .account(GithubAppInstallationDto.AccountDto.builder().id(99999L).login("unauthorized-org").type("Organization").build())
                .build();

        GithubAppInstallationDto inst3 = GithubAppInstallationDto.builder()
                .id(1003L)
                .account(GithubAppInstallationDto.AccountDto.builder().id(88888L).login("authorized-org").type("Organization").build())
                .build();

        when(githubApiClient.getAppInstallations("mock.app.jwt")).thenReturn(List.of(inst1, inst2, inst3));

        // User is member of authorized-org but not unauthorized-org
        when(githubApiClient.isUserOrgMember("user-oauth-token", "authorized-org")).thenReturn(true);
        when(githubApiClient.isUserOrgMember("user-oauth-token", "unauthorized-org")).thenReturn(false);

        List<GithubAppInstallationDto> result = githubAppService.getUserInstallations(TRUSTED_USER_ID);

        assertEquals(2, result.size());
        assertTrue(result.stream().anyMatch(i -> i.getId().equals(1001L)));
        assertTrue(result.stream().anyMatch(i -> i.getId().equals(1003L)));
        assertFalse(result.stream().anyMatch(i -> i.getId().equals(1002L)));
    }

    @Test
    @DisplayName("Should reject cross-user personal installation access")
    void testCrossUserPersonalInstallationAccessDenied() {
        ConnectedGithubAccount account = ConnectedGithubAccount.builder()
                .githubUserId("12345")
                .githubUsername("user-a")
                .build();
        when(githubAccountRepository.findByUserId(TRUSTED_USER_ID)).thenReturn(Optional.of(account));
        when(appJwtService.generateAppJwt()).thenReturn("mock.app.jwt");

        // Personal installation belonging to User B (ID 99999)
        GithubAppInstallationDto installation = GithubAppInstallationDto.builder()
                .id(INSTALLATION_ID)
                .account(GithubAppInstallationDto.AccountDto.builder().id(99999L).login("user-b").type("User").build())
                .build();

        when(githubApiClient.getInstallation("mock.app.jwt", INSTALLATION_ID)).thenReturn(installation);

        assertThrows(
                AccessDeniedException.class,
                () -> githubAppService.verifyUserInstallationAccess(TRUSTED_USER_ID, INSTALLATION_ID)
        );
    }

    @Test
    @DisplayName("Should NOT authorize an organization installation merely because a repository was linked")
    void testDoNotAuthorizeInstallationMerelyBecauseLinkedRepoExists() {
        ConnectedGithubAccount account = ConnectedGithubAccount.builder()
                .githubUserId("12345")
                .githubUsername("octocat")
                .build();
        when(githubAccountRepository.findByUserId(TRUSTED_USER_ID)).thenReturn(Optional.of(account));
        when(appJwtService.generateAppJwt()).thenReturn("mock.app.jwt");
        when(githubAccountService.getDecryptedAccessToken(TRUSTED_USER_ID)).thenReturn("user-oauth-token");

        GithubAppInstallationDto installation = GithubAppInstallationDto.builder()
                .id(INSTALLATION_ID)
                .account(GithubAppInstallationDto.AccountDto.builder().id(77777L).login("acme-corp").type("Organization").build())
                .build();

        when(githubApiClient.getInstallation("mock.app.jwt", INSTALLATION_ID)).thenReturn(installation);
        // User is NOT an active member of acme-corp
        when(githubApiClient.isUserOrgMember("user-oauth-token", "acme-corp")).thenReturn(false);

        AccessDeniedException ex = assertThrows(
                AccessDeniedException.class,
                () -> githubAppService.verifyUserInstallationAccess(TRUSTED_USER_ID, INSTALLATION_ID)
        );
        assertTrue(ex.getMessage().contains("acme-corp"));
    }

    @Test
    @DisplayName("Should authorize access when user is a verified member of the organization")
    void testAuthorizedOrgMemberAccessGranted() {
        ConnectedGithubAccount account = ConnectedGithubAccount.builder()
                .githubUserId("12345")
                .githubUsername("octocat")
                .build();
        when(githubAccountRepository.findByUserId(TRUSTED_USER_ID)).thenReturn(Optional.of(account));
        when(appJwtService.generateAppJwt()).thenReturn("mock.app.jwt");
        when(githubAccountService.getDecryptedAccessToken(TRUSTED_USER_ID)).thenReturn("user-oauth-token");

        GithubAppInstallationDto installation = GithubAppInstallationDto.builder()
                .id(INSTALLATION_ID)
                .account(GithubAppInstallationDto.AccountDto.builder().id(77777L).login("acme-corp").type("Organization").build())
                .build();

        when(githubApiClient.getInstallation("mock.app.jwt", INSTALLATION_ID)).thenReturn(installation);
        when(githubApiClient.isUserOrgMember("user-oauth-token", "acme-corp")).thenReturn(true);

        GithubAppInstallationDto result = githubAppService.verifyUserInstallationAccess(TRUSTED_USER_ID, INSTALLATION_ID);
        assertNotNull(result);
        assertEquals(INSTALLATION_ID, result.getId());
    }

    @Test
    @DisplayName("Should retrieve paginated repositories for installation and tag already-linked repos")
    void testGetInstallationRepositoriesPaginationAndLinked() {
        ConnectedGithubAccount account = ConnectedGithubAccount.builder()
                .githubUserId("12345")
                .githubUsername("octocat")
                .build();
        when(githubAccountRepository.findByUserId(TRUSTED_USER_ID)).thenReturn(Optional.of(account));
        when(appJwtService.generateAppJwt()).thenReturn("mock.app.jwt");

        GithubAppInstallationDto installation = GithubAppInstallationDto.builder()
                .id(INSTALLATION_ID)
                .account(GithubAppInstallationDto.AccountDto.builder().id(12345L).login("octocat").type("User").build())
                .build();
        when(githubApiClient.getInstallation("mock.app.jwt", INSTALLATION_ID)).thenReturn(installation);

        GithubInstallationTokenResponse tokenResp = GithubInstallationTokenResponse.builder()
                .token("ghs_inst_token")
                .expiresAt(Instant.now().plusSeconds(3600))
                .build();
        when(githubApiClient.createInstallationAccessToken("mock.app.jwt", INSTALLATION_ID)).thenReturn(tokenResp);

        GithubRepoDto repo1 = GithubRepoDto.builder().id(501L).name("app-a").fullName("octocat/app-a").build();
        GithubRepoDto repo2 = GithubRepoDto.builder().id(502L).name("app-b").fullName("octocat/app-b").build();

        GithubInstallationRepositoriesResponse reposResp = GithubInstallationRepositoriesResponse.builder()
                .totalCount(2)
                .repositorySelection("all")
                .repositories(List.of(repo1, repo2))
                .build();

        when(githubApiClient.getInstallationRepositories("ghs_inst_token", 1, 30)).thenReturn(reposResp);

        // User already linked repo 501
        Repository linked = Repository.builder().id(10L).githubRepoId(501L).build();
        when(repositoryRepository.findByUserId(TRUSTED_USER_ID)).thenReturn(List.of(linked));

        GithubInstallationRepositoriesResponse response = githubAppService.getInstallationRepositories(
                TRUSTED_USER_ID, INSTALLATION_ID, 1, 30
        );

        assertNotNull(response);
        assertEquals(2, response.getTotalCount());
        assertTrue(response.getRepositories().get(0).getIsLinked());
        assertFalse(response.getRepositories().get(1).getIsLinked());
    }

    @Test
    @DisplayName("Should return sanitized App info without leaking secrets")
    void testGetAppInfo() {
        when(appJwtService.getAppId()).thenReturn("1000");

        GithubAppInfoDto info = githubAppService.getAppInfo();

        assertNotNull(info);
        assertEquals("1000", info.getAppId());
        assertEquals("test-cicd-app", info.getAppName());
        assertEquals("app-client-id", info.getClientId());
        assertEquals("https://github.com/apps/test-cicd-app/installations/new", info.getInstallationUrl());
        assertTrue(info.getIsConfigured());
    }

    @Test
    @DisplayName("Should return empty list when GitHub App is not configured")
    void testGetUserInstallationsWhenAppNotConfigured() {
        when(appJwtService.isConfigured()).thenReturn(false);

        List<GithubAppInstallationDto> result = githubAppService.getUserInstallations(TRUSTED_USER_ID);

        assertNotNull(result);
        assertTrue(result.isEmpty());
        verifyNoInteractions(githubApiClient);
    }

    @Test
    @DisplayName("Should reject installation repository queries when App is not configured")
    void testGetInstallationRepositoriesWhenAppNotConfigured() {
        when(appJwtService.isConfigured()).thenReturn(false);

        assertThrows(ResourceNotFoundException.class, () ->
                githubAppService.getInstallationRepositories(TRUSTED_USER_ID, INSTALLATION_ID, 1, 30)
        );
    }
}
