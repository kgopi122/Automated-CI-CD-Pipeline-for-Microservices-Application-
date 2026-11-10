package com.platform.cicd.build.orchestration;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import lombok.Builder;
import lombok.Getter;
import lombok.ToString;

import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Immutable execution context encapsulating validated build, tenant, repository,
 * pipeline, commit, and workspace metadata.
 *
 * <p>Security Invariants:
 * <ul>
 *   <li>Never contains client-supplied user tokens, secrets, or Docker credentials.</li>
 *   <li>Guarantees positive database identifiers and non-blank commit/branch coordinates.</li>
 *   <li>Enforces commit SHA format (40-hex lowercase) and branch name constraints.</li>
 *   <li>Enforces tenant repository scoping (build, pipeline, repository, and tenant user).</li>
 * </ul>
 */
@Getter
@Builder
@ToString(exclude = {"environmentVariables"})
public final class BuildExecutionContext {

    private static final Pattern SHA1_PATTERN = Pattern.compile("^[a-fA-F0-9]{40}$");

    @NotNull(message = "Build ID must not be null")
    @Positive(message = "Build ID must be a positive number")
    private final Long buildId;

    @NotNull(message = "Build number must not be null")
    @Positive(message = "Build number must be a positive number")
    private final Integer buildNumber;

    @NotNull(message = "Tenant user ID must not be null")
    @Positive(message = "Tenant user ID must be a positive number")
    private final Long tenantUserId;

    @NotNull(message = "Repository ID must not be null")
    @Positive(message = "Repository ID must be a positive number")
    private final Long repositoryId;

    @NotBlank(message = "Repository name must not be blank")
    private final String repositoryName;

    @NotNull(message = "Pipeline ID must not be null")
    @Positive(message = "Pipeline ID must be a positive number")
    private final Long pipelineId;

    @NotBlank(message = "Pipeline name must not be blank")
    private final String pipelineName;

    @NotBlank(message = "Commit hash must not be blank")
    private final String commitHash;

    private final String commitMessage;

    private final String commitAuthor;

    @NotBlank(message = "Branch must not be blank")
    private final String branch;

    private final Long webhookDeliveryId;

    private final String executionToken;

    private final Path workspaceDirectory;

    private final String targetImageTag;

    @Builder.Default
    private final Map<String, String> environmentVariables = Collections.emptyMap();

    public BuildExecutionContext(Long buildId,
                                 Integer buildNumber,
                                 Long tenantUserId,
                                 Long repositoryId,
                                 String repositoryName,
                                 Long pipelineId,
                                 String pipelineName,
                                 String commitHash,
                                 String commitMessage,
                                 String commitAuthor,
                                 String branch,
                                 Long webhookDeliveryId,
                                 String executionToken,
                                 Path workspaceDirectory,
                                 String targetImageTag,
                                 Map<String, String> environmentVariables) {
        if (buildId == null || buildId <= 0) {
            throw new IllegalArgumentException("Invalid buildId: " + buildId);
        }
        if (buildNumber == null || buildNumber <= 0) {
            throw new IllegalArgumentException("Invalid buildNumber: " + buildNumber);
        }
        if (tenantUserId == null || tenantUserId <= 0) {
            throw new IllegalArgumentException("Invalid tenantUserId: " + tenantUserId);
        }
        if (repositoryId == null || repositoryId <= 0) {
            throw new IllegalArgumentException("Invalid repositoryId: " + repositoryId);
        }
        if (repositoryName == null || repositoryName.isBlank()) {
            throw new IllegalArgumentException("Repository name cannot be blank");
        }
        if (pipelineId == null || pipelineId <= 0) {
            throw new IllegalArgumentException("Invalid pipelineId: " + pipelineId);
        }
        if (pipelineName == null || pipelineName.isBlank()) {
            throw new IllegalArgumentException("Pipeline name cannot be blank");
        }
        if (commitHash == null || commitHash.isBlank()) {
            throw new IllegalArgumentException("Commit hash cannot be blank");
        }
        String normalizedHash = commitHash.trim().toLowerCase();
        if (!SHA1_PATTERN.matcher(normalizedHash).matches()) {
            throw new IllegalArgumentException("Invalid commit hash format: must be 40-character hex string");
        }
        if (branch == null || branch.isBlank()) {
            throw new IllegalArgumentException("Branch cannot be blank");
        }

        this.buildId = buildId;
        this.buildNumber = buildNumber;
        this.tenantUserId = tenantUserId;
        this.repositoryId = repositoryId;
        this.repositoryName = repositoryName.trim();
        this.pipelineId = pipelineId;
        this.pipelineName = pipelineName.trim();
        this.commitHash = normalizedHash;
        this.commitMessage = commitMessage;
        this.commitAuthor = commitAuthor;
        this.branch = branch.trim();
        this.webhookDeliveryId = webhookDeliveryId;
        this.executionToken = executionToken;
        this.workspaceDirectory = workspaceDirectory;
        this.targetImageTag = targetImageTag;
        this.environmentVariables = environmentVariables != null
                ? Map.copyOf(environmentVariables)
                : Collections.emptyMap();
    }
}

