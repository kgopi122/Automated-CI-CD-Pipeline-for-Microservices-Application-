package com.platform.cicd.build.log;

import lombok.Builder;
import lombok.Getter;
import lombok.ToString;

import java.util.Collections;
import java.util.List;

/**
 * Paginated slice of build log lines retrieved from storage.
 */
@Getter
@Builder
@ToString
public final class BuildLogChunk {

    private final List<String> lines;
    private final long nextByteOffset;
    private final boolean isEndOfLog;
    private final long totalBytesRead;

    public static BuildLogChunk empty(long currentOffset) {
        return BuildLogChunk.builder()
                .lines(Collections.emptyList())
                .nextByteOffset(currentOffset)
                .isEndOfLog(true)
                .totalBytesRead(0)
                .build();
    }
}

