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
}

