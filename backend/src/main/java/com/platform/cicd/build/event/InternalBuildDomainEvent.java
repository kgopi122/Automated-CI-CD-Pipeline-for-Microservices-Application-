package com.platform.cicd.build.event;

import lombok.Getter;

import java.util.Collections;
import java.util.Map;

/**
 * Internal Spring application event for build domain state changes.
 *
 * <p>Carries domain payload to be published via SSE after the surrounding database transaction commits.
 */
@Getter
public class InternalBuildDomainEvent {

    private final Long trustedUserId;
    private final Long buildId;
    private final BuildEventType eventType;
    private final Map<String, Object> data;

    public InternalBuildDomainEvent(Long trustedUserId, Long buildId, BuildEventType eventType, Map<String, Object> data) {
        this.trustedUserId = trustedUserId;
        this.buildId = buildId;
        this.eventType = eventType;
        this.data = data != null ? Collections.unmodifiableMap(data) : Collections.emptyMap();
    }
}

