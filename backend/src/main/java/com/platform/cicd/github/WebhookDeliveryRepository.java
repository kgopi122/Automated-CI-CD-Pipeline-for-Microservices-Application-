package com.platform.cicd.github;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public interface WebhookDeliveryRepository extends JpaRepository<WebhookDelivery, Long> {

    Optional<WebhookDelivery> findByDeliveryId(String deliveryId);

    boolean existsByDeliveryId(String deliveryId);

    List<WebhookDelivery> findByRepositoryIdAndRepositoryUserIdOrderByCreatedAtDesc(Long repositoryId, Long userId);

    List<WebhookDelivery> findByCreatedAtBefore(Instant cutoff);

    List<WebhookDelivery> findByProcessingStatusAndNextRetryAtBefore(WebhookProcessingStatus status, Instant cutoff);

    @Query("SELECT d FROM WebhookDelivery d WHERE d.processingStatus = :status AND (d.processingStartedAt IS NULL OR d.processingStartedAt <= :leaseCutoff)")
    List<WebhookDelivery> findExpiredLeases(@Param("status") WebhookProcessingStatus status, @Param("leaseCutoff") Instant leaseCutoff);

    @Query("SELECT d FROM WebhookDelivery d WHERE d.processingStatus = :status AND d.nextRetryAt IS NULL")
    List<WebhookDelivery> findInconsistentRetryDeliveries(@Param("status") WebhookProcessingStatus status);

    @Modifying
    @Query("UPDATE WebhookDelivery d SET d.processingStatus = com.platform.cicd.github.WebhookProcessingStatus.PROCESSING, " +
           "d.attemptCount = d.attemptCount + 1, d.lastAttemptedAt = :now, " +
           "d.processingStartedAt = :now, d.nextRetryAt = NULL " +
           "WHERE d.id = :id AND d.processingStatus = :expectedStatus " +
           "AND d.processingStatus = com.platform.cicd.github.WebhookProcessingStatus.RETRY_PENDING " +
           "AND d.attemptCount < d.maxAttempts AND d.nextRetryAt IS NOT NULL AND d.nextRetryAt <= :now")
    int claimDeliveryForRetry(@Param("id") Long id,
                              @Param("expectedStatus") WebhookProcessingStatus expectedStatus,
                              @Param("newStatus") WebhookProcessingStatus newStatus,
                              @Param("now") Instant now);

    @Modifying
    @Query("UPDATE WebhookDelivery d SET d.processingStatus = :newStatus, d.attemptCount = d.attemptCount + 1, d.lastAttemptedAt = :now, d.processingStartedAt = :now WHERE d.id = :id AND d.processingStatus = :expectedStatus AND d.attemptCount < d.maxAttempts AND (d.processingStartedAt IS NULL OR d.processingStartedAt <= :leaseCutoff)")
    int recoverExpiredProcessingLease(@Param("id") Long id,
                                      @Param("expectedStatus") WebhookProcessingStatus expectedStatus,
                                      @Param("newStatus") WebhookProcessingStatus newStatus,
                                      @Param("leaseCutoff") Instant leaseCutoff,
                                      @Param("now") Instant now);
}

