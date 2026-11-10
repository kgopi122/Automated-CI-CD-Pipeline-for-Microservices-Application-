package com.platform.cicd.jenkins;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.List;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class JenkinsJobDetails {

    private String name;
    private String fullName;
    private String url;
    private String color;
    private String description;
    private Boolean buildable;
    private Boolean inQueue;
    private Integer nextBuildNumber;
    private JenkinsBuildSummary lastBuild;
    private JenkinsBuildSummary lastCompletedBuild;
    private JenkinsBuildSummary lastFailedBuild;
    private JenkinsBuildSummary lastStableBuild;
    private JenkinsBuildSummary lastSuccessfulBuild;
    private JenkinsBuildSummary lastUnstableBuild;
    private JenkinsBuildSummary lastUnsuccessfulBuild;
    private List<JenkinsBuildSummary> builds;
}

