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
import org.springframework.web.util.UriUtils;

import java.nio.charset.StandardCharsets;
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

    public List<GithubRepoDto> getPublicUserRepositories(String githubUsername, int page, int perPage) {
        if (githubUsername == null || githubUsername.isBlank()) {
            return Collections.emptyList();
        }
        int validPage = Math.max(page, 1);
        int validPerPage = (perPage > 0 && perPage <= 100) ? perPage : 30;
        String encodedUser = UriUtils.encodePathSegment(githubUsername.trim(), StandardCharsets.UTF_8);

        String uri = UriComponentsBuilder.fromHttpUrl(apiUrl + "/users/" + encodedUser + "/repos")
                .queryParam("page", validPage)
                .queryParam("per_page", validPerPage)
                .queryParam("sort", "updated")
                .queryParam("direction", "desc")
                .toUriString();

        try {
            ResponseEntity<GithubRepoDto[]> response = restTemplate.exchange(
                    uri,
                    HttpMethod.GET,
                    new HttpEntity<>(buildOptionalHeaders(null)),
                    GithubRepoDto[].class
            );
            GithubRepoDto[] body = response.getBody();
            return body != null ? Arrays.asList(body) : Collections.emptyList();
        } catch (Exception ex) {
            log.warn("Could not fetch public repositories for GitHub user [{}]: {}", githubUsername, ex.getMessage());
            return Collections.emptyList();
        }
    }

    public GithubRepoDto getRepositoryById(String accessToken, Long githubRepoId) {
        if (githubRepoId == null) {
            throw new IllegalArgumentException("GitHub repository ID must not be null");
        }

        String uri = apiUrl + "/repositories/" + githubRepoId;
        HttpEntity<Void> requestEntity = new HttpEntity<>(buildOptionalHeaders(accessToken));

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

    @SuppressWarnings("unchecked")
    public List<String> getRepositoryBranches(String accessToken, String owner, String repo) {
        if (owner == null || owner.isBlank() || repo == null || repo.isBlank()) {
            return Collections.emptyList();
        }

        List<String> allBranches = new java.util.ArrayList<>();
        int maxPages = 10;
        for (int page = 1; page <= maxPages; page++) {
            String uri = UriComponentsBuilder.fromHttpUrl(apiUrl + "/repos/" + owner + "/" + repo + "/branches")
                    .queryParam("per_page", 100)
                    .queryParam("page", page)
                    .toUriString();
            HttpEntity<Void> requestEntity = new HttpEntity<>(buildOptionalHeaders(accessToken));

            try {
                ResponseEntity<List> response = restTemplate.exchange(uri, HttpMethod.GET, requestEntity, List.class);
                List<Map<String, Object>> body = response.getBody();
                if (body == null || body.isEmpty()) {
                    break;
                }
                List<String> pageBranches = body.stream()
                        .map(item -> item.get("name"))
                        .filter(name -> name instanceof String && !((String) name).isBlank())
                        .map(String.class::cast)
                        .toList();
                allBranches.addAll(pageBranches);
                if (body.size() < 100) {
                    break;
                }
            } catch (HttpStatusCodeException ex) {
                if (ex.getStatusCode().value() == 401) {
                    throw new BadCredentialsException("GitHub access token is invalid or expired. Please reconnect your account.");
                }
                log.warn("Failed to list branches for {}/{} (page {}): HTTP {}", owner, repo, page, ex.getStatusCode().value());
                handleHttpError("list branches for " + owner + "/" + repo, ex);
            } catch (RestClientException ex) {
                log.warn("Network error listing branches for {}/{} (page {}): {}", owner, repo, page, ex.getMessage());
                throw new IllegalArgumentException("GitHub API unavailable while retrieving branches: " + ex.getMessage(), ex);
            }
        }
        log.info("GitHub branch API succeeded for {}/{}: retrieved {} branch(es)", owner, repo, allBranches.size());
        return allBranches;
    }

    public record TreeFetchResult(List<String> paths, boolean truncated) {}

    public record CommitSummary(String sha, String message) {}

    @SuppressWarnings("unchecked")
    public List<String> getRepositoryTreePaths(String accessToken, String owner, String repo, String branch) {
        return getRepositoryTreeResult(accessToken, owner, repo, branch).paths();
    }

    @SuppressWarnings("unchecked")
    public TreeFetchResult getRepositoryTreeResult(String accessToken, String owner, String repo, String branch) {
        if (owner == null || owner.isBlank() || repo == null || repo.isBlank()) {
            return new TreeFetchResult(Collections.emptyList(), false);
        }
        String ref = (branch != null && !branch.isBlank()) ? branch.trim() : "HEAD";
        String encodedRef = org.springframework.web.util.UriUtils.encodePath(ref, StandardCharsets.UTF_8);
        String uri = UriComponentsBuilder.fromHttpUrl(apiUrl + "/repos/" + owner + "/" + repo + "/git/trees/" + encodedRef)
                .queryParam("recursive", "1")
                .toUriString();
        HttpEntity<Void> requestEntity = new HttpEntity<>(buildOptionalHeaders(accessToken));

        try {
            ResponseEntity<Map> response = restTemplate.exchange(uri, HttpMethod.GET, requestEntity, Map.class);
            Map<String, Object> body = response.getBody();
            if (body != null && body.get("tree") instanceof List<?> treeList) {
                boolean truncated = Boolean.TRUE.equals(body.get("truncated"));
                List<String> paths = treeList.stream()
                        .filter(Map.class::isInstance)
                        .map(Map.class::cast)
                        .filter(entry -> "blob".equals(entry.get("type")))
                        .map(entry -> entry.get("path"))
                        .filter(p -> p instanceof String && !((String) p).isBlank())
                        .map(String.class::cast)
                        .limit(500)
                        .toList();
                if (truncated) {
                    log.warn("GitHub recursive tree was truncated for {}/{}@{}; augmenting via contents fallback", owner, repo, ref);
                    java.util.LinkedHashSet<String> merged = new java.util.LinkedHashSet<>(paths);
                    merged.addAll(fetchContentsFallback(accessToken, owner, repo, branch));
                    return new TreeFetchResult(new java.util.ArrayList<>(merged), true);
                }
                if (!paths.isEmpty()) {
                    return new TreeFetchResult(paths, false);
                }
            }
        } catch (Exception ex) {
            log.debug("Recursive tree fetch failed for {}/{}@{}, falling back to root contents: {}", owner, repo, ref, ex.getMessage());
        }
        return new TreeFetchResult(getRepositoryRootFiles(accessToken, owner, repo, branch), false);
    }

    @SuppressWarnings("unchecked")
    private List<String> fetchContentsFallback(String accessToken, String owner, String repo, String branch) {
        List<String> discovered = new java.util.ArrayList<>();
        try {
            UriComponentsBuilder rootUri = UriComponentsBuilder.fromHttpUrl(apiUrl + "/repos/" + owner + "/" + repo + "/contents/");
            if (branch != null && !branch.isBlank()) {
                rootUri.queryParam("ref", branch.trim());
            }
            ResponseEntity<List> rootResp = restTemplate.exchange(rootUri.toUriString(), HttpMethod.GET, new HttpEntity<>(buildOptionalHeaders(accessToken)), List.class);
            List<Map<String, Object>> items = rootResp.getBody();
            if (items == null) return discovered;
            int dirsVisited = 0;
            for (Map<String, Object> item : items) {
                String type = String.valueOf(item.get("type"));
                String path = item.get("path") != null ? String.valueOf(item.get("path")) : null;
                if (path == null) continue;
                if ("file".equals(type)) {
                    discovered.add(path);
                } else if ("dir".equals(type) && dirsVisited < 15) {
                    dirsVisited++;
                    UriComponentsBuilder subUri = UriComponentsBuilder.fromHttpUrl(apiUrl + "/repos/" + owner + "/" + repo + "/contents/" + path);
                    if (branch != null && !branch.isBlank()) subUri.queryParam("ref", branch.trim());
                    try {
                        ResponseEntity<List> subResp = restTemplate.exchange(subUri.toUriString(), HttpMethod.GET, new HttpEntity<>(buildOptionalHeaders(accessToken)), List.class);
                        if (subResp.getBody() != null) {
                            for (Object subObj : subResp.getBody()) {
                                if (subObj instanceof Map<?, ?> subMap && subMap.get("path") != null) {
                                    discovered.add(String.valueOf(subMap.get("path")));
                                }
                            }
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return discovered;
    }

    @SuppressWarnings("unchecked")
    public Optional<CommitSummary> getLatestCommit(String accessToken, String owner, String repo, String branch) {
        if (owner == null || owner.isBlank() || repo == null || repo.isBlank() || branch == null || branch.isBlank()) {
            return Optional.empty();
        }
        String encodedRef = org.springframework.web.util.UriUtils.encodePath(branch.trim(), StandardCharsets.UTF_8);
        String uri = apiUrl + "/repos/" + owner + "/" + repo + "/commits/" + encodedRef;
        try {
            ResponseEntity<Map> response = restTemplate.exchange(uri, HttpMethod.GET, new HttpEntity<>(buildOptionalHeaders(accessToken)), Map.class);
            Map<String, Object> body = response.getBody();
            if (body == null) return Optional.empty();
            String sha = body.get("sha") != null ? String.valueOf(body.get("sha")) : null;
            String message = null;
            if (body.get("commit") instanceof Map<?, ?> commitMap && commitMap.get("message") != null) {
                String fullMsg = String.valueOf(commitMap.get("message"));
                int nl = fullMsg.indexOf('\n');
                message = nl > 0 ? fullMsg.substring(0, nl) : fullMsg;
            }
            if (sha != null) {
                return Optional.of(new CommitSummary(sha, message));
            }
        } catch (Exception ex) {
            log.debug("Could not fetch latest commit for {}/{}@{}: {}", owner, repo, branch, ex.getMessage());
        }
        return Optional.empty();
    }

    @SuppressWarnings("unchecked")
    public List<String> getRepositoryRootFiles(String accessToken, String owner, String repo, String branch) {
        if (owner == null || owner.isBlank() || repo == null || repo.isBlank()) {
            return Collections.emptyList();
        }

        UriComponentsBuilder builder = UriComponentsBuilder.fromHttpUrl(apiUrl + "/repos/" + owner + "/" + repo + "/contents/");
        if (branch != null && !branch.isBlank()) {
            builder.queryParam("ref", branch.trim());
        }
        HttpEntity<Void> requestEntity = new HttpEntity<>(buildOptionalHeaders(accessToken));

        try {
            ResponseEntity<List> response = restTemplate.exchange(builder.toUriString(), HttpMethod.GET, requestEntity, List.class);
            List<Map<String, Object>> body = response.getBody();
            if (body == null) {
                return Collections.emptyList();
            }
            return body.stream()
                    .map(item -> item.get("name"))
                    .filter(name -> name instanceof String && !((String) name).isBlank())
                    .map(String.class::cast)
                    .toList();
        } catch (HttpStatusCodeException ex) {
            log.warn("Failed to inspect root files for {}/{}: HTTP {}", owner, repo, ex.getStatusCode().value());
            return Collections.emptyList();
        } catch (RestClientException ex) {
            log.warn("Network error inspecting root files for {}/{}: {}", owner, repo, ex.getMessage());
            return Collections.emptyList();
        }
    }

    @SuppressWarnings("unchecked")
    public Optional<String> getRepositoryFileContent(String accessToken, String owner, String repo, String path, String branch) {
        if (owner == null || owner.isBlank() || repo == null || repo.isBlank() || path == null || path.isBlank()) {
            return Optional.empty();
        }

        UriComponentsBuilder builder = UriComponentsBuilder.fromHttpUrl(apiUrl + "/repos/" + owner + "/" + repo + "/contents/" + path);
        if (branch != null && !branch.isBlank()) {
            builder.queryParam("ref", branch.trim());
        }
        HttpEntity<Void> requestEntity = new HttpEntity<>(buildOptionalHeaders(accessToken));

        try {
            ResponseEntity<Map> response = restTemplate.exchange(builder.toUriString(), HttpMethod.GET, requestEntity, Map.class);
            Map<String, Object> body = response.getBody();
            if (body == null || !(body.get("content") instanceof String encoded)) {
                return Optional.empty();
            }
            String cleanBase64 = encoded.replaceAll("\\s+", "");
            byte[] decoded = java.util.Base64.getDecoder().decode(cleanBase64);
            return Optional.of(new String(decoded, java.nio.charset.StandardCharsets.UTF_8));
        } catch (Exception ex) {
            log.debug("Could not fetch file {}/{}/{} on branch {}: {}", owner, repo, path, branch, ex.getMessage());
            return Optional.empty();
        }
    }

    @SuppressWarnings("unchecked")
    public Optional<Long> registerRepositoryWebhook(String accessToken, String owner, String repo, String webhookUrl, String secret) {
        validateAccessToken(accessToken);
        if (owner == null || owner.isBlank() || repo == null || repo.isBlank() || webhookUrl == null || webhookUrl.isBlank()) {
            return Optional.empty();
        }
        String uri = apiUrl + "/repos/" + owner + "/" + repo + "/hooks";
        HttpHeaders headers = buildHeaders(accessToken);
        headers.setContentType(MediaType.APPLICATION_JSON);

        Map<String, Object> config = new java.util.HashMap<>();
        config.put("url", webhookUrl);
        config.put("content_type", "json");
        config.put("insecure_ssl", "0");
        if (secret != null && !secret.isBlank()) {
            config.put("secret", secret);
        }

        Map<String, Object> payload = Map.of(
                "name", "web",
                "active", true,
                "events", List.of("push", "pull_request"),
                "config", config
        );

        try {
            ResponseEntity<Map> response = restTemplate.postForEntity(uri, new HttpEntity<>(payload, headers), Map.class);
            Map<String, Object> body = response.getBody();
            if (body != null && body.get("id") instanceof Number num) {
                return Optional.of(num.longValue());
            }
            return Optional.empty();
        } catch (Exception ex) {
            log.warn("Could not register GitHub webhook for {}/{} (non-fatal if localhost or insufficient hook scope): {}", owner, repo, ex.getMessage());
            return Optional.empty();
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

    private HttpHeaders buildOptionalHeaders(String accessToken) {
        HttpHeaders headers = new HttpHeaders();
        if (accessToken != null && !accessToken.isBlank()) {
            headers.setBearerAuth(accessToken);
        }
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

        if (status == HttpStatus.CONFLICT) {
            throw new IllegalStateException("GitHub repository is empty (no commits yet).");
        }

        if (status == HttpStatus.UNPROCESSABLE_ENTITY) {
            throw new IllegalArgumentException("GitHub API rejected the request (422 Unprocessable Entity): " + ex.getStatusText());
        }

        if (ex.getStatusCode().is5xxServerError()) {
            throw new IllegalArgumentException("GitHub API server error (" + ex.getStatusCode().value() + "). Please try again.");
        }

        throw new IllegalArgumentException("GitHub API error: " + ex.getStatusCode().value() + " " + ex.getStatusText());
    }
}
