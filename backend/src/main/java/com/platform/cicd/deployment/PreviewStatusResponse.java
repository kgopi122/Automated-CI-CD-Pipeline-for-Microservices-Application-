package com.platform.cicd.deployment;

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
public class PreviewStatusResponse {
    private Long deploymentId;
    private String containerName;
    private String containerStatus;
    private Integer restartCount;
    private Integer exitCode;
    private String nginxStatus;
    private DeploymentHealthStatus internalHealth;
    private boolean hostPortPublished;
    private Integer publishedHostPort;
    private Integer containerPort;
    private boolean tcpReachable;
    private boolean externalHttpReachable;
    private Integer httpStatusCode;
    private boolean previewAvailable;
    private String previewUrl;
    private String diagnosticMessage;
    private String recentLogs;
}
