package com.platform.cicd.github;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class GithubAppInstallationDto {

    private Long id;

    @JsonProperty("app_id")
    private Long appId;

    @JsonProperty("target_id")
    private Long targetId;

    @JsonProperty("target_type")
    private String targetType;

    @JsonProperty("repository_selection")
    private String repositorySelection;

    @JsonProperty("account")
    private AccountDto account;

    @JsonProperty("html_url")
    private String htmlUrl;

    public Long getAccountId() {
        if (account != null && account.getId() != null) {
            return account.getId();
        }
        return targetId;
    }

    public String getAccountLogin() {
        return account != null ? account.getLogin() : null;
    }

    public String getAccountType() {
        return account != null ? account.getType() : targetType;
    }

    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class AccountDto {
        private Long id;
        private String login;
        private String type;

        @JsonProperty("avatar_url")
        private String avatarUrl;

        @JsonProperty("html_url")
        private String htmlUrl;
    }
}

