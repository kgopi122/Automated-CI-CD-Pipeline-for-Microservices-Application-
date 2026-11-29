package com.platform.cicd.github;

import com.platform.cicd.common.ResourceNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class GithubApiClientTest {

    @Mock
    private RestTemplate restTemplate;

    private GithubApiClient githubApiClient;

    private static final String API_URL = "https://api.github.com";

    @BeforeEach
    void setUp() {
        githubApiClient = new GithubApiClient(API_URL, restTemplate);
    }

    @Test
    @DisplayName("Should successfully discover user repositories with pagination")
    void testGetUserRepositoriesSuccess() {
        GithubRepoDto repo1 = GithubRepoDto.builder().id(101L).name("repo-1").fullName("user/repo-1").isPrivate(false).build();
        GithubRepoDto repo2 = GithubRepoDto.builder().id(102L).name("repo-2").fullName("user/repo-2").isPrivate(true).build();
        GithubRepoDto[] reposArray = new GithubRepoDto[]{repo1, repo2};

        when(restTemplate.exchange(
                contains("/user/repos"),
                eq(HttpMethod.GET),
                any(HttpEntity.class),
                eq(GithubRepoDto[].class)
        )).thenReturn(new ResponseEntity<>(reposArray, HttpStatus.OK));

        List<GithubRepoDto> result = githubApiClient.getUserRepositories("valid-token", 1, 30);

        assertNotNull(result);
        assertEquals(2, result.size());
        assertEquals("repo-1", result.get(0).getName());
        assertEquals("repo-2", result.get(1).getName());
    }

    @Test
    @DisplayName("Should successfully get repository by ID")
    void testGetRepositoryByIdSuccess() {
        GithubRepoDto repo = GithubRepoDto.builder().id(555L).name("demo-app").fullName("org/demo-app").defaultBranch("main").build();

        when(restTemplate.exchange(
                eq(API_URL + "/repositories/555"),
                eq(HttpMethod.GET),
                any(HttpEntity.class),
                eq(GithubRepoDto.class)
        )).thenReturn(new ResponseEntity<>(repo, HttpStatus.OK));

        GithubRepoDto result = githubApiClient.getRepositoryById("valid-token", 555L);

        assertNotNull(result);
        assertEquals(555L, result.getId());
        assertEquals("demo-app", result.getName());
    }

    @Test
    @DisplayName("Should translate 401 Unauthorized to BadCredentialsException")
    void testUnauthorizedTokenThrowsBadCredentials() {
        HttpClientErrorException unauthorized = HttpClientErrorException.create(
                HttpStatus.UNAUTHORIZED, "Unauthorized", HttpHeaders.EMPTY, new byte[0], null
        );

        when(restTemplate.exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class), eq(GithubRepoDto[].class)))
                .thenThrow(unauthorized);

        BadCredentialsException ex = assertThrows(
                BadCredentialsException.class,
                () -> githubApiClient.getUserRepositories("expired-token", 1, 30)
        );

        assertTrue(ex.getMessage().contains("invalid or expired"));
    }

    @Test
    @DisplayName("Should translate 403 rate limit to rate limit error message")
    void testRateLimitExceededThrowsException() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-RateLimit-Remaining", "0");
        HttpClientErrorException forbidden = HttpClientErrorException.create(
                HttpStatus.FORBIDDEN, "Forbidden", headers, new byte[0], null
        );

        when(restTemplate.exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class), eq(GithubRepoDto[].class)))
                .thenThrow(forbidden);

        IllegalArgumentException ex = assertThrows(
                IllegalArgumentException.class,
                () -> githubApiClient.getUserRepositories("token", 1, 30)
        );

        assertTrue(ex.getMessage().contains("rate limit"));
    }

    @Test
    @DisplayName("Should translate 404 Not Found to ResourceNotFoundException")
    void testNotFoundRepositoryThrowsResourceNotFound() {
        HttpClientErrorException notFound = HttpClientErrorException.create(
                HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, new byte[0], null
        );

        when(restTemplate.exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class), eq(GithubRepoDto.class)))
                .thenThrow(notFound);

        assertThrows(
                ResourceNotFoundException.class,
                () -> githubApiClient.getRepositoryById("token", 99999L)
        );
    }

    @Test
    @DisplayName("Should reject request when access token is missing or empty")
    void testMissingAccessTokenThrowsBadCredentials() {
        assertThrows(BadCredentialsException.class, () -> githubApiClient.getUserRepositories(null, 1, 30));
        assertThrows(BadCredentialsException.class, () -> githubApiClient.getUserRepositories("", 1, 30));
    }

    @Test
    @DisplayName("Should parse GitHub branches JSON array and paginate across pages without OAuth for public repo")
    void testGetRepositoryBranchesJsonArrayAndPagination() {
        RestTemplate realRestTemplate = new RestTemplate();
        org.springframework.test.web.client.MockRestServiceServer server =
                org.springframework.test.web.client.MockRestServiceServer.createServer(realRestTemplate);
        GithubApiClient client = new GithubApiClient("https://api.github.com", realRestTemplate);

        StringBuilder page1 = new StringBuilder("[");
        for (int i = 1; i <= 100; i++) {
            if (i > 1) page1.append(",");
            page1.append("{\"name\":\"branch-").append(i).append("\"}");
        }
        page1.append("]");

        server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo(
                        "https://api.github.com/repos/kgopi122/demo/branches?per_page=100&page=1"))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(
                        page1.toString(), org.springframework.http.MediaType.APPLICATION_JSON));

        server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo(
                        "https://api.github.com/repos/kgopi122/demo/branches?per_page=100&page=2"))
                .andRespond(org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess(
                        "[{\"name\":\"main\"},{\"name\":\"feature/payments\"}]", org.springframework.http.MediaType.APPLICATION_JSON));

        List<String> branches = client.getRepositoryBranches(null, "kgopi122", "demo");
        assertEquals(102, branches.size());
        assertTrue(branches.contains("main"));
        assertTrue(branches.contains("feature/payments"));
        server.verify();
    }

    @Test
    @DisplayName("Should throw rate limit error instead of empty list on HTTP 403 with X-RateLimit-Remaining: 0")
    void testGetRepositoryBranchesRateLimitThrows() {
        HttpHeaders headers = new HttpHeaders();
        headers.set("X-RateLimit-Remaining", "0");
        HttpClientErrorException forbidden = HttpClientErrorException.create(
                HttpStatus.FORBIDDEN, "rate limit exceeded", headers, new byte[0], null
        );
        when(restTemplate.exchange(anyString(), eq(HttpMethod.GET), any(HttpEntity.class), eq(List.class)))
                .thenThrow(forbidden);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> githubApiClient.getRepositoryBranches(null, "kgopi122", "demo"));
        assertTrue(ex.getMessage().toLowerCase().contains("rate limit"));
    }
}

