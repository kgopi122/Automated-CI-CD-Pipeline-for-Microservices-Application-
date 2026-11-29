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
public class GithubRepoDto {

    private Long id;
    private String name;

    @JsonProperty("full_name")
    private String fullName;

    @JsonProperty("owner")
    private GithubOwnerDto owner;

    private String ownerName;

    private String description;

    @JsonProperty("private")
    private Boolean isPrivate;

    @JsonProperty("default_branch")
    @Builder.Default
    private String defaultBranch = "main";

    @JsonProperty("clone_url")
    private String cloneUrl;

    @JsonProperty("html_url")
    private String htmlUrl;

    private String language;

    @JsonProperty("updated_at")
    private String updatedAt;

    @JsonProperty("pushed_at")
    private String pushedAt;

    private Boolean isLinked;

    public String getOwnerName() {
        if (owner != null && owner.getLogin() != null) {
            return owner.getLogin();
        }
        return ownerName;
    }

    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class GithubOwnerDto {
        private Long id;
        private String login;

        @JsonProperty("avatar_url")
        private String avatarUrl;
    }
}

