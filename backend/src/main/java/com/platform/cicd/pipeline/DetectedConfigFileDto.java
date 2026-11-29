package com.platform.cicd.pipeline;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.List;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DetectedConfigFileDto {

    private String filename;
    private String path;
    private String fileType; // JENKINSFILE, DOCKERFILE, DOCKER_COMPOSE
    private String serviceName;
    private String source; // DETECTED, AI_GENERATED, NOT_REQUIRED, NEEDS_CONFIGURATION
    private String content;
    private String buildContext;
    private String compatibilityNote;
    private List<String> parsedServices;
    private List<ComposeServiceDetail> parsedServiceDetails;

    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ComposeServiceDetail {
        private String name;
        private String image;
        private String buildContext;
        private String dockerfile;
        private List<String> ports;
        private List<String> networks;
        private List<String> volumes;
        private List<String> environmentKeys;
        private List<String> dependsOn;
    }
}
