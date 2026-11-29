package com.platform.cicd.jenkins;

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
public class JenkinsNodeInfo {
    private JenkinsExecutionEnvironment environment;
    private String nodeName;
    private String osDescription;
    private String architecture;
    private boolean online;
    private String detectionSource;
    private String diagnosticMessage;
}
