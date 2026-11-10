package com.platform.cicd.build.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.Collections;
import java.util.List;

/**
 * Public DTO representing paginated build log entries.
 */
@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class BuildLogResponse {

    private Long buildId;
    private boolean hasLogs;
    private boolean isEndOfLog;
    private long nextByteOffset;
    @Builder.Default
    private List<String> lines = Collections.emptyList();
    private int lineCount;
}

