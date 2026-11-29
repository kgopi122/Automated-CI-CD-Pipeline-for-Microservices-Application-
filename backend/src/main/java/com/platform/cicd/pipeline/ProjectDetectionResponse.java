package com.platform.cicd.pipeline;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.List;
import java.util.Map;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ProjectDetectionResponse {

    private Long githubRepoId;
    private Long linkedRepositoryId;
    private Boolean isLinked;
    private Boolean hasWebhookConfigured;
    private String ownerName;
    private String repoName;
    private String fullName;
    private String cloneUrl;
    private Boolean isPrivate;
    private String defaultBranch;
    private String selectedBranch;
    private List<String> branches;
    private Boolean branchesLive;
    private String branchStatus; // SUCCESS, EMPTY_REPOSITORY, AUTHENTICATION_REQUIRED, PERMISSION_DENIED, NOT_FOUND, RATE_LIMITED, API_UNAVAILABLE, PARTIAL_SUCCESS, BRANCH_NOT_FOUND
    private String branchValidationMessage;
    private String analysisState; // 8-state classification
    private String repositoryDescription;
    private String primaryLanguage;
    private String latestCommitSha;
    private String latestCommitMessage;
    private Boolean treeTruncated;

    private String detectedTechnology;
    private String technologyLabel;
    private List<String> detectedTechnologies;
    private List<String> detectedFiles;
    private String confidence;
    private Boolean ambiguous;
    private String ambiguityReason;
    private Boolean hasExistingCiConfig;

    private String suggestedInstallCommand;
    private String suggestedBuildCommand;
    private String suggestedTestCommand;
    private Map<String, String> commandSources;

    private Boolean hasDockerfile;
    private Boolean hasDockerCompose;
    private String suggestedDockerfilePath;
    private String suggestedDockerBuildContext;
    private String suggestedDockerImageName;
    private String suggestedDockerImageTag;
    private Boolean githubTokenExpired;
    private Boolean liveInspectionSucceeded;
    private String detectionWarning;

    private List<DetectedConfigFileDto> jenkinsfiles;
    private List<DetectedConfigFileDto> dockerfiles;
    private List<DetectedConfigFileDto> composeFiles;
    private List<ServiceAnalysisDto> services;
    private ConfigRelationshipReport relationshipReport;

    private String executionEnvironment;
    private String windowsShell;
    private String jenkinsNodeName;
    private String jenkinsOsDescription;
    private String executionEnvironmentNote;

    private String buildSystem;
    private String buildFilePath;
    private String projectRootDirectory;
    private String projectStructure;
    private Boolean wrapperDetected;
    private String selectionReason;
    private List<String> searchedBuildFiles;
}
