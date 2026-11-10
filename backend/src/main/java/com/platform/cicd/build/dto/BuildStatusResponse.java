package com.platform.cicd.build.dto;

import com.platform.cicd.build.BuildStatus;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * Lightweight DTO for polling current build status and duration.
 */
@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BuildStatusResponse {

    private Long buildId;
    private Integer buildNumber;
    private BuildStatus status;
    private Instant startedAt;
    private Instant completedAt;
    private Integer durationSeconds;
    private String errorMessage;
}

