package com.platform.cicd.github;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.List;

@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class GithubRepoPageResponse {

    private int page;
    private int perPage;
    private int totalReturned;
    private List<GithubRepoDto> repositories;
    private Boolean oauthTokenExpired;
    private String warning;
}

