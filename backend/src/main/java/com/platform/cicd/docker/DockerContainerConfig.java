package com.platform.cicd.docker;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DockerContainerConfig {
    private String image;
    private String containerName;
    private Integer hostPort;
    private Integer containerPort;
    private String restartPolicy;
    private List<String> envList;
    private Map<String, String> labels;
    private String networkName;
    private List<String> networkAliases;
    private Long memoryLimitBytes;
    private Long cpuQuota;
}
