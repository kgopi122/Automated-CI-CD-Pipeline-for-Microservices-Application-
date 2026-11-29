package com.platform.cicd.github;

import com.platform.cicd.auth.ConnectedGithubAccount;
import com.platform.cicd.auth.ConnectedGithubAccountRepository;
import com.platform.cicd.auth.GithubAccountService;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.repository.RepositoryRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

@Slf4j
@Service
public class GithubAppService {

    private static final Duration REFRESH_BUFFER = Duration.ofMinutes(5);

    private final GithubAppJwtService appJwtService;
    private final GithubApiClient githubApiClient;
    private final ConnectedGithubAccountRepository githubAccountRepository;
    private final RepositoryRepository repositoryRepository;
    private final GithubAccountService githubAccountService;

    private final String clientId;
    private final String appName;

    private final Map<Long, CachedToken> tokenCache = new ConcurrentHashMap<>();

    public record CachedToken(String token, Instant expiresAt) {
        public boolean isExpired() {
            return expiresAt == null || Instant.now().plus(REFRESH_BUFFER).isAfter(expiresAt);
        }
    }

    @Autowired
    public GithubAppService(
            GithubAppJwtService appJwtService,
            GithubApiClient githubApiClient,
            ConnectedGithubAccountRepository githubAccountRepository,
            RepositoryRepository repositoryRepository,
            GithubAccountService githubAccountService,
            @Value("${app.github.app.client-id:${GITHUB_APP_CLIENT_ID:${GITHUB_CLIENT_ID:}}}") String clientId,
            @Value("${app.github.app.name:${GITHUB_APP_NAME:cicd-platform}}") String appName) {
        this.appJwtService = appJwtService;
        this.githubApiClient = githubApiClient;
        this.githubAccountRepository = githubAccountRepository;
        this.repositoryRepository = repositoryRepository;
        this.githubAccountService = githubAccountService;
        this.clientId = clientId != null ? clientId.trim() : "";
        this.appName = appName != null ? appName.trim() : "cicd-platform";
    }

    public boolean isConfigured() {
        return appJwtService != null && appJwtService.isConfigured();
    }

    public String getInstallationAccessToken(Long installationId) {
        if (installationId == null) {
            throw new IllegalArgumentException("Installation ID must not be null");
        }

        CachedToken cached = tokenCache.get(installationId);
        if (cached != null && !cached.isExpired()) {
            return cached.token();
        }

        synchronized (this) {
            // Double-check lock
            cached = tokenCache.get(installationId);
            if (cached != null && !cached.isExpired()) {
                return cached.token();
            }

            String appJwt = appJwtService.generateAppJwt();
            GithubInstallationTokenResponse response = githubApiClient.createInstallationAccessToken(appJwt, installationId);

            if (response == null || response.getToken() == null || response.getToken().isBlank()) {
                throw new IllegalStateException("Received empty installation token from GitHub for installation " + installationId);
            }

            Instant expiresAt = response.getExpiresAt() != null
                    ? response.getExpiresAt()
                    : Instant.now().plus(Duration.ofHours(1));

            tokenCache.put(installationId, new CachedToken(response.getToken(), expiresAt));
            log.info("Acquired fresh GitHub App installation token for installation ID: {}", installationId);

            return response.getToken();
        }
    }

    public GithubAppInstallationDto getInstallation(Long installationId) {
        String appJwt = appJwtService.generateAppJwt();
        return githubApiClient.getInstallation(appJwt, installationId);
    }

    public List<GithubAppInstallationDto> getUserInstallations(Long trustedUserId) {
        if (!isConfigured()) {
            log.info("GitHub App is not configured. Returning empty installations for user ID: {}", trustedUserId);
            return Collections.emptyList();
        }

        ConnectedGithubAccount connectedAccount = githubAccountRepository.findByUserId(trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("No GitHub account connected for user ID: " + trustedUserId));

        String appJwt = appJwtService.generateAppJwt();
        List<GithubAppInstallationDto> allInstallations = githubApiClient.getAppInstallations(appJwt);

        String userLogin = connectedAccount.getGithubUsername();
        String userGithubId = connectedAccount.getGithubUserId();

        String userToken = null;
        try {
            userToken = githubAccountService.getDecryptedAccessToken(trustedUserId);
        } catch (Exception e) {
            log.debug("No decrypted user OAuth token available for user ID {}: {}", trustedUserId, e.getMessage());
        }

        List<GithubAppInstallationDto> userInstallations = new ArrayList<>();

        for (GithubAppInstallationDto inst : allInstallations) {
            String accountType = inst.getAccountType();

            // 1. Personal Account Installation: account ID must match connected GitHub user ID
            if (accountType != null && accountType.equalsIgnoreCase("User")) {
                boolean matchesId = inst.getAccountId() != null && String.valueOf(inst.getAccountId()).equals(userGithubId);
                boolean matchesLogin = inst.getAccountLogin() != null && inst.getAccountLogin().equalsIgnoreCase(userLogin);
                if (matchesId || matchesLogin) {
                    userInstallations.add(inst);
                }
            }
            // 2. Organization Installation: user must be an active member of the organization
            else if (accountType != null && accountType.equalsIgnoreCase("Organization")) {
                if (userToken != null && inst.getAccountLogin() != null
                        && githubApiClient.isUserOrgMember(userToken, inst.getAccountLogin())) {
                    userInstallations.add(inst);
                }
            }
        }

        return userInstallations;
    }

    public GithubAppInstallationDto verifyUserInstallationAccess(Long trustedUserId, Long installationId) {
        if (installationId == null) {
            throw new IllegalArgumentException("Installation ID must not be null");
        }

        ConnectedGithubAccount connectedAccount = githubAccountRepository.findByUserId(trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("No GitHub account connected for user ID: " + trustedUserId));

        GithubAppInstallationDto installation = getInstallation(installationId);
        if (installation == null || installation.getId() == null) {
            throw new ResourceNotFoundException("GitHub App installation not found with ID: " + installationId);
        }

        String userGithubId = connectedAccount.getGithubUserId();
        String userLogin = connectedAccount.getGithubUsername();
        String accountType = installation.getAccountType();

        // 1. Personal Account Installation (account.type == "User"):
        // Requires exact match between installation account ID/login and the user's connected account
        if (accountType != null && accountType.equalsIgnoreCase("User")) {
            boolean matchesId = installation.getAccountId() != null
                    && String.valueOf(installation.getAccountId()).equals(userGithubId);
            boolean matchesLogin = installation.getAccountLogin() != null
                    && installation.getAccountLogin().equalsIgnoreCase(userLogin);

            if (matchesId || matchesLogin) {
                return installation;
            }

            log.warn("User ID [{}] attempted unauthorized access to personal GitHub App installation [{}] owned by account ID [{}]",
                    trustedUserId, installationId, installation.getAccountId());
            throw new AccessDeniedException("User is not authorized to access GitHub App installation ID: " + installationId);
        }

        // 2. Organization Installation (account.type == "Organization"):
        // User must be an active member of the organization on GitHub
        if (accountType != null && accountType.equalsIgnoreCase("Organization")) {
            String orgLogin = installation.getAccountLogin();
            String userToken = null;
            try {
                userToken = githubAccountService.getDecryptedAccessToken(trustedUserId);
            } catch (Exception e) {
                log.debug("No decrypted access token found for user ID {}: {}", trustedUserId, e.getMessage());
            }

            if (userToken != null && orgLogin != null && githubApiClient.isUserOrgMember(userToken, orgLogin)) {
                return installation;
            }

            log.warn("User ID [{}] is not a verified member of organization [{}] for installation [{}]",
                    trustedUserId, orgLogin, installationId);
            throw new AccessDeniedException("User is not an authorized member of organization: " + orgLogin);
        }

        log.warn("Unsupported installation account type [{}] for installation [{}]", accountType, installationId);
        throw new AccessDeniedException("Installation account type [" + accountType + "] is not authorized for user ID: " + trustedUserId);
    }

    public GithubInstallationRepositoriesResponse getInstallationRepositories(
            Long trustedUserId,
            Long installationId,
            int page,
            int perPage) {
        if (!isConfigured()) {
            throw new ResourceNotFoundException("GitHub App is not configured. Please configure GitHub App credentials or use OAuth.");
        }
        verifyUserInstallationAccess(trustedUserId, installationId);

        String installationToken = getInstallationAccessToken(installationId);
        GithubInstallationRepositoriesResponse response = githubApiClient.getInstallationRepositories(installationToken, page, perPage);

        if (response != null && response.getRepositories() != null) {
            Set<Long> linkedIds = repositoryRepository.findByUserId(trustedUserId).stream()
                    .map(Repository::getGithubRepoId)
                    .collect(Collectors.toSet());

            for (GithubRepoDto repo : response.getRepositories()) {
                repo.setIsLinked(linkedIds.contains(repo.getId()));
            }
        }

        return response;
    }

    public GithubAppInfoDto getAppInfo() {
        String installationUrl = "https://github.com/apps/" + appName + "/installations/new";
        return GithubAppInfoDto.builder()
                .appId(appJwtService.getAppId())
                .appName(appName)
                .clientId(clientId)
                .installationUrl(installationUrl)
                .isConfigured(isConfigured())
                .build();
    }

    public void clearTokenCache() {
        tokenCache.clear();
    }
}

