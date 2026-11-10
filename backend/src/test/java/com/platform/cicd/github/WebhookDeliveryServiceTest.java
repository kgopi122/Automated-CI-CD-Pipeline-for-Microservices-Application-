package com.platform.cicd.github;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class WebhookDeliveryServiceTest {

    @Mock
    private WebhookDeliveryRepository webhookDeliveryRepository;

    @Mock
    private com.platform.cicd.repository.RepositoryRepository repositoryRepository;

    @InjectMocks
    private WebhookDeliveryService webhookDeliveryService;

    private WebhookDelivery testDelivery;

    @BeforeEach
    void setUp() {
        testDelivery = WebhookDelivery.builder()
                .id(1L)
                .deliveryId("delivery-123")
                .processingStatus(WebhookProcessingStatus.PROCESSING)
                .attemptCount(1)
                .maxAttempts(3)
                .processingStartedAt(Instant.now())
                .build();
    }

    @Test
    @DisplayName("isLeaseExpired returns false when delivery is null or status is not PROCESSING")
    void isLeaseExpired_NotProcessing_ReturnsFalse() {
        assertFalse(webhookDeliveryService.isLeaseExpired(null));

        testDelivery.setProcessingStatus(WebhookProcessingStatus.PROCESSED);
        assertFalse(webhookDeliveryService.isLeaseExpired(testDelivery));

        testDelivery.setProcessingStatus(WebhookProcessingStatus.RETRY_PENDING);
        assertFalse(webhookDeliveryService.isLeaseExpired(testDelivery));
    }

    @Test
    @DisplayName("isLeaseExpired returns true when processingStartedAt is null")
    void isLeaseExpired_NullStartedAt_ReturnsTrue() {
        testDelivery.setProcessingStartedAt(null);
        assertTrue(webhookDeliveryService.isLeaseExpired(testDelivery));
    }

    @Test
    @DisplayName("isLeaseExpired returns false when lease is still fresh")
    void isLeaseExpired_FreshLease_ReturnsFalse() {
        testDelivery.setProcessingStartedAt(Instant.now().minus(Duration.ofMinutes(2)));
        assertFalse(webhookDeliveryService.isLeaseExpired(testDelivery, Duration.ofMinutes(5)));
    }

    @Test
    @DisplayName("isLeaseExpired returns true when lease duration has elapsed")
    void isLeaseExpired_ElapsedLease_ReturnsTrue() {
        testDelivery.setProcessingStartedAt(Instant.now().minus(Duration.ofMinutes(6)));
        assertTrue(webhookDeliveryService.isLeaseExpired(testDelivery, Duration.ofMinutes(5)));
    }

    @Test
    @DisplayName("claimDeliveryForRetry calls repository with atomic parameters")
    void claimDeliveryForRetry_EnforcesAtomicParameters() {
        Instant now = Instant.now();
        when(webhookDeliveryRepository.claimDeliveryForRetry(
                eq(1L),
                eq(WebhookProcessingStatus.RETRY_PENDING),
                eq(WebhookProcessingStatus.PROCESSING),
                eq(now)
        )).thenReturn(1);

        boolean claimed = webhookDeliveryService.claimDeliveryForRetry(1L, now);
        assertTrue(claimed);

        verify(webhookDeliveryRepository).claimDeliveryForRetry(1L, WebhookProcessingStatus.RETRY_PENDING, WebhookProcessingStatus.PROCESSING, now);
    }

    @Test
    @DisplayName("claimDeliveryForRetry with expectedStatus other than RETRY_PENDING throws IllegalArgumentException")
    void claimDeliveryForRetry_UnexpectedStatus_ThrowsIllegalArgumentException() {
        Instant now = Instant.now();
        WebhookProcessingStatus[] invalidStatuses = {
                WebhookProcessingStatus.PROCESSING,
                WebhookProcessingStatus.FAILED,
                WebhookProcessingStatus.RECEIVED,
                WebhookProcessingStatus.PROCESSED,
                WebhookProcessingStatus.IGNORED,
                WebhookProcessingStatus.ADMISSION_BLOCKED
        };

        for (WebhookProcessingStatus invalidStatus : invalidStatuses) {
            IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                    webhookDeliveryService.claimDeliveryForRetry(1L, invalidStatus, now)
            );
            assertTrue(ex.getMessage().contains("Retry claim only permits expectedStatus RETRY_PENDING"));
        }

        verify(webhookDeliveryRepository, never()).claimDeliveryForRetry(anyLong(), any(), any(), any());
    }

    @Test
    @DisplayName("recoverExpiredProcessingLease calls repository with cutoff and now")
    void recoverExpiredProcessingLease_CallsRepositoryWithCutoffAndNow() {
        when(webhookDeliveryRepository.recoverExpiredProcessingLease(
                eq(1L),
                eq(WebhookProcessingStatus.PROCESSING),
                eq(WebhookProcessingStatus.PROCESSING),
                any(Instant.class),
                any(Instant.class)
        )).thenReturn(1);

        boolean recovered = webhookDeliveryService.recoverExpiredProcessingLease(1L, Duration.ofMinutes(5));
        assertTrue(recovered);

        ArgumentCaptor<Instant> cutoffCaptor = ArgumentCaptor.forClass(Instant.class);
        ArgumentCaptor<Instant> nowCaptor = ArgumentCaptor.forClass(Instant.class);

        verify(webhookDeliveryRepository).recoverExpiredProcessingLease(
                eq(1L),
                eq(WebhookProcessingStatus.PROCESSING),
                eq(WebhookProcessingStatus.PROCESSING),
                cutoffCaptor.capture(),
                nowCaptor.capture()
        );

        Instant cutoff = cutoffCaptor.getValue();
        Instant now = nowCaptor.getValue();
        assertTrue(cutoff.isBefore(now));
        assertTrue(Duration.between(cutoff, now).toMinutes() >= 4);
    }

    @Test
    @DisplayName("recoverExpiredProcessingLease returns false when 0 rows updated")
    void recoverExpiredProcessingLease_ZeroRows_ReturnsFalse() {
        when(webhookDeliveryRepository.recoverExpiredProcessingLease(
                eq(1L),
                eq(WebhookProcessingStatus.PROCESSING),
                eq(WebhookProcessingStatus.PROCESSING),
                any(Instant.class),
                any(Instant.class)
        )).thenReturn(0);

        boolean recovered = webhookDeliveryService.recoverExpiredProcessingLease(1L, Duration.ofMinutes(5));
        assertFalse(recovered);
    }

    @Test
    @DisplayName("registerDelivery assigns processingStartedAt ONLY when delivery genuinely enters PROCESSING")
    void registerDelivery_GenuinelyEntersProcessing_SetsProcessingStartedAt() {
        com.platform.cicd.repository.Repository repo = com.platform.cicd.repository.Repository.builder().id(10L).build();
        when(webhookDeliveryRepository.existsByDeliveryId("del-proc")).thenReturn(false);
        when(repositoryRepository.findById(10L)).thenReturn(Optional.of(repo));
        when(webhookDeliveryRepository.save(any(WebhookDelivery.class))).thenAnswer(inv -> inv.getArgument(0));

        WebhookDelivery result = webhookDeliveryService.registerDelivery(
                10L, "del-proc", "push", "octocat", true
        );

        assertNotNull(result);
        assertEquals(WebhookProcessingStatus.PROCESSING, result.getProcessingStatus());
        assertNotNull(result.getProcessingStartedAt(), "Processing lease MUST be set when genuinely entering PROCESSING");
        assertNotNull(result.getLastAttemptedAt());
        assertEquals(1, result.getAttemptCount());
    }

    @Test
    @DisplayName("registerDelivery does NOT assign a processing lease when merely RECEIVED or waiting")
    void registerDelivery_MerelyReceivedOrWaiting_DoesNotAssignProcessingLease() {
        com.platform.cicd.repository.Repository repo = com.platform.cicd.repository.Repository.builder().id(10L).build();
        when(webhookDeliveryRepository.existsByDeliveryId("del-recv")).thenReturn(false);
        when(repositoryRepository.findById(10L)).thenReturn(Optional.of(repo));
        when(webhookDeliveryRepository.save(any(WebhookDelivery.class))).thenAnswer(inv -> inv.getArgument(0));

        WebhookDelivery result = webhookDeliveryService.registerDelivery(
                10L, "del-recv", "push", "octocat", true, WebhookProcessingStatus.RECEIVED
        );

        assertNotNull(result);
        assertEquals(WebhookProcessingStatus.RECEIVED, result.getProcessingStatus());
        assertNull(result.getProcessingStartedAt(), "Deliveries merely RECEIVED or waiting MUST NOT have a processing lease");
        assertNull(result.getLastAttemptedAt());
        assertEquals(0, result.getAttemptCount());
    }

    @Test
    @DisplayName("registerDelivery does NOT assign a processing lease when signature verification fails")
    void registerDelivery_SignatureFailed_DoesNotAssignProcessingLease() {
        com.platform.cicd.repository.Repository repo = com.platform.cicd.repository.Repository.builder().id(10L).build();
        when(webhookDeliveryRepository.existsByDeliveryId("del-fail")).thenReturn(false);
        when(repositoryRepository.findById(10L)).thenReturn(Optional.of(repo));
        when(webhookDeliveryRepository.save(any(WebhookDelivery.class))).thenAnswer(inv -> inv.getArgument(0));

        WebhookDelivery result = webhookDeliveryService.registerDelivery(
                10L, "del-fail", "push", "octocat", false
        );

        assertNotNull(result);
        assertEquals(WebhookProcessingStatus.FAILED, result.getProcessingStatus());
        assertNull(result.getProcessingStartedAt(), "Failed deliveries MUST NOT have a processing lease");
        assertEquals(1, result.getAttemptCount());
    }

    @Test
    @DisplayName("updateProcessingStatus clears processingStartedAt when transitioning away from PROCESSING")
    void updateProcessingStatus_TransitionAwayFromProcessing_ClearsProcessingStartedAt() {
        when(webhookDeliveryRepository.findById(1L)).thenReturn(Optional.of(testDelivery));
        when(webhookDeliveryRepository.save(any(WebhookDelivery.class))).thenAnswer(inv -> inv.getArgument(0));

        WebhookDelivery result = webhookDeliveryService.updateProcessingStatus(
                1L, WebhookProcessingStatus.PROCESSED, "Completed successfully"
        );

        assertEquals(WebhookProcessingStatus.PROCESSED, result.getProcessingStatus());
        assertNull(result.getProcessingStartedAt(), "Lease MUST be cleared when leaving PROCESSING status");
    }

    @Test
    @DisplayName("updateProcessingStatus sets processingStartedAt when transitioning to PROCESSING")
    void updateProcessingStatus_TransitionToProcessing_SetsProcessingStartedAt() {
        testDelivery.setProcessingStatus(WebhookProcessingStatus.RECEIVED);
        testDelivery.setProcessingStartedAt(null);

        when(webhookDeliveryRepository.findById(1L)).thenReturn(Optional.of(testDelivery));
        when(webhookDeliveryRepository.save(any(WebhookDelivery.class))).thenAnswer(inv -> inv.getArgument(0));

        WebhookDelivery result = webhookDeliveryService.updateProcessingStatus(
                1L, WebhookProcessingStatus.PROCESSING, null
        );

        assertEquals(WebhookProcessingStatus.PROCESSING, result.getProcessingStatus());
        assertNotNull(result.getProcessingStartedAt(), "Lease MUST be initialized when transitioning to PROCESSING");
    }

    @Test
    @DisplayName("markForRetry with valid nextRetryAt updates status, increments attempt count, sets nextRetryAt and clears lease")
    void markForRetry_ValidNextRetryAt_Succeeds() {
        Instant nextRetry = Instant.now().plus(Duration.ofMinutes(1));
        testDelivery.setProcessingStatus(WebhookProcessingStatus.PROCESSING);
        testDelivery.setProcessingStartedAt(Instant.now());
        testDelivery.setAttemptCount(1);

        when(webhookDeliveryRepository.findById(1L)).thenReturn(Optional.of(testDelivery));
        when(webhookDeliveryRepository.save(any(WebhookDelivery.class))).thenAnswer(inv -> inv.getArgument(0));

        WebhookDelivery result = webhookDeliveryService.markForRetry(1L, nextRetry, "Transient DB failure");

        assertEquals(WebhookProcessingStatus.RETRY_PENDING, result.getProcessingStatus());
        assertEquals(1, result.getAttemptCount());
        assertEquals(nextRetry, result.getNextRetryAt());
        assertNull(result.getProcessingStartedAt(), "Processing lease MUST be cleared when entering RETRY_PENDING");
        assertNotNull(result.getLastAttemptedAt());
        assertEquals("Transient DB failure", result.getErrorMessage());
    }

    @Test
    @DisplayName("markForRetry with null nextRetryAt throws IllegalArgumentException")
    void markForRetry_NullNextRetryAt_ThrowsIllegalArgumentException() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                webhookDeliveryService.markForRetry(1L, null, "Error message")
        );
        assertTrue(ex.getMessage().contains("nextRetryAt must not be null"));
        verify(webhookDeliveryRepository, never()).save(any());
    }

    @Test
    @DisplayName("updateProcessingStatus with RETRY_PENDING throws IllegalArgumentException")
    void updateProcessingStatus_RetryPending_ThrowsIllegalArgumentException() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                webhookDeliveryService.updateProcessingStatus(1L, WebhookProcessingStatus.RETRY_PENDING, "Direct transition")
        );
        assertTrue(ex.getMessage().contains("Use markForRetry(...) to transition to RETRY_PENDING"));
        verify(webhookDeliveryRepository, never()).save(any());
    }

    @Test
    @DisplayName("updateProcessingStatus transitioning away from RETRY_PENDING clears nextRetryAt")
    void updateProcessingStatus_TransitionAwayFromRetryPending_ClearsNextRetryAt() {
        testDelivery.setProcessingStatus(WebhookProcessingStatus.RETRY_PENDING);
        testDelivery.setNextRetryAt(Instant.now().plus(Duration.ofMinutes(5)));

        when(webhookDeliveryRepository.findById(1L)).thenReturn(Optional.of(testDelivery));
        when(webhookDeliveryRepository.save(any(WebhookDelivery.class))).thenAnswer(inv -> inv.getArgument(0));

        WebhookDelivery result = webhookDeliveryService.updateProcessingStatus(
                1L, WebhookProcessingStatus.FAILED, "Terminal failure"
        );

        assertEquals(WebhookProcessingStatus.FAILED, result.getProcessingStatus());
        assertNull(result.getNextRetryAt(), "nextRetryAt MUST be cleared when leaving RETRY_PENDING");
    }

    @Test
    @DisplayName("registerDelivery with RETRY_PENDING initialStatus throws IllegalArgumentException")
    void registerDelivery_RetryPending_ThrowsIllegalArgumentException() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                webhookDeliveryService.registerDelivery(
                        10L, "del-invalid-init", "push", "octocat", true, WebhookProcessingStatus.RETRY_PENDING
                )
        );
        assertTrue(ex.getMessage().contains("Deliveries cannot be registered directly in RETRY_PENDING status"));
        verify(webhookDeliveryRepository, never()).save(any());
    }

    @Test
    @DisplayName("recoverInconsistentRetryDelivery with moveToTerminalFailed=true transitions to FAILED and clears nextRetryAt")
    void recoverInconsistentRetryDelivery_MoveToTerminalFailed_Succeeds() {
        testDelivery.setProcessingStatus(WebhookProcessingStatus.RETRY_PENDING);
        testDelivery.setNextRetryAt(null);

        when(webhookDeliveryRepository.findById(1L)).thenReturn(Optional.of(testDelivery));
        when(webhookDeliveryRepository.save(any(WebhookDelivery.class))).thenAnswer(inv -> inv.getArgument(0));

        WebhookDelivery result = webhookDeliveryService.recoverInconsistentRetryDelivery(1L, true);

        assertEquals(WebhookProcessingStatus.FAILED, result.getProcessingStatus());
        assertNull(result.getNextRetryAt());
        assertNull(result.getProcessingStartedAt());
        assertTrue(result.getErrorMessage().contains("Inconsistent retry record recovered to terminal state: missing next_retry_at"));
    }

    @Test
    @DisplayName("recoverInconsistentRetryDelivery with moveToTerminalFailed=false assigns future timestamp when attempts remain")
    void recoverInconsistentRetryDelivery_FutureSchedule_AttemptsRemaining() {
        testDelivery.setProcessingStatus(WebhookProcessingStatus.RETRY_PENDING);
        testDelivery.setNextRetryAt(null);
        testDelivery.setAttemptCount(1);
        testDelivery.setMaxAttempts(3);

        when(webhookDeliveryRepository.findById(1L)).thenReturn(Optional.of(testDelivery));
        when(webhookDeliveryRepository.save(any(WebhookDelivery.class))).thenAnswer(inv -> inv.getArgument(0));

        Instant before = Instant.now();
        WebhookDelivery result = webhookDeliveryService.recoverInconsistentRetryDelivery(1L, false);

        assertEquals(WebhookProcessingStatus.RETRY_PENDING, result.getProcessingStatus());
        assertNotNull(result.getNextRetryAt());
        assertTrue(result.getNextRetryAt().isAfter(before));
        assertTrue(result.getErrorMessage().contains("Inconsistent retry record recovered to scheduled state: assigned explicit backoff"));
    }

    @Test
    @DisplayName("recoverInconsistentRetryDelivery with moveToTerminalFailed=false moves to FAILED when attempts exhausted")
    void recoverInconsistentRetryDelivery_FutureSchedule_AttemptsExhausted() {
        testDelivery.setProcessingStatus(WebhookProcessingStatus.RETRY_PENDING);
        testDelivery.setNextRetryAt(null);
        testDelivery.setAttemptCount(3);
        testDelivery.setMaxAttempts(3);

        when(webhookDeliveryRepository.findById(1L)).thenReturn(Optional.of(testDelivery));
        when(webhookDeliveryRepository.save(any(WebhookDelivery.class))).thenAnswer(inv -> inv.getArgument(0));

        WebhookDelivery result = webhookDeliveryService.recoverInconsistentRetryDelivery(1L, false);

        assertEquals(WebhookProcessingStatus.FAILED, result.getProcessingStatus());
        assertNull(result.getNextRetryAt());
        assertTrue(result.getErrorMessage().contains("Inconsistent retry record recovered to terminal state: missing next_retry_at (attempts 3/3)"));
    }

    @Test
    @DisplayName("reconcileInconsistentRetryDeliveries reconciles all inconsistent records")
    void reconcileInconsistentRetryDeliveries_ReconcilesAll() {
        WebhookDelivery delivery1 = WebhookDelivery.builder()
                .id(101L)
                .processingStatus(WebhookProcessingStatus.RETRY_PENDING)
                .nextRetryAt(null)
                .attemptCount(1)
                .maxAttempts(3)
                .build();
        WebhookDelivery delivery2 = WebhookDelivery.builder()
                .id(102L)
                .processingStatus(WebhookProcessingStatus.RETRY_PENDING)
                .nextRetryAt(null)
                .attemptCount(3)
                .maxAttempts(3)
                .build();

        when(webhookDeliveryRepository.findInconsistentRetryDeliveries(WebhookProcessingStatus.RETRY_PENDING))
                .thenReturn(List.of(delivery1, delivery2));
        when(webhookDeliveryRepository.findById(101L)).thenReturn(Optional.of(delivery1));
        when(webhookDeliveryRepository.findById(102L)).thenReturn(Optional.of(delivery2));
        when(webhookDeliveryRepository.save(any(WebhookDelivery.class))).thenAnswer(inv -> inv.getArgument(0));

        List<WebhookDelivery> reconciled = webhookDeliveryService.reconcileInconsistentRetryDeliveries(true);

        assertEquals(2, reconciled.size());
        assertEquals(WebhookProcessingStatus.FAILED, delivery1.getProcessingStatus());
        assertEquals(WebhookProcessingStatus.FAILED, delivery2.getProcessingStatus());
    }
}

