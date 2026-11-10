package com.platform.cicd.docker.builder;

import lombok.Builder;
import lombok.Getter;
import lombok.ToString;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Pattern;

/**
 * Validated internal execution request for building a Docker container image.
 * Sourced strictly from verified platform database records; untrusted frontend parameters are prohibited.
 */
@Getter
@Builder
@ToString
public class DockerBuildRequest {

    private static final Pattern COMMIT_SHA_PATTERN = Pattern.compile("^[0-9a-fA-F]{40}$");

    private final Long buildId;
    private final Long repositoryId;
    private final Long userId;
    private final String repositoryUrl;
    private final String branch;
    private final String commitSha;
    private final String dockerfilePath;
    private final String buildContextPath;
    private final String targetImageName;
    private final String targetImageTag;
    private final DockerResourceLimits resourceLimits;
    private final String workspacePath;

    /**
     * Fully validates all fields of the build request to ensure consistency and isolation.
     *
     * @throws IllegalArgumentException if any field is invalid or contains path traversal sequences
     */
    public void validate() {
        if (buildId == null || buildId <= 0) {
            throw new IllegalArgumentException("Build ID must be a positive non-null integer");
        }
        if (repositoryId == null || repositoryId <= 0) {
            throw new IllegalArgumentException("Repository ID must be a positive non-null integer");
        }
        if (userId == null || userId <= 0) {
            throw new IllegalArgumentException("User ID must be a positive non-null integer");
        }
        if (repositoryUrl == null || repositoryUrl.isBlank()) {
            throw new IllegalArgumentException("Repository URL cannot be null or blank");
        }
        if (branch == null || branch.isBlank()) {
            throw new IllegalArgumentException("Branch cannot be null or blank");
        }
        if (commitSha == null || !COMMIT_SHA_PATTERN.matcher(commitSha.trim()).matches()) {
            throw new IllegalArgumentException("Commit SHA must be a valid 40-character hexadecimal string");
        }
        if (targetImageName == null || targetImageName.isBlank()) {
            throw new IllegalArgumentException("Target image name cannot be null or blank");
        }
        if (targetImageTag == null || targetImageTag.isBlank()) {
            throw new IllegalArgumentException("Target image tag cannot be null or blank");
        }
        if (resourceLimits == null) {
            throw new IllegalArgumentException("Resource limits cannot be null");
        }

        validateRelativePath("Dockerfile path", dockerfilePath);
        validateRelativePath("Build context path", buildContextPath);
    }

    /**
     * Returns the full canonical image reference (e.g. cicd-u1-r2:b5-abc1234).
     */
    public String getFullImageRef() {
        return targetImageName + ":" + targetImageTag;
    }

    /**
     * Validates that a path is relative, normalized, and cannot traverse outside its parent.
     */
    public static void validateRelativePath(String fieldName, String path) {
        if (path == null || path.isBlank()) {
            throw new IllegalArgumentException(fieldName + " cannot be null or blank");
        }
        String trimmed = path.trim();
        if (trimmed.startsWith("/") || trimmed.startsWith("\\") || trimmed.contains(":") || trimmed.contains("\0")) {
            throw new IllegalArgumentException(
                    "Invalid " + fieldName + ": absolute paths, drive letters, and null bytes are prohibited. Provided: " + trimmed
            );
        }
        if (trimmed.contains("..") || trimmed.equals("..")) {
            throw new IllegalArgumentException(
                    "Invalid " + fieldName + ": directory traversal ('..') is prohibited. Provided: " + trimmed
            );
        }
        Path normalized = Paths.get(trimmed).normalize();
        if (normalized.toString().contains("..") || normalized.isAbsolute()) {
            throw new IllegalArgumentException(
                    "Invalid " + fieldName + ": normalized path attempts directory traversal. Provided: " + trimmed
            );
        }
    }
}

