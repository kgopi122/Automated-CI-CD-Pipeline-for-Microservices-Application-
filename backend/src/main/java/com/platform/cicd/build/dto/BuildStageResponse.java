package com.platform.cicd.build.dto;

import com.platform.cicd.build.BuildStageStatus;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.Instant;

/**
 * Public DTO representing an execution stage within a build.
 */
@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BuildStageResponse {

    private Long id;
    private Long buildId;
    private String stageName;
    private Integer stageOrder;
    private BuildStageStatus status;
    private Instant startedAt;
    private Instant completedAt;
    private Integer durationSeconds;
    private String errorMessage;
}

