package com.platform.cicd.github;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildService;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.docker.resource.BuildAdmissionRejectedException;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.pipeline.PipelineRepository;
import com.platform.cicd.pipeline.PipelineTriggerType;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.repository.RepositoryConfiguration;
import com.platform.cicd.repository.RepositoryRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;

import java.net.ConnectException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Service
@RequiredArgsConstructor
@Slf4j
public class GithubWebhookService {

    private final WebhookDeliveryRepository webhookDeliveryRepository;
    private final WebhookDeliveryService webhookDeliveryService;
    private final WebhookPayloadService webhookPayloadService;
    private final RepositoryRepository repositoryRepository;
    private final PipelineRepository pipelineRepository;
    private final BuildRepository buildRepository;
    private final BuildService buildService;
    private final GithubWebhookSignatureService signatureService;
    private final ObjectMapper objectMapper;

    /**
     * Determines whether an exception constitutes a transient infrastructure failure.
     */
    public static boolean isTransientFailure(Throwable t) {
        if (t == null) return false;
        Throwable curr = t;
        while (curr != null) {
            if (curr instanceof TransientDataAccessException
                    || curr instanceof DataAccessResourceFailureException
                    || curr instanceof TransactionException
                    || curr instanceof jakarta.persistence.LockTimeoutException
                    || curr instanceof jakarta.persistence.PessimisticLockException
                    || curr instanceof SocketTimeoutException
                    || curr instanceof ConnectException) {
                return true;
            }
            curr = curr.getCause();
        }
        return false;
    }

    /**
     * Validates signature before processing webhook.
     */
    public GithubWebhookResponse processWebhook(String deliveryId, String eventType, String signature, byte[] rawPayload) {
        if (signature == null || signature.isBlank() || rawPayload == null || !signatureService.verifySignature(rawPayload, signature)) {
            throw new BadCredentialsException("Invalid webhook signature");
        }
        return processWebhook(deliveryId, eventType, rawPayload);
    }

    /**
     * Processes an incoming GitHub webhook delivery.
     * Enforces deduplication, distinguishes retry from duplicate receipt,
     * stores delivery metadata and payload, evaluates pipeline trigger settings,
     * and creates builds with bounded retry and reconciliation support.
     */
    public GithubWebhookResponse processWebhook(String deliveryId, String eventType, byte[] rawPayload) {
        if (deliveryId == null || deliveryId.isBlank()) {
            throw new IllegalArgumentException("Webhook delivery ID is required");
        }
        if (eventType == null || eventType.isBlank()) {
            throw new IllegalArgumentException("Webhook event type is required");
        }
        if (rawPayload == null || rawPayload.length == 0) {
            throw new IllegalArgumentException("Webhook payload cannot be empty");
        }

        String cleanDeliveryId = deliveryId.trim();
        String cleanEventType = eventType.trim();

        // Check for existing delivery: distinguish duplicate from retry
        Optional<WebhookDelivery> existingOpt = webhookDeliveryRepository.findByDeliveryId(cleanDeliveryId);
        if (existingOpt.isPresent()) {
            WebhookDelivery existing = existingOpt.get();
            WebhookProcessingStatus status = existing.getProcessingStatus();

            // Terminal states represent finalized deliveries -> DUPLICATE receipt
            if (status == WebhookProcessingStatus.PROCESSED
                    || status == WebhookProcessingStatus.IGNORED
                    || status == WebhookProcessingStatus.ADMISSION_BLOCKED
                    || status == WebhookProcessingStatus.FAILED) {
                log.info("Duplicate webhook delivery received for finalized delivery {}: status={}", cleanDeliveryId, status);
                return GithubWebhookResponse.builder()
                        .status("DUPLICATE")
                        .deliveryId(cleanDeliveryId)
                        .message("Webhook delivery already received and finalized with status: " + status)
                        .build();
            }

            // In-flight processing state -> check lease expiration
            if (status == WebhookProcessingStatus.PROCESSING || status == WebhookProcessingStatus.RECEIVED) {
                if (webhookDeliveryService.isLeaseExpired(existing)) {
                    log.warn("Webhook delivery {} was left in {} with expired processing lease; attempting recovery",
                            cleanDeliveryId, status);
                    return recoverExpiredLease(existing, cleanEventType, rawPayload);
                }
                log.info("Webhook delivery {} is currently being processed under an active lease", cleanDeliveryId);
                return GithubWebhookResponse.builder()
                        .status("IN_FLIGHT")
                        .deliveryId(cleanDeliveryId)
                        .message("Webhook delivery is currently being processed under an active lease")
                        .build();
            }

            // Retryable state: RETRY_PENDING
            if (status == WebhookProcessingStatus.RETRY_PENDING) {
                int nextAttempt = (existing.getAttemptCount() != null ? existing.getAttemptCount() : 1) + 1;
                log.info("Retry attempt received for webhook delivery {}: attempt {}/{}",
                        cleanDeliveryId, nextAttempt, existing.getMaxAttempts());
                return processRetry(existing, cleanEventType, rawPayload);
            }
        } else if (webhookDeliveryRepository.existsByDeliveryId(cleanDeliveryId)) {
            log.info("Duplicate webhook delivery received: {}", cleanDeliveryId);
            return GithubWebhookResponse.builder()
                    .status("DUPLICATE")
                    .deliveryId(cleanDeliveryId)
                    .message("Webhook delivery already received")
                    .build();
        }

        // Parse JSON payload
        GithubWebhookPayload payload;
        try {
            payload = objectMapper.readValue(rawPayload, GithubWebhookPayload.class);
        } catch (Exception e) {
            log.warn("Failed to parse webhook JSON for delivery {}: {}", cleanDeliveryId, e.getMessage());
            throw new IllegalArgumentException("Invalid webhook JSON payload");
        }

        if (payload == null || payload.getRepository() == null || payload.getRepository().getId() == null) {
            log.info("Webhook delivery {} contains no repository identifier; ignoring", cleanDeliveryId);
            return GithubWebhookResponse.builder()
                    .status("IGNORED")
                    .deliveryId(cleanDeliveryId)
                    .message("Payload contains no repository information")
                    .build();
        }

        Long githubRepoId = payload.getRepository().getId();
        String senderUsername = (payload.getSender() != null && payload.getSender().getLogin() != null && !payload.getSender().getLogin().isBlank())
                ? payload.getSender().getLogin().trim()
                : "unknown";

        // Find active repository
        List<Repository> repositories = repositoryRepository.findByGithubRepoIdAndIsActiveTrue(githubRepoId);
        if (repositories.isEmpty()) {
            log.info("Repository with GitHub ID {} is unlinked or inactive; ignoring delivery {}", githubRepoId, cleanDeliveryId);
            return GithubWebhookResponse.builder()
                    .status("IGNORED")
                    .deliveryId(cleanDeliveryId)
                    .message("Repository not linked or inactive")
                    .build();
        }

        Repository repository = repositories.get(0);

        // Register delivery metadata
        WebhookDelivery delivery;
        try {
            delivery = webhookDeliveryService.registerDelivery(
                    repository.getId(),
                    cleanDeliveryId,
                    cleanEventType,
                    senderUsername,
                    true
            );
        } catch (ResourceConflictException | DataIntegrityViolationException ex) {
            log.info("Concurrent duplicate delivery received for delivery ID: {}", cleanDeliveryId);
            return GithubWebhookResponse.builder()
                    .status("DUPLICATE")
                    .deliveryId(cleanDeliveryId)
                    .message("Webhook delivery already received")
                    .build();
        }

        // Persist payload
        try {
            String payloadJson = new String(rawPayload, StandardCharsets.UTF_8);
            webhookPayloadService.savePayload(delivery.getId(), payloadJson);
        } catch (Exception e) {
            log.warn("Failed to persist payload for delivery {}: {}", cleanDeliveryId, e.getMessage());
        }

        // Evaluate event and trigger builds
        return executeDelivery(delivery, repository, payload, cleanDeliveryId, senderUsername, cleanEventType);
    }

    /**
     * Reconciles or processes a retry of a previously failed delivery in RETRY_PENDING state.
     */
    public GithubWebhookResponse processRetry(WebhookDelivery delivery, String eventType, byte[] rawPayload) {
        String deliveryId = delivery.getDeliveryId();
        int currentAttempts = delivery.getAttemptCount() != null ? delivery.getAttemptCount() : 1;
        int maxAttempts = delivery.getMaxAttempts() != null ? delivery.getMaxAttempts() : 3;

        // Check if max attempts already reached
        if (currentAttempts >= maxAttempts) {
            log.warn("Webhook delivery {} has exhausted max retry attempts ({})", deliveryId, maxAttempts);
            webhookDeliveryService.updateProcessingStatus(
                    delivery.getId(),
                    WebhookProcessingStatus.FAILED,
                    "Max retry attempts (" + maxAttempts + ") exhausted"
            );
            return GithubWebhookResponse.builder()
                    .status("FAILED")
                    .deliveryId(deliveryId)
                    .message("Max retry attempts exhausted")
                    .build();
        }

        // Invariant check & safe recovery: Invalid retry records with NULL timestamps must not be claimed immediately.
        if (delivery.getNextRetryAt() == null) {
            String diagnostic = "Inconsistent retry record: delivery in RETRY_PENDING has NULL next_retry_at";
            log.warn("Webhook delivery {}: {}", deliveryId, diagnostic);
            webhookDeliveryService.recoverInconsistentRetryDelivery(delivery.getId(), true);
            return GithubWebhookResponse.builder()
                    .status("FAILED")
                    .deliveryId(deliveryId)
                    .message("Inconsistent retry record terminated: missing next_retry_at")
                    .build();
        }

        // Check if retry backoff window is still pending
        Instant now = Instant.now();
        if (delivery.getNextRetryAt().isAfter(now)) {
            log.info("Retry attempt received for delivery {} before backoff window elapsed (next retry: {})",
                    deliveryId, delivery.getNextRetryAt());
            return GithubWebhookResponse.builder()
                    .status("RETRY_PENDING")
                    .deliveryId(deliveryId)
                    .message("Retry backoff interval pending")
                    .build();
        }

        // Attempt atomic claim for retry (enforces next_retry_at IS NOT NULL AND next_retry_at <= :now at DB level)
        boolean claimed = webhookDeliveryService.claimDeliveryForRetry(delivery.getId());
        if (!claimed) {
            log.warn("Failed to claim webhook delivery {} for retry (concurrent execution or state changed)", deliveryId);
            return GithubWebhookResponse.builder()
                    .status("IN_FLIGHT")
                    .deliveryId(deliveryId)
                    .message("Concurrent retry attempt in progress")
                    .build();
        }

        // Increment local attempt count and reflect claimed PROCESSING state
        delivery.setAttemptCount(currentAttempts + 1);
        delivery.setProcessingStatus(WebhookProcessingStatus.PROCESSING);
        delivery.setProcessingStartedAt(now);
        delivery.setNextRetryAt(null);

        // Parse payload (from rawPayload or stored payload)
        GithubWebhookPayload payload;
        try {
            if (rawPayload != null && rawPayload.length > 0) {
                payload = objectMapper.readValue(rawPayload, GithubWebhookPayload.class);
            } else {
                WebhookPayload stored = webhookPayloadService.getPayloadByDeliveryId(delivery.getId());
                payload = objectMapper.readValue(stored.getPayloadJson(), GithubWebhookPayload.class);
            }
        } catch (Exception e) {
            log.error("Failed to parse payload during retry for delivery {}: {}", deliveryId, e.getMessage());
            webhookDeliveryService.updateProcessingStatus(delivery.getId(), WebhookProcessingStatus.FAILED, "Payload parse failed on retry: " + e.getMessage());
            return GithubWebhookResponse.builder()
                    .status("FAILED")
                    .deliveryId(deliveryId)
                    .message("Failed to parse payload on retry")
                    .build();
        }

        return executeDelivery(delivery, delivery.getRepository(), payload, deliveryId, delivery.getSenderUsername(), eventType);
    }

    /**
     * Recovers an expired processing lease on a delivery stuck in PROCESSING/RECEIVED.
     * Atomically claims the lease, increments attempt count, and resumes execution.
     */
    public GithubWebhookResponse recoverExpiredLease(WebhookDelivery delivery, String eventType, byte[] rawPayload) {
        String deliveryId = delivery.getDeliveryId();
        int currentAttempts = delivery.getAttemptCount() != null ? delivery.getAttemptCount() : 1;
        int maxAttempts = delivery.getMaxAttempts() != null ? delivery.getMaxAttempts() : 3;

        // Check if max attempts already reached
        if (currentAttempts >= maxAttempts) {
            log.warn("Webhook delivery {} has exhausted max retry attempts ({}) during lease recovery", deliveryId, maxAttempts);
            webhookDeliveryService.updateProcessingStatus(
                    delivery.getId(),
                    WebhookProcessingStatus.FAILED,
                    "Max retry attempts (" + maxAttempts + ") exhausted during lease recovery"
            );
            return GithubWebhookResponse.builder()
                    .status("FAILED")
                    .deliveryId(deliveryId)
                    .message("Max retry attempts exhausted")
                    .build();
        }

        // Attempt atomic lease recovery
        boolean recovered = webhookDeliveryService.recoverExpiredProcessingLease(delivery.getId());
        if (!recovered) {
            log.warn("Failed to recover expired processing lease for webhook delivery {} (concurrent recovery or state changed)", deliveryId);
            return GithubWebhookResponse.builder()
                    .status("IN_FLIGHT")
                    .deliveryId(deliveryId)
                    .message("Concurrent processing or recovery in progress")
                    .build();
        }

        // Increment local attempt count to reflect the recovered attempt
        delivery.setAttemptCount(currentAttempts + 1);

        // Parse payload (from rawPayload or stored payload)
        GithubWebhookPayload payload;
        try {
            if (rawPayload != null && rawPayload.length > 0) {
                payload = objectMapper.readValue(rawPayload, GithubWebhookPayload.class);
            } else {
                WebhookPayload stored = webhookPayloadService.getPayloadByDeliveryId(delivery.getId());
                payload = objectMapper.readValue(stored.getPayloadJson(), GithubWebhookPayload.class);
            }
        } catch (Exception e) {
            log.error("Failed to parse payload during lease recovery for delivery {}: {}", deliveryId, e.getMessage());
            webhookDeliveryService.updateProcessingStatus(delivery.getId(), WebhookProcessingStatus.FAILED, "Payload parse failed on lease recovery: " + e.getMessage());
            return GithubWebhookResponse.builder()
                    .status("FAILED")
                    .deliveryId(deliveryId)
                    .message("Failed to parse payload on lease recovery")
                    .build();
        }

        Repository repo = delivery.getRepository();
        if (repo == null && payload != null && payload.getRepository() != null && payload.getRepository().getId() != null) {
            List<Repository> repos = repositoryRepository.findByGithubRepoIdAndIsActiveTrue(payload.getRepository().getId());
            if (!repos.isEmpty()) {
                repo = repos.get(0);
            }
        }

        String sender = delivery.getSenderUsername();
        if ((sender == null || sender.isBlank()) && payload != null && payload.getSender() != null) {
            sender = payload.getSender().getLogin();
        }

        return executeDelivery(delivery, repo, payload, deliveryId, sender, eventType);
    }

    private GithubWebhookResponse executeDelivery(WebhookDelivery delivery,
                                                  Repository repository,
                                                  GithubWebhookPayload payload,
                                                  String deliveryId,
                                                  String senderUsername,
                                                  String eventType) {
        if ("push".equalsIgnoreCase(eventType)) {
            return handlePushEvent(delivery, repository, payload, deliveryId, senderUsername);
        } else if ("pull_request".equalsIgnoreCase(eventType)) {
            return handlePullRequestEvent(delivery, repository, payload, deliveryId, senderUsername);
        } else if ("ping".equalsIgnoreCase(eventType)) {
            webhookDeliveryService.updateProcessingStatus(delivery.getId(), WebhookProcessingStatus.PROCESSED, "Ping acknowledged");
            return GithubWebhookResponse.builder()
                    .status("PROCESSED")
                    .deliveryId(deliveryId)
                    .message("Ping event acknowledged")
                    .build();
        } else {
            webhookDeliveryService.updateProcessingStatus(delivery.getId(), WebhookProcessingStatus.IGNORED, "Unsupported event type: " + eventType);
            return GithubWebhookResponse.builder()
                    .status("IGNORED")
                    .deliveryId(deliveryId)
                    .message("Unsupported event type: " + eventType)
                    .build();
        }
    }

    private GithubWebhookResponse handlePushEvent(WebhookDelivery delivery,
                                                  Repository repository,
                                                  GithubWebhookPayload payload,
                                                  String deliveryId,
                                                  String senderUsername) {
        String branch = null;
        try {
            if (Boolean.TRUE.equals(payload.getDeleted())) {
                webhookDeliveryService.updateProcessingStatus(delivery.getId(), WebhookProcessingStatus.IGNORED, "Branch deletion push event ignored");
                return GithubWebhookResponse.builder()
                        .status("IGNORED")
                        .deliveryId(deliveryId)
                        .message("Branch deletion event ignored")
                        .build();
            }

            String ref = payload.getRef();
            if (ref == null || !ref.startsWith("refs/heads/")) {
                webhookDeliveryService.updateProcessingStatus(delivery.getId(), WebhookProcessingStatus.IGNORED, "Push event is not for a branch: " + ref);
                return GithubWebhookResponse.builder()
                        .status("IGNORED")
                        .deliveryId(deliveryId)
                        .message("Not a branch push event")
                        .build();
            }

            branch = ref.substring("refs/heads/".length()).trim();

            RepositoryConfiguration config = repository.getConfiguration();
            if (config != null) {
                if (Boolean.FALSE.equals(config.getAutoDeployEnabled())) {
                    webhookDeliveryService.updateProcessingStatus(delivery.getId(), WebhookProcessingStatus.IGNORED, "Auto-deploy is disabled for repository");
                    return GithubWebhookResponse.builder()
                            .status("IGNORED")
                            .deliveryId(deliveryId)
                            .message("Auto deploy disabled")
                            .build();
                }

                if (config.getAutoDeployBranch() != null && !config.getAutoDeployBranch().isBlank()) {
                    if (!config.getAutoDeployBranch().equals(branch)) {
                        webhookDeliveryService.updateProcessingStatus(delivery.getId(), WebhookProcessingStatus.IGNORED,
                                "Branch '" + branch + "' does not match autoDeployBranch '" + config.getAutoDeployBranch() + "'");
                        return GithubWebhookResponse.builder()
                                .status("IGNORED")
                                .deliveryId(deliveryId)
                                .message("Branch does not match autoDeployBranch")
                                .build();
                    }
                }
            }

            final String targetBranch = branch;
            List<Pipeline> pipelines = pipelineRepository.findByRepositoryIdAndUserId(repository.getId(), repository.getUser().getId());
            List<Pipeline> pushPipelines = pipelines.stream()
                    .filter(p -> p.getTriggerType() == PipelineTriggerType.PUSH)
                    .filter(p -> p.getBranch() == null || p.getBranch().isBlank() || p.getBranch().equals(targetBranch))
                    .toList();

            if (pushPipelines.isEmpty()) {
                webhookDeliveryService.updateProcessingStatus(delivery.getId(), WebhookProcessingStatus.IGNORED, "No active pipeline with PUSH trigger found for repository");
                return GithubWebhookResponse.builder()
                        .status("IGNORED")
                        .deliveryId(deliveryId)
                        .message("No PUSH pipeline configured")
                        .build();
            }

            // Resolve commit metadata
            String commitSha = null;
            String commitMessage = null;
            String commitAuthor = null;

            if (payload.getHeadCommit() != null) {
                commitSha = payload.getHeadCommit().getId();
                commitMessage = payload.getHeadCommit().getMessage();
                if (payload.getHeadCommit().getAuthor() != null) {
                    commitAuthor = payload.getHeadCommit().getAuthor().getName();
                    if (commitAuthor == null || commitAuthor.isBlank()) {
                        commitAuthor = payload.getHeadCommit().getAuthor().getUsername();
                    }
                }
            }

            if (commitSha == null || commitSha.isBlank()) {
                commitSha = payload.getAfter();
            }

            if (commitAuthor == null || commitAuthor.isBlank()) {
                commitAuthor = senderUsername;
            }

            if (commitMessage == null || commitMessage.isBlank()) {
                commitMessage = "Push to " + branch;
            }

            if (commitSha == null || commitSha.isBlank() || commitSha.equals("0000000000000000000000000000000000000000")) {
                webhookDeliveryService.updateProcessingStatus(delivery.getId(), WebhookProcessingStatus.IGNORED, "No valid commit SHA in push event");
                return GithubWebhookResponse.builder()
                        .status("IGNORED")
                        .deliveryId(deliveryId)
                        .message("No valid commit SHA")
                        .build();
            }

            String safeCommitSha = commitSha.trim();
            if (safeCommitSha.length() > 40) {
                safeCommitSha = safeCommitSha.substring(0, 40);
            }
            String safeCommitAuthor = commitAuthor != null && commitAuthor.length() > 100
                    ? commitAuthor.substring(0, 100)
                    : commitAuthor;

            Instant deliveryCreated = delivery.getCreatedAt() != null ? delivery.getCreatedAt() : Instant.now().minus(Duration.ofMinutes(15));
            for (Pipeline pipeline : pushPipelines) {
                // 1. Explicit webhook-to-build correlation check
                if (delivery.getId() != null) {
                    Optional<Build> existingBuild = buildRepository.findByPipelineIdAndWebhookDeliveryId(pipeline.getId(), delivery.getId());
                    if (existingBuild.isPresent()) {
                        log.info("Build already exists for pipeline {} originating from webhook delivery {}: build ID {}",
                                pipeline.getId(), deliveryId, existingBuild.get().getId());
                        continue;
                    }
                }

                // 2. Fallback safeguard before explicit correlation is verified in live database
                List<Build> existingBuilds = buildRepository.findExistingBuildsForWebhook(pipeline.getId(), safeCommitSha, deliveryCreated);
                if (!existingBuilds.isEmpty()) {
                    log.info("Build already exists for pipeline {} and commit {} created during webhook delivery {}: build ID {}",
                            pipeline.getId(), safeCommitSha, deliveryId, existingBuilds.get(0).getId());
                    continue;
                }

                try {
                    buildService.createBuild(
                            repository.getUser().getId(),
                            pipeline.getId(),
                            safeCommitSha,
                            commitMessage,
                            safeCommitAuthor,
                            branch,
                            delivery
                    );
                } catch (DataIntegrityViolationException dive) {
                    // Handle concurrent duplicate-key race as an idempotent existing-build outcome, not a transient retry
                    if (delivery.getId() != null) {
                        Optional<Build> racedBuild = buildRepository.findByPipelineIdAndWebhookDeliveryId(pipeline.getId(), delivery.getId());
                        if (racedBuild.isPresent()) {
                            log.info("Concurrent duplicate build creation race detected for pipeline {} and webhook delivery {}: existing build ID {}",
                                    pipeline.getId(), deliveryId, racedBuild.get().getId());
                            continue;
                        }
                    }
                    throw dive;
                }
            }

            webhookDeliveryService.updateProcessingStatus(delivery.getId(), WebhookProcessingStatus.PROCESSED, null);
            return GithubWebhookResponse.builder()
                    .status("PROCESSED")
                    .deliveryId(deliveryId)
                    .message("Push event processed successfully for branch: " + branch)
                    .build();
        } catch (BuildAdmissionRejectedException e) {
            log.warn("Build admission blocked for push webhook delivery {}: {}", deliveryId, e.getMessage());
            webhookDeliveryService.updateProcessingStatus(
                    delivery.getId(),
                    WebhookProcessingStatus.ADMISSION_BLOCKED,
                    "Build admission blocked: " + e.getMessage()
            );
            return GithubWebhookResponse.builder()
                    .status("ADMISSION_BLOCKED")
                    .deliveryId(deliveryId)
                    .message("Build admission blocked by security gate: " + e.getMessage())
                    .build();
        } catch (Exception e) {
            if (isTransientFailure(e)) {
                int currentAttempts = delivery.getAttemptCount() != null ? delivery.getAttemptCount() : 1;
                int maxAttempts = delivery.getMaxAttempts() != null ? delivery.getMaxAttempts() : 3;
                if (currentAttempts < maxAttempts) {
                    long backoffSeconds = 5L * currentAttempts;
                    Instant nextRetry = Instant.now().plusSeconds(backoffSeconds);
                    log.warn("Transient failure processing push webhook delivery {} (attempt {}/{}). Scheduled for retry at {}: {}",
                            deliveryId, currentAttempts, maxAttempts, nextRetry, e.getMessage());
                    webhookDeliveryService.markForRetry(
                            delivery.getId(),
                            nextRetry,
                            "Transient failure (attempt " + currentAttempts + "/" + maxAttempts + "): " + e.getMessage()
                    );
                    return GithubWebhookResponse.builder()
                            .status("RETRY_PENDING")
                            .deliveryId(deliveryId)
                            .message("Transient failure during build creation; scheduled for retry: " + e.getMessage())
                            .build();
                } else {
                    log.error("Push webhook delivery {} exhausted max retry attempts ({}): {}", deliveryId, maxAttempts, e.getMessage());
                    webhookDeliveryService.updateProcessingStatus(
                            delivery.getId(),
                            WebhookProcessingStatus.FAILED,
                            "Max retry attempts (" + maxAttempts + ") exhausted. Last error: " + e.getMessage()
                    );
                    return GithubWebhookResponse.builder()
                            .status("FAILED")
                            .deliveryId(deliveryId)
                            .message("Build creation failed after max retry attempts: " + e.getMessage())
                            .build();
                }
            } else {
                log.error("Failed to process push webhook delivery {}: {}", deliveryId, e.getMessage(), e);
                webhookDeliveryService.updateProcessingStatus(
                        delivery.getId(),
                        WebhookProcessingStatus.FAILED,
                        "Build creation failed: " + e.getMessage()
                );
                return GithubWebhookResponse.builder()
                        .status("FAILED")
                        .deliveryId(deliveryId)
                        .message("Build creation failed: " + e.getMessage())
                        .build();
            }
        }
    }

    private GithubWebhookResponse handlePullRequestEvent(WebhookDelivery delivery,
                                                         Repository repository,
                                                         GithubWebhookPayload payload,
                                                         String deliveryId,
                                                         String senderUsername) {
        String action = payload.getAction();
        try {
            if (action == null || (!action.equalsIgnoreCase("opened")
                    && !action.equalsIgnoreCase("synchronize")
                    && !action.equalsIgnoreCase("reopened"))) {
                webhookDeliveryService.updateProcessingStatus(delivery.getId(), WebhookProcessingStatus.IGNORED, "Unsupported pull request action: " + action);
                return GithubWebhookResponse.builder()
                        .status("IGNORED")
                        .deliveryId(deliveryId)
                        .message("Unsupported pull request action: " + action)
                        .build();
            }

            List<Pipeline> pipelines = pipelineRepository.findByRepositoryIdAndUserId(repository.getId(), repository.getUser().getId());
            List<Pipeline> prPipelines = pipelines.stream()
                    .filter(p -> p.getTriggerType() == PipelineTriggerType.PULL_REQUEST)
                    .toList();

            if (prPipelines.isEmpty()) {
                webhookDeliveryService.updateProcessingStatus(delivery.getId(), WebhookProcessingStatus.IGNORED, "Pull request trigger not enabled for repository");
                return GithubWebhookResponse.builder()
                        .status("IGNORED")
                        .deliveryId(deliveryId)
                        .message("Pull request trigger not enabled")
                        .build();
            }

            String branch = null;
            String commitSha = null;
            String commitMessage = null;
            String commitAuthor = null;

            if (payload.getPullRequest() != null) {
                commitMessage = payload.getPullRequest().getTitle();
                if (payload.getPullRequest().getHead() != null) {
                    branch = payload.getPullRequest().getHead().getRef();
                    commitSha = payload.getPullRequest().getHead().getSha();
                }
                if (payload.getPullRequest().getUser() != null) {
                    commitAuthor = payload.getPullRequest().getUser().getLogin();
                }
            }

            if (branch == null || branch.isBlank()) {
                branch = repository.getDefaultBranch() != null ? repository.getDefaultBranch() : "main";
            }
            branch = branch.trim();

            if (commitSha == null || commitSha.isBlank()) {
                webhookDeliveryService.updateProcessingStatus(delivery.getId(), WebhookProcessingStatus.IGNORED, "No valid commit SHA in pull request event");
                return GithubWebhookResponse.builder()
                        .status("IGNORED")
                        .deliveryId(deliveryId)
                        .message("No valid commit SHA")
                        .build();
            }

            if (commitAuthor == null || commitAuthor.isBlank()) {
                commitAuthor = senderUsername;
            }

            if (commitMessage == null || commitMessage.isBlank()) {
                commitMessage = "Pull request: " + action;
            }

            String safeCommitSha = commitSha.trim();
            if (safeCommitSha.length() > 40) {
                safeCommitSha = safeCommitSha.substring(0, 40);
            }
            String safeCommitAuthor = commitAuthor != null && commitAuthor.length() > 100
                    ? commitAuthor.substring(0, 100)
                    : commitAuthor;

            Instant deliveryCreated = delivery.getCreatedAt() != null ? delivery.getCreatedAt() : Instant.now().minus(Duration.ofMinutes(15));
            for (Pipeline pipeline : prPipelines) {
                // 1. Explicit webhook-to-build correlation check
                if (delivery.getId() != null) {
                    Optional<Build> existingBuild = buildRepository.findByPipelineIdAndWebhookDeliveryId(pipeline.getId(), delivery.getId());
                    if (existingBuild.isPresent()) {
                        log.info("Build already exists for PR pipeline {} originating from webhook delivery {}: build ID {}",
                                pipeline.getId(), deliveryId, existingBuild.get().getId());
                        continue;
                    }
                }

                // 2. Fallback safeguard before explicit correlation is verified in live database
                List<Build> existingBuilds = buildRepository.findExistingBuildsForWebhook(pipeline.getId(), safeCommitSha, deliveryCreated);
                if (!existingBuilds.isEmpty()) {
                    log.info("Build already exists for PR pipeline {} and commit {} created during webhook delivery {}: build ID {}",
                            pipeline.getId(), safeCommitSha, deliveryId, existingBuilds.get(0).getId());
                    continue;
                }

                try {
                    buildService.createBuild(
                            repository.getUser().getId(),
                            pipeline.getId(),
                            safeCommitSha,
                            commitMessage,
                            safeCommitAuthor,
                            branch,
                            delivery
                    );
                } catch (DataIntegrityViolationException dive) {
                    // Handle concurrent duplicate-key race as an idempotent existing-build outcome, not a transient retry
                    if (delivery.getId() != null) {
                        Optional<Build> racedBuild = buildRepository.findByPipelineIdAndWebhookDeliveryId(pipeline.getId(), delivery.getId());
                        if (racedBuild.isPresent()) {
                            log.info("Concurrent duplicate build creation race detected for PR pipeline {} and webhook delivery {}: existing build ID {}",
                                    pipeline.getId(), deliveryId, racedBuild.get().getId());
                            continue;
                        }
                    }
                    throw dive;
                }
            }

            webhookDeliveryService.updateProcessingStatus(delivery.getId(), WebhookProcessingStatus.PROCESSED, null);
            return GithubWebhookResponse.builder()
                    .status("PROCESSED")
                    .deliveryId(deliveryId)
                    .message("Pull request event processed successfully for action: " + action)
                    .build();
        } catch (BuildAdmissionRejectedException e) {
            log.warn("Build admission blocked for pull request webhook delivery {}: {}", deliveryId, e.getMessage());
            webhookDeliveryService.updateProcessingStatus(
                    delivery.getId(),
                    WebhookProcessingStatus.ADMISSION_BLOCKED,
                    "Build admission blocked: " + e.getMessage()
            );
            return GithubWebhookResponse.builder()
                    .status("ADMISSION_BLOCKED")
                    .deliveryId(deliveryId)
                    .message("Build admission blocked by security gate: " + e.getMessage())
                    .build();
        } catch (Exception e) {
            if (isTransientFailure(e)) {
                int currentAttempts = delivery.getAttemptCount() != null ? delivery.getAttemptCount() : 1;
                int maxAttempts = delivery.getMaxAttempts() != null ? delivery.getMaxAttempts() : 3;
                if (currentAttempts < maxAttempts) {
                    long backoffSeconds = 5L * currentAttempts;
                    Instant nextRetry = Instant.now().plusSeconds(backoffSeconds);
                    log.warn("Transient failure processing pull request webhook delivery {} (attempt {}/{}). Scheduled for retry at {}: {}",
                            deliveryId, currentAttempts, maxAttempts, nextRetry, e.getMessage());
                    webhookDeliveryService.markForRetry(
                            delivery.getId(),
                            nextRetry,
                            "Transient failure (attempt " + currentAttempts + "/" + maxAttempts + "): " + e.getMessage()
                    );
                    return GithubWebhookResponse.builder()
                            .status("RETRY_PENDING")
                            .deliveryId(deliveryId)
                            .message("Transient failure during build creation; scheduled for retry: " + e.getMessage())
                            .build();
                } else {
                    log.error("Pull request webhook delivery {} exhausted max retry attempts ({}): {}", deliveryId, maxAttempts, e.getMessage());
                    webhookDeliveryService.updateProcessingStatus(
                            delivery.getId(),
                            WebhookProcessingStatus.FAILED,
                            "Max retry attempts (" + maxAttempts + ") exhausted. Last error: " + e.getMessage()
                    );
                    return GithubWebhookResponse.builder()
                            .status("FAILED")
                    .deliveryId(deliveryId)
                    .message("Build creation failed after max retry attempts: " + e.getMessage())
                    .build();
                }
            } else {
                log.error("Failed to process pull request webhook delivery {}: {}", deliveryId, e.getMessage(), e);
                webhookDeliveryService.updateProcessingStatus(
                        delivery.getId(),
                        WebhookProcessingStatus.FAILED,
                        "Build creation failed: " + e.getMessage()
                );
                return GithubWebhookResponse.builder()
                        .status("FAILED")
                        .deliveryId(deliveryId)
                        .message("Build creation failed: " + e.getMessage())
                        .build();
            }
        }
    }
}
