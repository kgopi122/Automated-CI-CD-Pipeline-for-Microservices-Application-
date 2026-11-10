package com.platform.cicd.github;

import com.platform.cicd.common.ResourceNotFoundException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriComponentsBuilder;

import java.time.Duration;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Slf4j
@Component
public class GithubApiClient {

    private static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);
    private static final Duration DEFAULT_READ_TIMEOUT = Duration.ofSeconds(10);

    private final String apiUrl;
    private final RestTemplate restTemplate;

    @Autowired
    public GithubApiClient(
            @Value("${app.github.api-url:${GITHUB_API_URL:https://api.github.com}}") String apiUrl,
            @Autowired(required = false) RestTemplate restTemplate) {
        this.apiUrl = (apiUrl != null && !apiUrl.isBlank()) ? apiUrl : "https://api.github.com";
        this.restTemplate = restTemplate != null ? restTemplate : createDefaultRestTemplate();
    }

    public GithubApiClient(RestTemplate restTemplate) {
        this("https://api.github.com", restTemplate);
    }

    private static RestTemplate createDefaultRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout((int) DEFAULT_CONNECT_TIMEOUT.toMillis());
        factory.setReadTimeout((int) DEFAULT_READ_TIMEOUT.toMillis());
        return new RestTemplate(factory);
    }

    public List<GithubRepoDto> getUserRepositories(String accessToken, int page, int perPage) {
        validateAccessToken(accessToken);

        int validPage = Math.max(page, 1);
        int validPerPage = (perPage > 0 && perPage <= 100) ? perPage : 30;

        String uri = UriComponentsBuilder.fromHttpUrl(apiUrl + "/user/repos")
                .queryParam("page", validPage)
                .queryParam("per_page", validPerPage)
                .queryParam("sort", "updated")
                .queryParam("direction", "desc")
                .queryParam("type", "all")
                .toUriString();

        HttpEntity<Void> requestEntity = new HttpEntity<>(buildHeaders(accessToken));

        try {
            ResponseEntity<GithubRepoDto[]> response = restTemplate.exchange(
                    uri,
                    HttpMethod.GET,
                    requestEntity,
                    GithubRepoDto[].class
            );

            GithubRepoDto[] body = response.getBody();
            if (body == null) {
                return Collections.emptyList();
            }
            return Arrays.asList(body);
        } catch (HttpStatusCodeException ex) {
            handleHttpError("fetch user repositories", ex);
            return Collections.emptyList();
        } catch (RestClientException ex) {
            log.error("Network or client error when calling GitHub API user/repos: {}", ex.getMessage());
            throw new IllegalArgumentException("Failed to communicate with GitHub API: " + ex.getMessage());
        }
    }

    public GithubRepoDto getRepositoryById(String accessToken, Long githubRepoId) {
        validateAccessToken(accessToken);
        if (githubRepoId == null) {
            throw new IllegalArgumentException("GitHub repository ID must not be null");
        }

        String uri = apiUrl + "/repositories/" + githubRepoId;
        HttpEntity<Void> requestEntity = new HttpEntity<>(buildHeaders(accessToken));

        try {
            ResponseEntity<GithubRepoDto> response = restTemplate.exchange(
                    uri,
                    HttpMethod.GET,
                    requestEntity,
                    GithubRepoDto.class
            );
            return response.getBody();
        } catch (HttpStatusCodeException ex) {
            handleHttpError("get repository by ID " + githubRepoId, ex);
            return null;
        } catch (RestClientException ex) {
            log.error("Network error when calling GitHub API for repo ID {}: {}", githubRepoId, ex.getMessage());
            throw new IllegalArgumentException("Failed to communicate with GitHub API: " + ex.getMessage());
        }
    }

    public GithubRepoDto getRepository(String accessToken, String owner, String repo) {
        validateAccessToken(accessToken);
        if (owner == null || owner.isBlank() || repo == null || repo.isBlank()) {
            throw new IllegalArgumentException("Repository owner and name must not be blank");
        }

        String uri = apiUrl + "/repos/" + owner + "/" + repo;
        HttpEntity<Void> requestEntity = new HttpEntity<>(buildHeaders(accessToken));

        try {
            ResponseEntity<GithubRepoDto> response = restTemplate.exchange(
                    uri,
                    HttpMethod.GET,
                    requestEntity,
                    GithubRepoDto.class
            );
            return response.getBody();
        } catch (HttpStatusCodeException ex) {
            handleHttpError("get repository " + owner + "/" + repo, ex);
            return null;
        } catch (RestClientException ex) {
            log.error("Network error when calling GitHub API for repo {}/{}: {}", owner, repo, ex.getMessage());
            throw new IllegalArgumentException("Failed to communicate with GitHub API: " + ex.getMessage());
        }
    }

    public boolean hasRepositoryAccess(String accessToken, Long githubRepoId) {
        try {
            GithubRepoDto repo = getRepositoryById(accessToken, githubRepoId);
            return repo != null && repo.getId() != null;
        } catch (ResourceNotFoundException | BadCredentialsException e) {
            return false;
        } catch (Exception e) {
            log.warn("Error checking GitHub repository access for ID {}: {}", githubRepoId, e.getMessage());
            return false;
        }
    }

    public GithubInstallationTokenResponse createInstallationAccessToken(String appJwt, Long installationId) {
        validateAccessToken(appJwt);
        if (installationId == null) {
            throw new IllegalArgumentException("Installation ID must not be null");
        }

        String uri = apiUrl + "/app/installations/" + installationId + "/access_tokens";
        HttpEntity<Void> requestEntity = new HttpEntity<>(buildHeaders(appJwt));

        try {
            ResponseEntity<GithubInstallationTokenResponse> response = restTemplate.postForEntity(
                    uri,
                    requestEntity,
                    GithubInstallationTokenResponse.class
            );
            return response.getBody();
        } catch (HttpStatusCodeException ex) {
            handleHttpError("create installation access token for " + installationId, ex);
            return null;
        } catch (RestClientException ex) {
            log.error("Network error when creating installation token for {}: {}", installationId, ex.getMessage());
            throw new IllegalArgumentException("Failed to communicate with GitHub API: " + ex.getMessage());
        }
    }

    public GithubAppInstallationDto getInstallation(String appJwt, Long installationId) {
        validateAccessToken(appJwt);
        if (installationId == null) {
            throw new IllegalArgumentException("Installation ID must not be null");
        }

        String uri = apiUrl + "/app/installations/" + installationId;
        HttpEntity<Void> requestEntity = new HttpEntity<>(buildHeaders(appJwt));

        try {
            ResponseEntity<GithubAppInstallationDto> response = restTemplate.exchange(
                    uri,
                    HttpMethod.GET,
                    requestEntity,
                    GithubAppInstallationDto.class
            );
            return response.getBody();
        } catch (HttpStatusCodeException ex) {
            handleHttpError("get installation by ID " + installationId, ex);
            return null;
        } catch (RestClientException ex) {
            log.error("Network error when getting installation {}: {}", installationId, ex.getMessage());
            throw new IllegalArgumentException("Failed to communicate with GitHub API: " + ex.getMessage());
        }
    }

    public List<GithubAppInstallationDto> getAppInstallations(String appJwt) {
        validateAccessToken(appJwt);

        String uri = apiUrl + "/app/installations";
        HttpEntity<Void> requestEntity = new HttpEntity<>(buildHeaders(appJwt));

        try {
            ResponseEntity<GithubAppInstallationDto[]> response = restTemplate.exchange(
                    uri,
                    HttpMethod.GET,
                    requestEntity,
                    GithubAppInstallationDto[].class
            );

            GithubAppInstallationDto[] body = response.getBody();
            if (body == null) {
                return Collections.emptyList();
            }
            return Arrays.asList(body);
        } catch (HttpStatusCodeException ex) {
            handleHttpError("get app installations", ex);
            return Collections.emptyList();
        } catch (RestClientException ex) {
            log.error("Network error when fetching app installations: {}", ex.getMessage());
            throw new IllegalArgumentException("Failed to communicate with GitHub API: " + ex.getMessage());
        }
    }

    public GithubInstallationRepositoriesResponse getInstallationRepositories(String installationToken, int page, int perPage) {
        validateAccessToken(installationToken);

        int validPage = Math.max(page, 1);
        int validPerPage = (perPage > 0 && perPage <= 100) ? perPage : 30;

        String uri = UriComponentsBuilder.fromHttpUrl(apiUrl + "/installation/repositories")
                .queryParam("page", validPage)
                .queryParam("per_page", validPerPage)
                .toUriString();

        HttpEntity<Void> requestEntity = new HttpEntity<>(buildHeaders(installationToken));

        try {
            ResponseEntity<GithubInstallationRepositoriesResponse> response = restTemplate.exchange(
                    uri,
                    HttpMethod.GET,
                    requestEntity,
                    GithubInstallationRepositoriesResponse.class
            );
            return response.getBody();
        } catch (HttpStatusCodeException ex) {
            handleHttpError("fetch installation repositories", ex);
            return null;
        } catch (RestClientException ex) {
            log.error("Network error when fetching installation repositories: {}", ex.getMessage());
            throw new IllegalArgumentException("Failed to communicate with GitHub API: " + ex.getMessage());
        }
    }

    public boolean isUserOrgMember(String userAccessToken, String org) {
        if (userAccessToken == null || userAccessToken.isBlank() || org == null || org.isBlank()) {
            return false;
        }

        String uri = apiUrl + "/user/memberships/orgs/" + org;
        HttpEntity<Void> requestEntity = new HttpEntity<>(buildHeaders(userAccessToken));

        try {
            ResponseEntity<Map> response = restTemplate.exchange(
                    uri,
                    HttpMethod.GET,
                    requestEntity,
                    Map.class
            );

            if (response.getStatusCode().is2xxSuccessful() && response.getBody() != null) {
                Object state = response.getBody().get("state");
                return "active".equalsIgnoreCase(String.valueOf(state));
            }
            return false;
        } catch (HttpStatusCodeException ex) {
            log.debug("User is not an active member of organization {}: HTTP {}", org, ex.getStatusCode().value());
            return false;
        } catch (RestClientException ex) {
            log.warn("Network error checking organization membership for {}: {}", org, ex.getMessage());
            return false;
        }
    }

    private HttpHeaders buildHeaders(String accessToken) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBearerAuth(accessToken);
        headers.setAccept(List.of(MediaType.parseMediaType("application/vnd.github+json")));
        headers.set("X-GitHub-Api-Version", "2022-11-28");
        return headers;
    }

    private void validateAccessToken(String accessToken) {
        if (accessToken == null || accessToken.isBlank()) {
            throw new BadCredentialsException("GitHub access token is missing or empty. Please reconnect your account.");
        }
    }

    private void handleHttpError(String operation, HttpStatusCodeException ex) {
        HttpStatus status = HttpStatus.resolve(ex.getStatusCode().value());
        log.warn("GitHub API error during {} [HTTP {}]: {}", operation, ex.getStatusCode().value(), ex.getStatusText());

        if (status == HttpStatus.UNAUTHORIZED) {
            throw new BadCredentialsException("GitHub access token is invalid or expired. Please reconnect your account.");
        }

        if (status == HttpStatus.FORBIDDEN) {
            String rateLimitRemaining = ex.getResponseHeaders() != null ? ex.getResponseHeaders().getFirst("X-RateLimit-Remaining") : null;
            if ("0".equals(rateLimitRemaining)) {
                throw new IllegalArgumentException("GitHub API rate limit exceeded. Please try again later.");
            }
            throw new IllegalArgumentException("Access to GitHub resource is forbidden: " + ex.getStatusText());
        }

        if (status == HttpStatus.NOT_FOUND) {
            throw new ResourceNotFoundException("Repository not found or inaccessible on GitHub.");
        }

        throw new IllegalArgumentException("GitHub API error: " + ex.getStatusCode().value() + " " + ex.getStatusText());
    }
}
