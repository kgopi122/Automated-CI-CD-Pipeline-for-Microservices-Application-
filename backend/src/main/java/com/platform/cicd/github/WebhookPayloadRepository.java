package com.platform.cicd.github;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public interface WebhookPayloadRepository extends JpaRepository<WebhookPayload, Long> {

    Optional<WebhookPayload> findByWebhookDeliveryId(Long webhookDeliveryId);

    List<WebhookPayload> findByCreatedAtBefore(Instant cutoff);

    void deleteByCreatedAtBefore(Instant cutoff);
}

