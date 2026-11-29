package com.platform.cicd.deployment;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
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
public class CreateDeploymentRequest {

    @NotNull(message = "buildId is required")
    private Long buildId;

    private String imageTag;

    private String environmentName;

    private String deploymentMode;

    private String containerName;

    @Min(value = 1, message = "hostPort must be between 1 and 65535")
    @Max(value = 65535, message = "hostPort must be between 1 and 65535")
    private Integer hostPort;

    @Min(value = 1, message = "containerPort must be between 1 and 65535")
    @Max(value = 65535, message = "containerPort must be between 1 and 65535")
    private Integer containerPort;

    private String restartPolicy;

    private String healthCheckPath;

    private Map<String, String> envVariables;

    private boolean replaceExisting;
}
