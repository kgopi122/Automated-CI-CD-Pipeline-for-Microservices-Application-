package com.platform.cicd.github;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class GithubWebhookPullRequest {

    private Long id;
    private Integer number;
    private String state;
    private String title;
    private Boolean draft;
    private Boolean merged;

    private GithubWebhookPullRequestBranch head;
    private GithubWebhookPullRequestBranch base;

    private GithubWebhookSender user;
}

