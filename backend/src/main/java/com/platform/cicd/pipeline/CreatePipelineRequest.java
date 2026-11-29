package com.platform.cicd.pipeline;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.Map;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CreatePipelineRequest {

    private Long repositoryId;

    private Long githubRepoId;

    private Long installationId;

    @NotBlank(message = "Pipeline name is required")
    @Size(max = 100, message = "Pipeline name must not exceed 100 characters")
    private String name;

    @NotNull(message = "Trigger type is required")
    private PipelineTriggerType triggerType;

    @Size(max = 100, message = "Branch must not exceed 100 characters")
    private String branch;

    @Size(max = 64, message = "Detected technology must not exceed 64 characters")
    private String detectedTechnology;

    @Size(max = 512, message = "Install command must not exceed 512 characters")
    private String installCommand;

    @Size(max = 512, message = "Build command must not exceed 512 characters")
    private String buildCommand;

    @Size(max = 512, message = "Test command must not exceed 512 characters")
    private String testCommand;

    @Size(max = 255, message = "Dockerfile path must not exceed 255 characters")
    private String dockerfilePath;

    @Size(max = 255, message = "Docker image name must not exceed 255 characters")
    private String dockerImageName;

    @Size(max = 100, message = "Docker image tag must not exceed 100 characters")
    private String dockerImageTag;

    private Map<String, String> envVariables;

    private Boolean autoDeployEnabled;

    private Boolean requireApproval;

    private String jenkinsfilePath;
    private String jenkinsfileSource;
    private String jenkinsfileContent;
    private String dockerfileSource;
    private String dockerfileContent;
    private String dockerBuildContext;
    private String composePath;
    private String composeSource;
    private String composeContent;

    public CreatePipelineRequest(Long repositoryId, String name, PipelineTriggerType triggerType) {
        this.repositoryId = repositoryId;
        this.name = name;
        this.triggerType = triggerType;
    }

    public boolean hasExtendedConfiguration() {
        return githubRepoId != null
                || branch != null
                || detectedTechnology != null
                || installCommand != null
                || buildCommand != null
                || testCommand != null
                || dockerfilePath != null
                || dockerImageName != null
                || dockerImageTag != null
                || (envVariables != null && !envVariables.isEmpty())
                || autoDeployEnabled != null
                || requireApproval != null
                || jenkinsfilePath != null
                || jenkinsfileContent != null
                || dockerfileContent != null
                || composeContent != null;
    }
}
