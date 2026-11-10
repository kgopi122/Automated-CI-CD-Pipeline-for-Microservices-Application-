package com.platform.cicd.auth;

import com.platform.cicd.security.CustomUserDetails;
import com.platform.cicd.user.User;
import com.platform.cicd.user.UserService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth/github")
@RequiredArgsConstructor
public class GithubOAuthController {

    private final GithubOAuthService githubOAuthService;
    private final GithubAccountService githubAccountService;
    private final UserService userService;

    @GetMapping("/connect")
    public ResponseEntity<GithubConnectResponse> initiateConnect(@AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        GithubConnectResponse response = githubOAuthService.initiateAuthorization(principal.getId());
        return ResponseEntity.ok(response);
    }

    @GetMapping("/callback")
    public ResponseEntity<ConnectedGithubAccountResponse> handleGetCallback(
            @RequestParam(value = "code", required = false) String code,
            @RequestParam(value = "state", required = false) String state,
            @RequestParam(value = "error", required = false) String error,
            @RequestParam(value = "error_description", required = false) String errorDescription,
            @AuthenticationPrincipal CustomUserDetails principal) {
        Long currentUserId = principal != null ? principal.getId() : null;
        ConnectedGithubAccountResponse response = githubOAuthService.handleCallback(
                code,
                state,
                error,
                errorDescription,
                currentUserId
        );
        return ResponseEntity.ok(response);
    }

    @PostMapping("/callback")
    public ResponseEntity<ConnectedGithubAccountResponse> handlePostCallback(
            @RequestBody GithubCallbackRequest request,
            @AuthenticationPrincipal CustomUserDetails principal) {
        Long currentUserId = principal != null ? principal.getId() : null;
        ConnectedGithubAccountResponse response = githubOAuthService.handleCallback(
                request.getCode(),
                request.getState(),
                request.getError(),
                request.getErrorDescription(),
                currentUserId
        );
        return ResponseEntity.ok(response);
    }

    @GetMapping("/status")
    public ResponseEntity<ConnectedGithubAccountResponse> getConnectionStatus(
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);

        ConnectedGithubAccount account = githubAccountService.getAccount(principal.getId());
        User user = userService.getUserById(principal.getId());

        ConnectedGithubAccountResponse response = ConnectedGithubAccountResponse.fromEntity(
                account,
                user.getAvatarUrl(),
                user.getEmail()
        );
        return ResponseEntity.ok(response);
    }

    @DeleteMapping("/disconnect")
    public ResponseEntity<Void> disconnectAccount(@AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        githubAccountService.disconnectAccount(principal.getId());
        return ResponseEntity.noContent().build();
    }

    private void requireAuthenticatedPrincipal(CustomUserDetails principal) {
        if (principal == null || principal.getId() == null) {
            throw new BadCredentialsException("Authentication required to access GitHub OAuth services");
        }
    }
}

