package com.platform.cicd.github;

import com.platform.cicd.security.CustomUserDetails;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/api/github/app")
@RequiredArgsConstructor
public class GithubAppController {

    private final GithubAppService githubAppService;

    @GetMapping("/info")
    public ResponseEntity<GithubAppInfoDto> getAppInfo() {
        return ResponseEntity.ok(githubAppService.getAppInfo());
    }

    @GetMapping("/installations")
    public ResponseEntity<List<GithubAppInstallationDto>> getUserInstallations(
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        List<GithubAppInstallationDto> installations = githubAppService.getUserInstallations(principal.getId());
        return ResponseEntity.ok(installations);
    }

    @GetMapping("/installations/{installationId}/repositories")
    public ResponseEntity<GithubInstallationRepositoriesResponse> getInstallationRepositories(
            @PathVariable("installationId") Long installationId,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "per_page", defaultValue = "30") int perPage,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        GithubInstallationRepositoriesResponse response = githubAppService.getInstallationRepositories(
                principal.getId(),
                installationId,
                page,
                perPage
        );
        return ResponseEntity.ok(response);
    }

    private void requireAuthenticatedPrincipal(CustomUserDetails principal) {
        if (principal == null || principal.getId() == null) {
            throw new BadCredentialsException("Authentication required to access GitHub App installations");
        }
    }
}

