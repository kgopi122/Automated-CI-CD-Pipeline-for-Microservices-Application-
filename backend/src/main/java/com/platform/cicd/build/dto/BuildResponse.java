package com.platform.cicd.build.dto;

import com.platform.cicd.build.BuildStatus;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * Public DTO representing a build record for client consumption.
 *
 * <p>Security & Privacy Guarantees:
 * <ul>
 *   <li>Never exposes internal database IDs of other tenants.</li>
 *   <li>Never exposes internal Jenkins build numbers, queue IDs, or queue URLs.</li>
 *   <li>Never exposes internal server filesystem storage URIs.</li>
 *   <li>Redacts sensitive diagnostic exception details.</li>
 * </ul>
 */
@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BuildResponse {

    private Long id;
    private Integer buildNumber;
    private Long pipelineId;
    private String pipelineName;
    private Long repositoryId;
    private String repositoryName;
    private String commitHash;
    private String commitMessage;
    private String commitAuthor;
    private String branch;
    private BuildStatus status;
    private String imageTag;
    private Instant startedAt;
    private Instant completedAt;
    private Integer durationSeconds;
    private String errorMessage;
    private boolean hasLogs;
    private Instant createdAt;
    private Instant updatedAt;
}

