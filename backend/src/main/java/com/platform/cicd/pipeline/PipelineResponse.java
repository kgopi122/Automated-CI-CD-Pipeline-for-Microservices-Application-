package com.platform.cicd.pipeline;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PipelineResponse {

    private Long id;
    private Long repositoryId;
    private String repositoryFullName;
    private String name;
    private String branch;
    private String detectedTechnology;
    private String installCommand;
    private String buildCommand;
    private String testCommand;
    private String dockerfilePath;
    private String dockerImageName;
    private String dockerImageTag;
    private Boolean hasEnvVariables;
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
    private PipelineTriggerType triggerType;
    private PipelineStatus status;
    private Instant lastRunAt;
    private Instant createdAt;
    private Instant updatedAt;

    public static PipelineResponse fromEntity(Pipeline pipeline) {
        if (pipeline == null) return null;

        return PipelineResponse.builder()
                .id(pipeline.getId())
                .repositoryId(pipeline.getRepository() != null ? pipeline.getRepository().getId() : null)
                .repositoryFullName(pipeline.getRepository() != null ? pipeline.getRepository().getFullName() : null)
                .name(pipeline.getName())
                .branch(pipeline.getBranch())
                .detectedTechnology(pipeline.getDetectedTechnology())
                .installCommand(pipeline.getInstallCommand())
                .buildCommand(pipeline.getBuildCommand())
                .testCommand(pipeline.getTestCommand())
                .dockerfilePath(pipeline.getDockerfilePath())
                .dockerImageName(pipeline.getDockerImageName())
                .dockerImageTag(pipeline.getDockerImageTag())
                .hasEnvVariables(pipeline.getEnvVariablesEncrypted() != null && !pipeline.getEnvVariablesEncrypted().isBlank())
                .autoDeployEnabled(pipeline.getAutoDeployEnabled())
                .requireApproval(pipeline.getRequireApproval())
                .jenkinsfilePath(pipeline.getJenkinsfilePath())
                .jenkinsfileSource(pipeline.getJenkinsfileSource())
                .jenkinsfileContent(pipeline.getJenkinsfileContent())
                .dockerfileSource(pipeline.getDockerfileSource())
                .dockerfileContent(pipeline.getDockerfileContent())
                .dockerBuildContext(pipeline.getDockerBuildContext())
                .composePath(pipeline.getComposePath())
                .composeSource(pipeline.getComposeSource())
                .composeContent(pipeline.getComposeContent())
                .triggerType(pipeline.getTriggerType())
                .status(pipeline.getStatus())
                .lastRunAt(pipeline.getLastRunAt())
                .createdAt(pipeline.getCreatedAt())
                .updatedAt(pipeline.getUpdatedAt())
                .build();
    }
}
