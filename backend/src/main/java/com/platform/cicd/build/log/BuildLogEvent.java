package com.platform.cicd.build.log;

import lombok.Builder;
import lombok.Getter;
import lombok.ToString;

import java.time.Instant;
import java.util.Objects;

/**
 * Structured log event emitted during build execution or stage coordination.
 */
@Getter
@Builder
@ToString
public final class BuildLogEvent {

    private final Instant timestamp;
    private final BuildLogStreamType streamType;
    private final String stageName;
    private final String message;
    private final long sequenceNumber;

    public BuildLogEvent(Instant timestamp,
                         BuildLogStreamType streamType,
                         String stageName,
                         String message,
                         long sequenceNumber) {
        this.timestamp = timestamp != null ? timestamp : Instant.now();
        this.streamType = streamType != null ? streamType : BuildLogStreamType.STDOUT;
        this.stageName = stageName != null ? stageName.trim() : "GENERAL";
        this.message = message != null ? message : "";
        this.sequenceNumber = sequenceNumber;
    }
}

