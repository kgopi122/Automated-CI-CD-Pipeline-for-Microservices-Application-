package com.platform.cicd.pipeline;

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
public class ServiceAnalysisDto {

    private String serviceName;
    private String servicePath;
    private String technology;
    private String technologyLabel;
    private String framework;
    private String dependencyManager;
    private String installCommand;
    private String buildCommand;
    private String testCommand;
    private String dockerfilePath;
    private String composeServiceName;
    private String status;
}
