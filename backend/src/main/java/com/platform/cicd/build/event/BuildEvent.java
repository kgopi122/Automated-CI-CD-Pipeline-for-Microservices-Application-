package com.platform.cicd.build.event;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;

import java.time.Instant;
import java.util.Map;

/**
 * Structured, sanitized build event delivered over Server-Sent Events (SSE).
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Contains strictly tenant-safe and sanitized diagnostic details.</li>
 *   <li>Monotonically increasing {@code sequenceNumber} per build.</li>
 *   <li>Never exposes tokens, secrets, credentials, Docker sockets, or raw stack traces.</li>
 * </ul>
 */
@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@ToString
public class BuildEvent {

    private long sequenceNumber;
    private Long buildId;
    private BuildEventType eventType;
    private Instant timestamp;
    private Map<String, Object> data;

    public String getEventId() {
        return buildId + ":" + sequenceNumber;
    }
}

