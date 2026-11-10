package com.platform.cicd.auth;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ConnectedGithubAccountResponse {

    private Long id;
    private Long userId;
    private String githubUserId;
    private String githubUsername;
    private String avatarUrl;
    private String email;
    private String tokenScope;
    private Instant linkedAt;

    public static ConnectedGithubAccountResponse fromEntity(ConnectedGithubAccount account, String avatarUrl, String email) {
        if (account == null) {
            return null;
        }
        return ConnectedGithubAccountResponse.builder()
                .id(account.getId())
                .userId(account.getUser() != null ? account.getUser().getId() : null)
                .githubUserId(account.getGithubUserId())
                .githubUsername(account.getGithubUsername())
                .avatarUrl(avatarUrl)
                .email(email)
                .tokenScope(account.getTokenScope())
                .linkedAt(account.getCreatedAt() != null ? account.getCreatedAt() : Instant.now())
                .build();
    }
}

