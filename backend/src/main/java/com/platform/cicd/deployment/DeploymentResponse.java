package com.platform.cicd.deployment;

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
public class DeploymentResponse {

    private Long id;
    private Long buildId;
    private Integer buildNumber;
    private Long pipelineId;
    private String pipelineName;
    private String branch;
    private Long repositoryId;
    private String repositoryFullName;
    private String environmentName;
    private String deploymentMode;
    private String restartPolicy;
    private String containerId;
    private String containerName;
    private String previewSubdomain;
    private String previewUrl;
    private Integer allocatedPort;
    private Integer hostPort;
    private Integer containerPort;
    private DeploymentStatus status;
    private DeploymentHealthStatus healthStatus;
    private String healthCheckPath;
    private DeploymentApprovalStatus approvalStatus;
    private Long approvedBy;
    private Instant approvedAt;
    private String approvalComment;
    private String imageTag;
    private String dockerImageName;
    private Boolean imagePublished;
    private String errorMessage;
    private String lifecycleStageLabel;
    private Instant lastHealthCheck;
    private Instant startedAt;
    private Instant stoppedAt;
    private Instant expiresAt;
    private Instant createdAt;
    private Instant updatedAt;

    public static DeploymentResponse fromEntity(Deployment d) {
        if (d == null) return null;

        String stageLabel = resolveLifecycleLabel(d);
        String pipelineName = (d.getBuild() != null && d.getBuild().getPipeline() != null)
                ? d.getBuild().getPipeline().getName()
                : null;
        String branch = d.getBuild() != null ? d.getBuild().getBranch() : null;

        return DeploymentResponse.builder()
                .id(d.getId())
                .buildId(d.getBuild() != null ? d.getBuild().getId() : null)
                .buildNumber(d.getBuild() != null ? d.getBuild().getBuildNumber() : null)
                .pipelineId(d.getPipelineId() != null ? d.getPipelineId()
                        : (d.getBuild() != null && d.getBuild().getPipeline() != null ? d.getBuild().getPipeline().getId() : null))
                .pipelineName(pipelineName)
                .branch(branch)
                .repositoryId(d.getRepository() != null ? d.getRepository().getId() : null)
                .repositoryFullName(d.getRepository() != null ? d.getRepository().getFullName() : null)
                .environmentName(d.getEnvironmentName())
                .deploymentMode(d.getDeploymentMode())
                .restartPolicy(d.getRestartPolicy())
                .containerId(d.getContainerId())
                .containerName(d.getContainerName())
                .previewSubdomain(d.getPreviewSubdomain())
                .previewUrl(d.getPreviewUrl())
                .allocatedPort(d.getAllocatedPort())
                .hostPort(d.getAllocatedPort())
                .containerPort(d.getContainerPort())
                .status(d.getStatus())
                .healthStatus(d.getHealthStatus())
                .healthCheckPath(d.getHealthCheckPath())
                .approvalStatus(d.getApprovalStatus())
                .approvedBy(d.getApprovedBy())
                .approvedAt(d.getApprovedAt())
                .approvalComment(d.getApprovalComment())
                .imageTag(d.getImageTag())
                .dockerImageName(d.getDockerImageName())
                .imagePublished(d.getImagePublished())
                .errorMessage(d.getErrorMessage())
                .lifecycleStageLabel(stageLabel)
                .lastHealthCheck(d.getLastHealthCheck())
                .startedAt(d.getStartedAt())
                .stoppedAt(d.getStoppedAt())
                .expiresAt(d.getExpiresAt())
                .createdAt(d.getCreatedAt())
                .updatedAt(d.getUpdatedAt())
                .build();
    }

    private static String resolveLifecycleLabel(Deployment d) {
        if (d.getApprovalStatus() == DeploymentApprovalStatus.REJECTED) {
            return "Deployment Rejected";
        }
        if (d.getStatus() == DeploymentStatus.RUNNING) {
            return "Running & Healthy";
        }
        if (d.getStatus() == DeploymentStatus.FAILED) {
            return "Deployment Failed";
        }
        if (d.getStatus() == DeploymentStatus.STOPPED) {
            return "Stopped";
        }
        if (d.getStatus() == DeploymentStatus.TERMINATED) {
            return "Terminated";
        }
        if (d.getStatus() == DeploymentStatus.HEALTH_CHECKING) {
            return "Verifying Health";
        }
        if (d.getStatus() == DeploymentStatus.DEPLOYING || d.getStatus() == DeploymentStatus.STARTING) {
            return "Deploying Container";
        }
        if (d.getStatus() == DeploymentStatus.IMAGE_PREPARATION) {
            return "Preparing Image";
        }
        if (d.getStatus() == DeploymentStatus.VALIDATING) {
            return "Validating Configuration";
        }
        if (d.getApprovalStatus() == DeploymentApprovalStatus.PENDING) {
            return "Pending Approval";
        }
        return d.getStatus() != null ? d.getStatus().name() : "UNKNOWN";
    }
}

