package com.platform.cicd.docker;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.Map;

@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DockerContainerInspectResult {
    private String id;
    private String name;
    private String stateStatus;
    private Boolean running;
    private Boolean restarting;
    private Integer exitCode;
    private Integer restartCount;
    private String healthStatus;
    private Map<String, Integer> portBindings;
}
