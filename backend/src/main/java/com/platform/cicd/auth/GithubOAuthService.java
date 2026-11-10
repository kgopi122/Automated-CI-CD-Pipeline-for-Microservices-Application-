package com.platform.cicd.auth;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.platform.cicd.user.User;
import com.platform.cicd.user.UserService;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Slf4j
@Service
public class GithubOAuthService {

    private final GithubOAuthStateService stateService;
    private final GithubAccountService githubAccountService;
    private final UserService userService;
    private final RestTemplate restTemplate;

    private final String clientId;
    private final String clientSecret;
    private final String redirectUri;
    private final String scope;
    private final String apiUrl;
    private final String oauthBaseUrl;

    @Autowired
    public GithubOAuthService(
            GithubOAuthStateService stateService,
            GithubAccountService githubAccountService,
            UserService userService,
            @Value("${app.github.oauth.client-id:${GITHUB_CLIENT_ID:placeholder_github_client_id}}") String clientId,
            @Value("${app.github.oauth.client-secret:${GITHUB_CLIENT_SECRET:placeholder_github_client_secret}}") String clientSecret,
            @Value("${app.github.oauth.redirect-uri:${GITHUB_OAUTH_REDIRECT_URI:http://localhost:8080/api/auth/github/callback}}") String redirectUri,
            @Value("${app.github.oauth.scope:${GITHUB_OAUTH_SCOPE:read:user,user:email}}") String scope,
            @Value("${app.github.api-url:${GITHUB_API_URL:https://api.github.com}}") String apiUrl,
            @Autowired(required = false) RestTemplate restTemplate) {
        this.stateService = stateService;
        this.githubAccountService = githubAccountService;
        this.userService = userService;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.redirectUri = redirectUri;
        this.scope = scope;
        this.apiUrl = apiUrl != null ? apiUrl : "https://api.github.com";
        this.oauthBaseUrl = "https://github.com/login/oauth";
        this.restTemplate = restTemplate != null ? restTemplate : new RestTemplate();
    }

    // Testing constructor for injecting custom oauthBaseUrl
    public GithubOAuthService(
            GithubOAuthStateService stateService,
            GithubAccountService githubAccountService,
            UserService userService,
            String clientId,
            String clientSecret,
            String redirectUri,
            String scope,
            String apiUrl,
            String oauthBaseUrl,
            RestTemplate restTemplate) {
        this.stateService = stateService;
        this.githubAccountService = githubAccountService;
        this.userService = userService;
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        this.redirectUri = redirectUri;
        this.scope = scope;
        this.apiUrl = apiUrl;
        this.oauthBaseUrl = oauthBaseUrl;
        this.restTemplate = restTemplate != null ? restTemplate : new RestTemplate();
    }

    public GithubConnectResponse initiateAuthorization(Long trustedUserId) {
        User user = userService.getUserById(trustedUserId);

        String state = stateService.generateState(user.getId());

        String authorizationUrl = UriComponentsBuilder.fromHttpUrl(oauthBaseUrl + "/authorize")
                .queryParam("client_id", clientId)
                .queryParam("redirect_uri", redirectUri)
                .queryParam("scope", scope)
                .queryParam("state", state)
                .toUriString();

        log.info("Initiated GitHub OAuth authorization for user ID: {}", trustedUserId);

        return GithubConnectResponse.builder()
                .authorizationUrl(authorizationUrl)
                .state(state)
                .build();
    }

    public ConnectedGithubAccountResponse handleCallback(String code,
                                                         String state,
                                                         String error,
                                                         String errorDescription,
                                                         Long currentUserId) {
        if (error != null && !error.isBlank()) {
            log.warn("GitHub authorization was denied or returned an error: {}", error);
            String desc = (errorDescription != null && !errorDescription.isBlank()) ? errorDescription : error;
            throw new IllegalArgumentException("GitHub authorization denied: " + desc);
        }

        Long boundUserId = stateService.validateAndConsumeState(state, currentUserId);

        if (code == null || code.isBlank()) {
            throw new IllegalArgumentException("GitHub authorization code is missing");
        }

        GithubTokenResponse tokenResponse = exchangeCodeForToken(code);

        GithubUserResponse githubUser = fetchGithubUserProfile(tokenResponse.getAccessToken());

        String email = resolvePrimaryEmail(tokenResponse.getAccessToken(), githubUser.getEmail());

        Instant expiresAt = tokenResponse.getExpiresIn() != null
                ? Instant.now().plusSeconds(tokenResponse.getExpiresIn())
                : null;
        String grantedScope = tokenResponse.getScope() != null ? tokenResponse.getScope() : scope;

        ConnectedGithubAccount connectedAccount = githubAccountService.connectAccount(
                boundUserId,
                String.valueOf(githubUser.getId()),
                githubUser.getLogin(),
                tokenResponse.getAccessToken(),
                tokenResponse.getRefreshToken(),
                expiresAt,
                grantedScope
        );

        User platformUser = userService.getUserById(boundUserId);
        if (platformUser.getAvatarUrl() == null && githubUser.getAvatarUrl() != null) {
            userService.updateProfile(boundUserId, platformUser.getFullName(), githubUser.getAvatarUrl());
        }

        log.info("Successfully linked GitHub account [{}] to platform user ID: {}", githubUser.getLogin(), boundUserId);

        return ConnectedGithubAccountResponse.fromEntity(connectedAccount, githubUser.getAvatarUrl(), email);
    }

    private GithubTokenResponse exchangeCodeForToken(String code) {
        HttpHeaders headers = new HttpHeaders();
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        headers.setContentType(MediaType.APPLICATION_JSON);

        Map<String, String> payload = new HashMap<>();
        payload.put("client_id", clientId);
        payload.put("client_secret", clientSecret);
        payload.put("code", code);
        payload.put("redirect_uri", redirectUri);

        HttpEntity<Map<String, String>> requestEntity = new HttpEntity<>(payload, headers);

        try {
            ResponseEntity<GithubTokenResponse> response = restTemplate.postForEntity(
                    oauthBaseUrl + "/access_token",
                    requestEntity,
                    GithubTokenResponse.class
            );

            GithubTokenResponse body = response.getBody();
            if (body == null) {
                throw new IllegalArgumentException("Empty response received from GitHub OAuth token endpoint");
            }
            if (body.getError() != null && !body.getError().isBlank()) {
                String desc = body.getErrorDescription() != null ? body.getErrorDescription() : body.getError();
                throw new IllegalArgumentException("GitHub token exchange failed: " + desc);
            }
            if (body.getAccessToken() == null || body.getAccessToken().isBlank()) {
                throw new IllegalArgumentException("GitHub token exchange returned empty access token");
            }

            return body;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.error("Error communicating with GitHub token exchange endpoint: {}", e.getMessage());
            throw new IllegalArgumentException("Failed to exchange authorization code with GitHub");
        }
    }

    private GithubUserResponse fetchGithubUserProfile(String accessToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(accessToken);
        headers.setAccept(List.of(MediaType.parseMediaType("application/vnd.github+json")));
        headers.set("X-GitHub-Api-Version", "2022-11-28");

        HttpEntity<Void> requestEntity = new HttpEntity<>(headers);

        try {
            ResponseEntity<GithubUserResponse> response = restTemplate.exchange(
                    apiUrl + "/user",
                    HttpMethod.GET,
                    requestEntity,
                    GithubUserResponse.class
            );

            GithubUserResponse body = response.getBody();
            if (body == null || body.getId() == null) {
                throw new IllegalArgumentException("Failed to retrieve user profile from GitHub");
            }
            return body;
        } catch (IllegalArgumentException e) {
            throw e;
        } catch (Exception e) {
            log.error("Error fetching GitHub user profile: {}", e.getMessage());
            throw new IllegalArgumentException("Failed to retrieve user profile from GitHub");
        }
    }

    private String resolvePrimaryEmail(String accessToken, String publicEmail) {
        if (publicEmail != null && !publicEmail.isBlank()) {
            return publicEmail;
        }

        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(accessToken);
        headers.setAccept(List.of(MediaType.parseMediaType("application/vnd.github+json")));
        headers.set("X-GitHub-Api-Version", "2022-11-28");

        HttpEntity<Void> requestEntity = new HttpEntity<>(headers);

        try {
            ResponseEntity<GithubEmailResponse[]> response = restTemplate.exchange(
                    apiUrl + "/user/emails",
                    HttpMethod.GET,
                    requestEntity,
                    GithubEmailResponse[].class
            );

            GithubEmailResponse[] emails = response.getBody();
            if (emails != null) {
                for (GithubEmailResponse emailItem : emails) {
                    if (emailItem.isPrimary() && emailItem.isVerified()) {
                        return emailItem.getEmail();
                    }
                }
                for (GithubEmailResponse emailItem : emails) {
                    if (emailItem.isVerified()) {
                        return emailItem.getEmail();
                    }
                }
                if (emails.length > 0) {
                    return emails[0].getEmail();
                }
            }
        } catch (Exception e) {
            log.debug("Unable to fetch private emails from GitHub: {}", e.getMessage());
        }

        return null;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GithubTokenResponse {
        @JsonProperty("access_token")
        private String accessToken;
        @JsonProperty("token_type")
        private String tokenType;
        @JsonProperty("scope")
        private String scope;
        @JsonProperty("error")
        private String error;
        @JsonProperty("error_description")
        private String errorDescription;
        @JsonProperty("expires_in")
        private Long expiresIn;
        @JsonProperty("refresh_token")
        private String refreshToken;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GithubUserResponse {
        private Long id;
        private String login;
        private String name;
        @JsonProperty("avatar_url")
        private String avatarUrl;
        private String email;
    }

    @Getter
    @Setter
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GithubEmailResponse {
        private String email;
        private boolean primary;
        private boolean verified;
    }
}

