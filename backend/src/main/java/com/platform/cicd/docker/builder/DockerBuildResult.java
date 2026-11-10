package com.platform.cicd.docker.builder;

import lombok.Builder;
import lombok.Getter;
import lombok.ToString;

import java.time.Instant;

/**
 * Result of an isolated Docker build execution.
 */
@Getter
@Builder
@ToString
public class DockerBuildResult {

    private final Long buildId;
    private final String imageRef;
    private final String imageId;
    private final boolean success;
    private final int exitCode;
    private final String buildLog;
    private final long durationMs;
    private final String errorMessage;
    private final Instant completedAt;

    public static DockerBuildResult success(Long buildId, String imageRef, String imageId, String buildLog, long durationMs) {
        return DockerBuildResult.builder()
                .buildId(buildId)
                .imageRef(imageRef)
                .imageId(imageId)
                .success(true)
                .exitCode(0)
                .buildLog(buildLog)
                .durationMs(durationMs)
                .completedAt(Instant.now())
                .build();
    }

    public static DockerBuildResult failure(Long buildId, String imageRef, int exitCode, String errorMessage, String buildLog, long durationMs) {
        return DockerBuildResult.builder()
                .buildId(buildId)
                .imageRef(imageRef)
                .imageId(null)
                .success(false)
                .exitCode(exitCode)
                .errorMessage(errorMessage)
                .buildLog(buildLog)
                .durationMs(durationMs)
                .completedAt(Instant.now())
                .build();
    }
}

