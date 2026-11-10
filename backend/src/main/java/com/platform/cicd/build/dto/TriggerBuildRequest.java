package com.platform.cicd.build.dto;

import jakarta.validation.constraints.NotNull;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Request payload for triggering a pipeline build.
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class TriggerBuildRequest {

    @NotNull(message = "Pipeline ID is required")
    private Long pipelineId;

    private String branch;

    private String commitHash;

    private String commitMessage;

    private String commitAuthor;
}

