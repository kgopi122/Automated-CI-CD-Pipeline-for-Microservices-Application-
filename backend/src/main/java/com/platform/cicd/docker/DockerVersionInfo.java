package com.platform.cicd.docker;

import lombok.Builder;
import lombok.Getter;

/**
 * Docker server version and API details.
 */
@Getter
@Builder
public class DockerVersionInfo {
    private String version;
    private String apiVersion;
    private String minApiVersion;
    private String gitCommit;
    private String goVersion;
    private String os;
    private String arch;
    private String kernelVersion;
    private String buildTime;
    private Boolean experimental;
}

