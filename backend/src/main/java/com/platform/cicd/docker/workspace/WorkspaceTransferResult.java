package com.platform.cicd.docker.workspace;

import lombok.Builder;
import lombok.Getter;
import lombok.ToString;

import java.time.Instant;

/**
 * Audit record capturing the result of transferring a validated workspace to the Rootless BuildKit container.
 */
@Getter
@Builder
@ToString
public class WorkspaceTransferResult {

    private final Long userId;
    private final Long repositoryId;
    private final Long buildId;
    private final String containerId;
    private final String containerWorkspacePath;
    private final int fileCount;
    private final long transferredBytes;
    private final long durationMs;
    private final boolean success;
    private final Instant transferredAt;
    private final String message;
}

