package com.platform.cicd.github;

import com.platform.cicd.repository.Repository;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import org.hibernate.annotations.CreationTimestamp;

import java.time.Instant;
import java.util.Objects;

@Entity
@Table(
    name = "webhook_deliveries",
    uniqueConstraints = {
        @UniqueConstraint(name = "uq_webhook_deliveries_id_repo", columnNames = {"id", "repository_id"})
    },
    indexes = {
        @Index(name = "idx_webhook_deliveries_repo", columnList = "repository_id"),
        @Index(name = "idx_webhook_deliveries_status", columnList = "processing_status"),
        @Index(name = "idx_webhook_deliveries_created_at", columnList = "created_at")
    }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@ToString(exclude = {"repository", "payload"})
public class WebhookDelivery {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "repository_id", referencedColumnName = "id", nullable = false)
    private Repository repository;

    @Column(name = "delivery_id", length = 64, nullable = false, unique = true)
    private String deliveryId;

    @Column(name = "event_type", length = 50, nullable = false)
    private String eventType;

    @Column(name = "sender_username", length = 100, nullable = false)
    private String senderUsername;

    @Column(name = "signature_verified", nullable = false)
    @Builder.Default
    private Boolean signatureVerified = false;

    @Enumerated(EnumType.STRING)
    @Column(name = "processing_status", length = 32, nullable = false)
    @Builder.Default
    private WebhookProcessingStatus processingStatus = WebhookProcessingStatus.RECEIVED;

    @Column(name = "attempt_count", nullable = false)
    @Builder.Default
    private Integer attemptCount = 1;

    @Column(name = "max_attempts", nullable = false)
    @Builder.Default
    private Integer maxAttempts = 3;

    @Column(name = "last_attempted_at")
    private Instant lastAttemptedAt;

    @Column(name = "processing_started_at")
    private Instant processingStartedAt;

    @Column(name = "next_retry_at")
    private Instant nextRetryAt;

    @Column(name = "error_message", columnDefinition = "TEXT")
    private String errorMessage;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @OneToOne(mappedBy = "webhookDelivery", cascade = CascadeType.ALL, fetch = FetchType.LAZY, orphanRemoval = true)
    private WebhookPayload payload;

    public void setPayload(WebhookPayload payload) {
        this.payload = payload;
        if (payload != null) {
            payload.setWebhookDelivery(this);
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        WebhookDelivery that = (WebhookDelivery) o;
        return deliveryId != null && Objects.equals(deliveryId, that.deliveryId);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }
}

