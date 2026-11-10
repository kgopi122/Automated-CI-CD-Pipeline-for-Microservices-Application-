package com.platform.cicd.github;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class GithubWebhookPayload {

    private String action;
    private String ref;
    private String before;
    private String after;
    private Boolean deleted;
    private Boolean forced;

    private GithubWebhookRepository repository;
    private GithubWebhookSender sender;

    @JsonProperty("pull_request")
    private GithubWebhookPullRequest pullRequest;

    private GithubWebhookInstallation installation;

    private String zen;

    @JsonProperty("hook_id")
    private Long hookId;

    private List<GithubWebhookCommit> commits;

    @JsonProperty("head_commit")
    private GithubWebhookCommit headCommit;
}

