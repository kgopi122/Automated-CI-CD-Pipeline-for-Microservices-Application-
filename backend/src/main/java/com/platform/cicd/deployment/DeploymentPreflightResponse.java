package com.platform.cicd.deployment;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.time.Instant;
import java.util.List;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DeploymentPreflightResponse {
    private Long buildId;
    private Integer buildNumber;
    private Long pipelineId;
    private String pipelineName;
    private Long repositoryId;
    private String repositoryFullName;
    private String branch;
    private String buildStatus;
    private Instant buildCompletedAt;

    private boolean dockerConnected;
    private String imageTag;
    private boolean imageExists;
    private String imageAvailabilityState;
    private boolean transferRequired;
    private boolean jenkinsDindConfigured;
    private boolean dockerBuildStageSucceeded;
    private String imageId;
    private String imageDigest;
    private Long imageSizeBytes;

    private Integer detectedContainerPort;
    private Integer suggestedHostPort;
    private boolean hostPortAvailable;
    private String suggestedContainerName;
    private boolean composeDetected;
    private List<String> pipelineEnvKeys;

    private boolean eligibleForDeploy;
    private String ineligibilityReason;
    private String architectureType;
    private String targetNetwork;
    private List<String> requiredUpstreamServices;
    private List<String> missingUpstreamServices;
    private List<AvailableImageOption> availableImages;

    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AvailableImageOption {
        private String imageTag;
        private String imageId;
        private String imageDigest;
        private Long imageSizeBytes;
        private String availabilityState;
        private boolean transferRequired;
        private Integer detectedContainerPort;
    }
}
