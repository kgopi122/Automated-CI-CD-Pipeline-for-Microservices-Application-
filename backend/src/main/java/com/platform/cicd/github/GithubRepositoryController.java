package com.platform.cicd.github;

import com.platform.cicd.pipeline.ProjectDetectionResponse;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.security.CustomUserDetails;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/github/repositories")
@RequiredArgsConstructor
public class GithubRepositoryController {

    private final GithubRepositoryService githubRepositoryService;

    @GetMapping
    public ResponseEntity<GithubRepoPageResponse> discoverRepositories(
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "per_page", defaultValue = "30") int perPage,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        GithubRepoPageResponse response = githubRepositoryService.discoverRepositories(principal.getId(), page, perPage);
        return ResponseEntity.ok(response);
    }

    @PostMapping("/link")
    public ResponseEntity<Repository> linkRepository(
            @Valid @RequestBody LinkRepositoryRequest request,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        Repository linked = githubRepositoryService.linkRepository(principal.getId(), request);
        return ResponseEntity.status(HttpStatus.CREATED).body(linked);
    }

    @GetMapping("/linked")
    public ResponseEntity<List<Repository>> getLinkedRepositories(
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        List<Repository> linkedRepos = githubRepositoryService.getLinkedRepositories(principal.getId());
        return ResponseEntity.ok(linkedRepos);
    }

    @PostMapping("/{repoId}/sync")
    public ResponseEntity<Repository> syncRepository(
            @PathVariable("repoId") Long repoId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        Repository synced = githubRepositoryService.syncRepository(principal.getId(), repoId);
        return ResponseEntity.ok(synced);
    }

    @PostMapping("/sync-all")
    public ResponseEntity<List<Repository>> syncAllRepositories(
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        List<Repository> synced = githubRepositoryService.syncAllRepositories(principal.getId());
        return ResponseEntity.ok(synced);
    }

    @DeleteMapping("/{repoId}")
    public ResponseEntity<Void> unlinkRepository(
            @PathVariable("repoId") Long repoId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        githubRepositoryService.unlinkRepository(principal.getId(), repoId);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/{githubRepoId}/branches")
    public ResponseEntity<List<String>> getRepositoryBranches(
            @PathVariable("githubRepoId") Long githubRepoId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        return ResponseEntity.ok(githubRepositoryService.getRepositoryBranches(principal.getId(), githubRepoId));
    }

    @GetMapping("/{githubRepoId}/detect-stack")
    public ResponseEntity<ProjectDetectionResponse> detectProjectStack(
            @PathVariable("githubRepoId") Long githubRepoId,
            @RequestParam(value = "branch", required = false) String branch,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        return ResponseEntity.ok(githubRepositoryService.detectProjectStack(principal.getId(), githubRepoId, branch));
    }

    private void requireAuthenticatedPrincipal(CustomUserDetails principal) {
        if (principal == null || principal.getId() == null) {
            throw new BadCredentialsException("Authentication required to access GitHub repositories");
        }
    }
}

