package com.platform.cicd.github;

import jakarta.validation.constraints.NotNull;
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
public class LinkRepositoryRequest {

    @NotNull(message = "GitHub repository ID is required")
    private Long githubRepoId;

    private Long installationId;
    private String ownerName;
    private String repoName;
    private String fullName;
}

