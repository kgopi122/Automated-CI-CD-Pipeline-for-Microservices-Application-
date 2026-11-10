package com.platform.cicd.jenkins;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.build.event.BuildEventType;
import com.platform.cicd.build.event.InternalBuildDomainEvent;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.context.ApplicationEventPublisher;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class JenkinsBuildStateManagerTest {

    @Mock
    private BuildRepository buildRepository;

    @Mock
    private ApplicationEventPublisher eventPublisher;

    @InjectMocks
    private JenkinsBuildStateManager stateManager;

    private User testUser;
    private Build testBuild;

    @BeforeEach
    void setUp() {
        testUser = User.builder().id(10L).username("testuser").build();
        testBuild = Build.builder()
                .id(100L)
                .buildNumber(1)
                .user(testUser)
                .status(BuildStatus.PENDING)
                .build();
    }

    @Test
    @DisplayName("Constructor enforces mandatory dependency injection")
    void constructor_EnforcesMandatoryDependencies() {
        NullPointerException ex1 = assertThrows(NullPointerException.class,
                () -> new JenkinsBuildStateManager(null, eventPublisher));
        assertTrue(ex1.getMessage().contains("buildRepository must not be null"));

        NullPointerException ex2 = assertThrows(NullPointerException.class,
                () -> new JenkinsBuildStateManager(buildRepository, null));
        assertTrue(ex2.getMessage().contains("eventPublisher must not be null"));

        JenkinsBuildStateManager manager = new JenkinsBuildStateManager(buildRepository, eventPublisher);
        assertNotNull(manager);
    }

    @Test
    @DisplayName("Should atomically claim PENDING build and transition to TRIGGERING without publishing event")
    void claimBuildForTrigger_Success() {
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));
        when(buildRepository.claimBuildForTrigger(100L, 10L, BuildStatus.PENDING, BuildStatus.TRIGGERING)).thenReturn(1);

        Build claimed = stateManager.claimBuildForTrigger(10L, 100L);

        assertNotNull(claimed);
        assertEquals(BuildStatus.TRIGGERING, claimed.getStatus());
        verify(buildRepository).claimBuildForTrigger(100L, 10L, BuildStatus.PENDING, BuildStatus.TRIGGERING);
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    @DisplayName("Should throw ResourceNotFoundException when build is not owned by user")
    void claimBuildForTrigger_OwnershipMismatch() {
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () -> stateManager.claimBuildForTrigger(10L, 100L));
        verify(buildRepository, never()).claimBuildForTrigger(any(), any(), any(), any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    @DisplayName("Should throw ResourceConflictException when atomic claim fails due to concurrent claim")
    void claimBuildForTrigger_Conflict() {
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));
        when(buildRepository.claimBuildForTrigger(100L, 10L, BuildStatus.PENDING, BuildStatus.TRIGGERING)).thenReturn(0);

        assertThrows(ResourceConflictException.class, () -> stateManager.claimBuildForTrigger(10L, 100L));
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    @DisplayName("Should persist QUEUED status and publish InternalBuildDomainEvent on successful trigger")
    void recordTriggerSuccess_PublishesEvent() {
        testBuild.setStatus(BuildStatus.TRIGGERING);
        when(buildRepository.findById(100L)).thenReturn(Optional.of(testBuild));
        when(buildRepository.transitionTriggeringToQueued(eq(100L), eq(BuildStatus.TRIGGERING), eq(BuildStatus.QUEUED), any(), any())).thenReturn(1);

        Build result = stateManager.recordTriggerSuccess(100L, "http://localhost:8081/queue/item/77/", 77L);

        assertNotNull(result);
        assertEquals(BuildStatus.TRIGGERING, testBuild.getStatus()); // Entity returned from findById before state transition or re-fetched
        verify(buildRepository).transitionTriggeringToQueued(eq(100L), eq(BuildStatus.TRIGGERING), eq(BuildStatus.QUEUED), eq("http://localhost:8081/queue/item/77/"), eq(77L));

        ArgumentCaptor<InternalBuildDomainEvent> captor = ArgumentCaptor.forClass(InternalBuildDomainEvent.class);
        verify(eventPublisher, times(1)).publishEvent(captor.capture());

        InternalBuildDomainEvent event = captor.getValue();
        assertEquals(10L, event.getTrustedUserId());
        assertEquals(100L, event.getBuildId());
        assertEquals(BuildEventType.BUILD_STATUS_CHANGED, event.getEventType());
        assertEquals(100L, event.getData().get("buildId"));
        assertEquals(10L, event.getData().get("tenantId"));
        assertEquals("TRIGGERING", event.getData().get("previousStatus"));
        assertEquals("QUEUED", event.getData().get("status"));
        assertNotNull(event.getData().get("timestamp"));
        assertDoesNotThrow(() -> Instant.parse((String) event.getData().get("timestamp")));
    }

    @Test
    @DisplayName("Should return null and not transition to QUEUED if cancellation was requested while trigger was in flight")
    void recordTriggerSuccess_WhenCancellationRequested_ReturnsNull() {
        testBuild.setStatus(BuildStatus.CANCELLATION_REQUESTED);
        when(buildRepository.findById(100L)).thenReturn(Optional.of(testBuild));

        Build result = stateManager.recordTriggerSuccess(100L, "http://localhost:8081/queue/item/77/", 77L);

        assertNull(result);
        verify(buildRepository, never()).transitionTriggeringToQueued(any(), any(), any(), any(), any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    @DisplayName("recordPendingCancelled: Atomically cancels PENDING build and publishes event")
    void recordPendingCancelled_Success() {
        testBuild.setStatus(BuildStatus.ABORTED);
        when(buildRepository.cancelPendingBuild(eq(100L), eq(10L), eq(BuildStatus.PENDING), eq(BuildStatus.ABORTED), any(Instant.class), anyString()))
                .thenReturn(1);
        when(buildRepository.findById(100L)).thenReturn(Optional.of(testBuild));

        Build result = stateManager.recordPendingCancelled(100L, 10L);

        assertNotNull(result);
        assertEquals(BuildStatus.ABORTED, result.getStatus());
        verify(eventPublisher, times(1)).publishEvent(any(Object.class));
    }

    @Test
    @DisplayName("recordPendingCancelled: Returns null if atomic cancel fails")
    void recordPendingCancelled_Conflict() {
        when(buildRepository.cancelPendingBuild(eq(100L), eq(10L), eq(BuildStatus.PENDING), eq(BuildStatus.ABORTED), any(Instant.class), anyString()))
                .thenReturn(0);

        Build result = stateManager.recordPendingCancelled(100L, 10L);

        assertNull(result);
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    @DisplayName("requestTriggerCancellation: Flags CANCELLATION_REQUESTED atomically and publishes event")
    void requestTriggerCancellation_Success() {
        when(buildRepository.requestTriggerCancellation(100L, 10L, BuildStatus.TRIGGERING, BuildStatus.CANCELLATION_REQUESTED)).thenReturn(1);

        boolean flagged = stateManager.requestTriggerCancellation(100L, 10L);

        assertTrue(flagged);
        verify(eventPublisher, times(1)).publishEvent(any(Object.class));
    }

    @Test
    @DisplayName("recordBuildCompleted: Persists SUCCESS or FAILED when build completed before cancellation")
    void recordBuildCompleted_Success() {
        testBuild.setStatus(BuildStatus.CANCELLATION_REQUESTED);
        when(buildRepository.findById(100L)).thenReturn(Optional.of(testBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(inv -> inv.getArgument(0));

        Build result = stateManager.recordBuildCompleted(100L, BuildStatus.SUCCESS, "Build completed on Jenkins as SUCCESS");

        assertNotNull(result);
        assertEquals(BuildStatus.SUCCESS, result.getStatus());
        verify(eventPublisher, times(1)).publishEvent(any(Object.class));
    }

    @Test
    @DisplayName("recordTriggerCancelled: Sets ABORTED and publishes event")
    void recordTriggerCancelled_Success() {
        testBuild.setStatus(BuildStatus.TRIGGERING);
        when(buildRepository.findById(100L)).thenReturn(Optional.of(testBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(inv -> inv.getArgument(0));

        Build result = stateManager.recordTriggerCancelled(100L, "http://localhost:8081/queue/item/77/", 77L, "Cancelled by user");

        assertNotNull(result);
        assertEquals(BuildStatus.ABORTED, result.getStatus());
        assertEquals(77L, result.getJenkinsQueueId());
        verify(eventPublisher, times(1)).publishEvent(any(Object.class));
    }

    @Test
    @DisplayName("recordBuildStopped: Sets ABORTED for BUILDING build and publishes event")
    void recordBuildStopped_Success() {
        testBuild.setStatus(BuildStatus.BUILDING);
        when(buildRepository.findById(100L)).thenReturn(Optional.of(testBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(inv -> inv.getArgument(0));

        Build result = stateManager.recordBuildStopped(100L, "Stopped by user");

        assertNotNull(result);
        assertEquals(BuildStatus.ABORTED, result.getStatus());
        verify(eventPublisher, times(1)).publishEvent(any(Object.class));
    }

    @Test
    @DisplayName("Should not publish event if recordTriggerSuccess throws ResourceNotFoundException")
    void recordTriggerSuccess_NotFound_NoEvent() {
        when(buildRepository.findById(999L)).thenReturn(Optional.empty());

        assertThrows(ResourceNotFoundException.class, () -> stateManager.recordTriggerSuccess(999L, "http://localhost:8081/queue/item/77/", 77L));
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    @DisplayName("Should persist UNCERTAIN status and publish InternalBuildDomainEvent on trigger timeout")
    void recordTriggerUncertain_PublishesEvent() {
        testBuild.setStatus(BuildStatus.TRIGGERING);
        when(buildRepository.findById(100L)).thenReturn(Optional.of(testBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(inv -> inv.getArgument(0));

        Build result = stateManager.recordTriggerUncertain(100L, "Jenkins read timeout after 10000 ms");

        assertEquals(BuildStatus.UNCERTAIN, result.getStatus());
        assertEquals("Jenkins read timeout after 10000 ms", result.getErrorMessage());
        verify(buildRepository).save(testBuild);

        ArgumentCaptor<InternalBuildDomainEvent> captor = ArgumentCaptor.forClass(InternalBuildDomainEvent.class);
        verify(eventPublisher, times(1)).publishEvent(captor.capture());

        InternalBuildDomainEvent event = captor.getValue();
        assertEquals(10L, event.getTrustedUserId());
        assertEquals(100L, event.getBuildId());
        assertEquals(BuildEventType.BUILD_STATUS_CHANGED, event.getEventType());
        assertEquals(100L, event.getData().get("buildId"));
        assertEquals("TRIGGERING", event.getData().get("previousStatus"));
        assertEquals("UNCERTAIN", event.getData().get("status"));
        assertEquals("Jenkins read timeout after 10000 ms", event.getData().get("diagnostic"));
        assertEquals("Jenkins read timeout after 10000 ms", event.getData().get("errorMessage"));
    }

    @Test
    @DisplayName("Should not publish event if recordTriggerUncertain cannot find build")
    void recordTriggerUncertain_NotFound_NoEvent() {
        when(buildRepository.findById(999L)).thenReturn(Optional.empty());

        Build result = stateManager.recordTriggerUncertain(999L, "timeout");

        assertNull(result);
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    @DisplayName("Should persist FAILED status and publish InternalBuildDomainEvent on trigger rejection")
    void recordTriggerFailure_PublishesEvent() {
        testBuild.setStatus(BuildStatus.TRIGGERING);
        when(buildRepository.findById(100L)).thenReturn(Optional.of(testBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(inv -> inv.getArgument(0));

        Build result = stateManager.recordTriggerFailure(100L, "400 Bad Request");

        assertEquals(BuildStatus.FAILED, result.getStatus());
        assertEquals("400 Bad Request", result.getErrorMessage());
        verify(buildRepository).save(testBuild);

        ArgumentCaptor<InternalBuildDomainEvent> captor = ArgumentCaptor.forClass(InternalBuildDomainEvent.class);
        verify(eventPublisher, times(1)).publishEvent(captor.capture());

        InternalBuildDomainEvent event = captor.getValue();
        assertEquals(10L, event.getTrustedUserId());
        assertEquals(100L, event.getBuildId());
        assertEquals(BuildEventType.BUILD_STATUS_CHANGED, event.getEventType());
        assertEquals(100L, event.getData().get("buildId"));
        assertEquals("TRIGGERING", event.getData().get("previousStatus"));
        assertEquals("FAILED", event.getData().get("status"));
        assertEquals("400 Bad Request", event.getData().get("diagnostic"));
        assertEquals("400 Bad Request", event.getData().get("errorMessage"));
    }

    @Test
    @DisplayName("Should not publish event if recordTriggerFailure cannot find build")
    void recordTriggerFailure_NotFound_NoEvent() {
        when(buildRepository.findById(999L)).thenReturn(Optional.empty());

        Build result = stateManager.recordTriggerFailure(999L, "400 Bad Request");

        assertNull(result);
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    @DisplayName("Should persist BUILDING status and publish InternalBuildDomainEvent when queue item becomes executable")
    void recordQueueExecutable_PublishesEvent() {
        testBuild.setStatus(BuildStatus.QUEUED);
        when(buildRepository.findById(100L)).thenReturn(Optional.of(testBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(inv -> inv.getArgument(0));

        Build result = stateManager.recordQueueExecutable(100L, 42);

        assertEquals(BuildStatus.BUILDING, result.getStatus());
        assertEquals(42, result.getJenkinsBuildNumber());
        assertNotNull(result.getStartedAt());
        verify(buildRepository).save(testBuild);

        ArgumentCaptor<InternalBuildDomainEvent> captor = ArgumentCaptor.forClass(InternalBuildDomainEvent.class);
        verify(eventPublisher, times(1)).publishEvent(captor.capture());

        InternalBuildDomainEvent event = captor.getValue();
        assertEquals(10L, event.getTrustedUserId());
        assertEquals(100L, event.getBuildId());
        assertEquals(BuildEventType.BUILD_STATUS_CHANGED, event.getEventType());
        assertEquals(100L, event.getData().get("buildId"));
        assertEquals(10L, event.getData().get("tenantId"));
        assertEquals("QUEUED", event.getData().get("previousStatus"));
        assertEquals("BUILDING", event.getData().get("status"));
        assertNotNull(event.getData().get("timestamp"));
    }

    @Test
    @DisplayName("Should not publish event if recordQueueExecutable is called on non-QUEUED build")
    void recordQueueExecutable_NotQueued_NoEvent() {
        testBuild.setStatus(BuildStatus.BUILDING);
        when(buildRepository.findById(100L)).thenReturn(Optional.of(testBuild));

        Build result = stateManager.recordQueueExecutable(100L, 42);

        assertEquals(BuildStatus.BUILDING, result.getStatus());
        verify(buildRepository, never()).save(any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    @DisplayName("Should not publish event if recordQueueExecutable cannot find build")
    void recordQueueExecutable_NotFound_NoEvent() {
        when(buildRepository.findById(999L)).thenReturn(Optional.empty());

        Build result = stateManager.recordQueueExecutable(999L, 42);

        assertNull(result);
        verify(buildRepository, never()).save(any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    @DisplayName("Should persist ABORTED status and publish InternalBuildDomainEvent when queue item is cancelled")
    void recordQueueCancelled_PublishesEvent() {
        testBuild.setStatus(BuildStatus.QUEUED);
        when(buildRepository.findById(100L)).thenReturn(Optional.of(testBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(inv -> inv.getArgument(0));

        Build result = stateManager.recordQueueCancelled(100L);

        assertEquals(BuildStatus.ABORTED, result.getStatus());
        assertNotNull(result.getCompletedAt());
        verify(buildRepository).save(testBuild);

        ArgumentCaptor<InternalBuildDomainEvent> captor = ArgumentCaptor.forClass(InternalBuildDomainEvent.class);
        verify(eventPublisher, times(1)).publishEvent(captor.capture());

        InternalBuildDomainEvent event = captor.getValue();
        assertEquals(10L, event.getTrustedUserId());
        assertEquals(100L, event.getBuildId());
        assertEquals(BuildEventType.BUILD_STATUS_CHANGED, event.getEventType());
        assertEquals("QUEUED", event.getData().get("previousStatus"));
        assertEquals("ABORTED", event.getData().get("status"));
    }

    @Test
    @DisplayName("Should not publish event if recordQueueCancelled is called on non-QUEUED build")
    void recordQueueCancelled_NotQueued_NoEvent() {
        testBuild.setStatus(BuildStatus.FAILED);
        when(buildRepository.findById(100L)).thenReturn(Optional.of(testBuild));

        Build result = stateManager.recordQueueCancelled(100L);

        assertEquals(BuildStatus.FAILED, result.getStatus());
        verify(buildRepository, never()).save(any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    @DisplayName("Event publication failure throws exception and does not swallow error")
    void eventPublishingFailure_ThrowsException() {
        testBuild.setStatus(BuildStatus.TRIGGERING);
        when(buildRepository.findById(100L)).thenReturn(Optional.of(testBuild));
        when(buildRepository.transitionTriggeringToQueued(eq(100L), eq(BuildStatus.TRIGGERING), eq(BuildStatus.QUEUED), any(), any())).thenReturn(1);
        doThrow(new RuntimeException("Event publishing error")).when(eventPublisher).publishEvent(any(Object.class));

        RuntimeException thrown = assertThrows(RuntimeException.class, () ->
                stateManager.recordTriggerSuccess(100L, "http://localhost:8081/queue/item/77/", 77L));

        assertEquals("Event publishing error", thrown.getMessage());
    }

    @Test
    @DisplayName("Diagnostics are sanitized before being published in event payload")
    void recordTriggerFailure_SanitizesSensitiveDiagnostic() {
        testBuild.setStatus(BuildStatus.TRIGGERING);
        when(buildRepository.findById(100L)).thenReturn(Optional.of(testBuild));
        when(buildRepository.save(any(Build.class))).thenAnswer(inv -> inv.getArgument(0));

        stateManager.recordTriggerFailure(100L, "Failed with token: ghp_ABCDEFGHIJKLMNOPQRSTUVWXYZ123456");

        ArgumentCaptor<InternalBuildDomainEvent> captor = ArgumentCaptor.forClass(InternalBuildDomainEvent.class);
        verify(eventPublisher, times(1)).publishEvent(captor.capture());

        InternalBuildDomainEvent event = captor.getValue();
        String diagnostic = (String) event.getData().get("diagnostic");
        assertNotNull(diagnostic);
        assertFalse(diagnostic.contains("ghp_ABCDEFGHIJKLMNOPQRSTUVWXYZ123456"));
        assertTrue(diagnostic.contains("REDACTED"));
    }

    @Test
    @DisplayName("recordTriggerUncertain: Terminal build status is never overwritten by late UNCERTAIN event")
    void recordTriggerUncertain_WhenAlreadyTerminal_DoesNotOverwrite() {
        testBuild.setStatus(BuildStatus.ABORTED);
        when(buildRepository.findById(100L)).thenReturn(Optional.of(testBuild));

        Build result = stateManager.recordTriggerUncertain(100L, "Late timeout");

        assertEquals(BuildStatus.ABORTED, result.getStatus());
        verify(buildRepository, never()).save(any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    @DisplayName("recordTriggerFailure: Terminal build status is never overwritten by late FAILED event")
    void recordTriggerFailure_WhenAlreadyTerminal_DoesNotOverwrite() {
        testBuild.setStatus(BuildStatus.SUCCESS);
        when(buildRepository.findById(100L)).thenReturn(Optional.of(testBuild));

        Build result = stateManager.recordTriggerFailure(100L, "Late error");

        assertEquals(BuildStatus.SUCCESS, result.getStatus());
        verify(buildRepository, never()).save(any());
        verify(eventPublisher, never()).publishEvent(any());
    }

    @Test
    @DisplayName("recordBuildCompleted: Terminal build status is never overwritten by late completion event")
    void recordBuildCompleted_WhenAlreadyTerminal_DoesNotOverwrite() {
        testBuild.setStatus(BuildStatus.ABORTED);
        when(buildRepository.findById(100L)).thenReturn(Optional.of(testBuild));

        Build result = stateManager.recordBuildCompleted(100L, BuildStatus.SUCCESS, "Late completed build");

        assertEquals(BuildStatus.ABORTED, result.getStatus());
        verify(buildRepository, never()).save(any());
        verify(eventPublisher, never()).publishEvent(any());
    }
}
