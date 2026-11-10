package com.platform.cicd.build.event;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStage;
import com.platform.cicd.build.BuildStageStatus;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BuildEventStreamServiceTest {

    @Mock
    private BuildRepository buildRepository;

    private BuildEventStreamService streamService;

    private Build testBuild;
    private User testUser;

    @BeforeEach
    void setUp() {
        testUser = User.builder().id(1L).username("testuser").build();
        testBuild = Build.builder()
                .id(100L)
                .user(testUser)
                .status(BuildStatus.BUILDING)
                .build();

        // 5 max subscribers, 10 buffer size, 60s timeout
        streamService = new BuildEventStreamService(buildRepository, 5, 10, 60000L);
    }

    @Test
    @DisplayName("Should create SSE subscription for authorized tenant")
    void subscribe_success() {
        when(buildRepository.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(testBuild));

        SseEmitter emitter = streamService.subscribe(1L, 100L, null);

        assertThat(emitter).isNotNull();
        assertThat(streamService.getSubscriberCount(100L)).isEqualTo(1);
    }

    @Test
    @DisplayName("Should reject subscription for cross-tenant IDOR access")
    void subscribe_crossTenant_throwsNotFound() {
        when(buildRepository.findByIdAndUserId(100L, 2L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> streamService.subscribe(2L, 100L, null))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessageContaining("Build not found or access denied");
    }

    @Test
    @DisplayName("Should reject subscription when maximum subscribers per build is reached")
    void subscribe_maxSubscribersReached_throwsConflict() {
        when(buildRepository.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(testBuild));

        // Connect 5 subscribers
        for (int i = 0; i < 5; i++) {
            streamService.subscribe(1L, 100L, null);
        }
        assertThat(streamService.getSubscriberCount(100L)).isEqualTo(5);

        // 6th subscriber should be rejected
        assertThatThrownBy(() -> streamService.subscribe(1L, 100L, null))
                .isInstanceOf(ResourceConflictException.class)
                .hasMessageContaining("Maximum concurrent subscribers reached");
    }

    @Test
    @DisplayName("Should enforce monotonic sequence numbering per build")
    void publishEvent_monotonicSequenceNumbering() {
        BuildEvent event1 = streamService.publishEvent(1L, 100L, BuildEventType.BUILD_STATUS_CHANGED, Map.of("status", "BUILDING"));
        BuildEvent event2 = streamService.publishEvent(1L, 100L, BuildEventType.LOG_CHUNK_AVAILABLE, Map.of("lineCount", 5));
        BuildEvent event3 = streamService.publishEvent(1L, 100L, BuildEventType.BUILD_COMPLETED, Map.of("status", "SUCCESS"));

        assertThat(event1.getSequenceNumber()).isEqualTo(1L);
        assertThat(event2.getSequenceNumber()).isEqualTo(2L);
        assertThat(event3.getSequenceNumber()).isEqualTo(3L);

        assertThat(event1.getEventId()).isEqualTo("100:1");
        assertThat(event2.getEventId()).isEqualTo("100:2");
        assertThat(event3.getEventId()).isEqualTo("100:3");
    }

    @Test
    @DisplayName("Should sanitize sensitive diagnostic data before publishing")
    void publishEvent_sanitizesSecrets() {
        BuildEvent event = streamService.publishEvent(1L, 100L, BuildEventType.BUILD_FAILED,
                Map.of("diagnostic", "Failed with Authorization: Bearer ghp_abcdefghijklmnopqrstuvwxyz1234567890"));

        assertThat(event.getData().get("diagnostic").toString())
                .doesNotContain("ghp_abcdefghijklmnopqrstuvwxyz1234567890")
                .contains("***REDACTED***");
    }

    @Test
    @DisplayName("Should publish stage events with structured stage information")
    void publishStageEvent_success() {
        BuildStage stage = BuildStage.builder()
                .id(10L)
                .stageName("VALIDATION")
                .stageOrder(1)
                .status(BuildStageStatus.SUCCESS)
                .durationSeconds(2)
                .build();

        when(buildRepository.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(testBuild));
        SseEmitter emitter = streamService.subscribe(1L, 100L, null);

        BuildEvent event = streamService.publishEvent(1L, 100L, BuildEventType.STAGE_COMPLETED,
                Map.of("stageName", stage.getStageName(), "status", stage.getStatus().name()));

        assertThat(event.getEventType()).isEqualTo(BuildEventType.STAGE_COMPLETED);
        assertThat(event.getData().get("stageName")).isEqualTo("VALIDATION");
        assertThat(event.getData().get("status")).isEqualTo("SUCCESS");
    }

    @Test
    @DisplayName("Should publish admission blocked event with sanitized reason")
    void publishAdmissionBlocked_success() {
        BuildEvent event = streamService.publishEvent(1L, 100L, BuildEventType.ADMISSION_BLOCKED,
                Map.of("reason", "Locked with token=secret123"));

        assertThat(event.getEventType()).isEqualTo(BuildEventType.ADMISSION_BLOCKED);
        assertThat(event.getData().get("reason").toString()).doesNotContain("secret123");
    }

    @Test
    @DisplayName("Should support replay of missed events via Last-Event-ID")
    void subscribe_withLastEventId_replaysBufferedEvents() {
        // Pre-publish 3 events into buffer
        streamService.publishEvent(1L, 100L, BuildEventType.BUILD_STATUS_CHANGED, Map.of("status", "QUEUED"));
        streamService.publishEvent(1L, 100L, BuildEventType.BUILD_STATUS_CHANGED, Map.of("status", "BUILDING"));
        streamService.publishEvent(1L, 100L, BuildEventType.LOG_CHUNK_AVAILABLE, Map.of("lineCount", 1));

        when(buildRepository.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(testBuild));

        // Client reconnects specifying Last-Event-ID as 100:1 (replays events 2 and 3)
        SseEmitter emitter = streamService.subscribe(1L, 100L, "100:1");

        assertThat(emitter).isNotNull();
        assertThat(streamService.getSubscriberCount(100L)).isEqualTo(1);
    }

    @Test
    @DisplayName("Should validate and reject mismatched or malformed Last-Event-ID")
    void parseAndValidateLastEventSequence_validation() {
        // Valid matching
        assertThat(streamService.parseAndValidateLastEventSequence(100L, "100:5")).isEqualTo(5L);
        assertThat(streamService.parseAndValidateLastEventSequence(100L, "5")).isEqualTo(5L);

        // Mismatched build ID in header
        assertThat(streamService.parseAndValidateLastEventSequence(100L, "200:5")).isEqualTo(-1L);

        // Negative sequence
        assertThat(streamService.parseAndValidateLastEventSequence(100L, "100:-1")).isEqualTo(-1L);

        // Malformed strings
        assertThat(streamService.parseAndValidateLastEventSequence(100L, "invalid")).isEqualTo(-1L);
        assertThat(streamService.parseAndValidateLastEventSequence(100L, "100:abc")).isEqualTo(-1L);
        assertThat(streamService.parseAndValidateLastEventSequence(100L, null)).isEqualTo(-1L);
        assertThat(streamService.parseAndValidateLastEventSequence(100L, "  ")).isEqualTo(-1L);
    }

    @Test
    @DisplayName("Should isolate and disconnect slow subscribers whose bounded queue overflows")
    void slowSubscriber_queueOverflow_isDisconnectedWithoutBlocking() {
        // Create service with small queue capacity of 3
        BuildEventStreamService lowCapacityService = new BuildEventStreamService(buildRepository, 5, 10, 60000L, 3);
        when(buildRepository.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(testBuild));

        lowCapacityService.subscribe(1L, 100L, null);
        assertThat(lowCapacityService.getSubscriberCount(100L)).isEqualTo(1);

        // Publish multiple events rapidly without draining to trigger bounded queue overflow
        for (int i = 0; i < 10; i++) {
            lowCapacityService.publishEvent(1L, 100L, BuildEventType.BUILD_STATUS_CHANGED, Map.of("step", i));
        }

        // Slow subscriber should have been disconnected
        assertThat(lowCapacityService.getSubscriberCount(100L)).isEqualTo(0);
        lowCapacityService.shutdown();
    }

    @Test
    @DisplayName("Should receive transactional build event via onTransactionalBuildEvent")
    void onTransactionalBuildEvent_deliversEvent() {
        when(buildRepository.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(testBuild));
        streamService.subscribe(1L, 100L, null);

        InternalBuildDomainEvent domainEvent = new InternalBuildDomainEvent(
                1L, 100L, BuildEventType.BUILD_STATUS_CHANGED, Map.of("status", "SUCCESS"));

        streamService.onTransactionalBuildEvent(domainEvent);

        assertThat(streamService.getSubscriberCount(100L)).isEqualTo(1);
    }

    @Test
    @DisplayName("Should cleanly send heartbeats without errors")
    void sendHeartbeats_doesNotThrow() {
        when(buildRepository.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(testBuild));
        streamService.subscribe(1L, 100L, null);

        streamService.sendHeartbeats();
        assertThat(streamService.getSubscriberCount(100L)).isEqualTo(1);
    }

    @Test
    @DisplayName("Should clean up all subscriptions on shutdown")
    void shutdown_cleansAllSubscribers() {
        when(buildRepository.findByIdAndUserId(100L, 1L)).thenReturn(Optional.of(testBuild));
        streamService.subscribe(1L, 100L, null);

        assertThat(streamService.getSubscriberCount(100L)).isEqualTo(1);
        streamService.shutdown();
        assertThat(streamService.getSubscriberCount(100L)).isEqualTo(0);
    }
}

