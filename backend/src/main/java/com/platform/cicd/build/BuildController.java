package com.platform.cicd.build;

import com.platform.cicd.build.dto.BuildLogResponse;
import com.platform.cicd.build.dto.BuildResponse;
import com.platform.cicd.build.dto.BuildStageResponse;
import com.platform.cicd.build.dto.BuildStatusResponse;
import com.platform.cicd.build.dto.PagedBuildResponse;
import com.platform.cicd.build.dto.TriggerBuildRequest;
import com.platform.cicd.build.event.BuildEventStreamService;
import com.platform.cicd.build.log.BuildLogChunk;
import com.platform.cicd.build.log.BuildLogCollector;
import com.platform.cicd.build.orchestration.BuildEngineType;
import com.platform.cicd.build.orchestration.BuildExecutionResult;
import com.platform.cicd.build.orchestration.BuildOrchestrationEngine;
import com.platform.cicd.build.orchestration.BuildStageExecutionCoordinator;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.common.SecureLogSanitizer;
import com.platform.cicd.jenkins.JenkinsService;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.pipeline.PipelineRepository;
import com.platform.cicd.repository.RepositoryRepository;
import com.platform.cicd.security.CustomUserDetails;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.List;

/**
 * Tenant-scoped REST controller exposing build orchestration, inspection,
 * stage execution coordination, and log streaming APIs to the frontend.
 *
 * <p>Security & Tenant Isolation Guarantees:
 * <ul>
 *   <li>Requires authenticated JWT security principal for every private endpoint.</li>
 *   <li>Derives tenant identity exclusively from {@link CustomUserDetails#getId()}.</li>
 *   <li>Never trusts client-supplied tenant or user IDs.</li>
 *   <li>Verifies pipeline, repository, build, stage, and log ownership before every action.</li>
 *   <li>Prevents IDOR vulnerabilities across cross-tenant lookups.</li>
 *   <li>Exposes clean DTO representations, excluding internal filesystem paths, Docker sockets, and credentials.</li>
 * </ul>
 */
@RestController
@RequestMapping("/api/builds")
@RequiredArgsConstructor
@Slf4j
public class BuildController {

    private final BuildRepository buildRepository;
    private final BuildService buildService;
    private final PipelineRepository pipelineRepository;
    private final RepositoryRepository repositoryRepository;
    private final BuildStageExecutionCoordinator stageCoordinator;
    private final BuildLogCollector logCollector;
    private final BuildEventStreamService eventStreamService;
    private final JenkinsService jenkinsService;
    private final BuildOrchestrationEngine orchestrationEngine;

    /**
     * Lists builds for the authenticated tenant with pagination and optional filtering.
     */
    @GetMapping
    public ResponseEntity<PagedBuildResponse> listBuilds(
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            @RequestParam(value = "repositoryId", required = false) Long repositoryId,
            @RequestParam(value = "pipelineId", required = false) Long pipelineId,
            @RequestParam(value = "status", required = false) BuildStatus status,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);

        int clampedPage = Math.max(0, page);
        int clampedSize = Math.min(Math.max(1, size), 100);
        Pageable pageable = PageRequest.of(clampedPage, clampedSize);

        Page<Build> buildPage = buildRepository.findUserBuildsWithFilters(
                principal.getId(), repositoryId, pipelineId, status, pageable);

        return ResponseEntity.ok(mapToPagedResponse(buildPage));
    }

    /**
     * Retrieves detailed information for a single build owned by the authenticated tenant.
     */
    @GetMapping("/{buildId}")
    public ResponseEntity<BuildResponse> getBuildDetails(
            @PathVariable("buildId") Long buildId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);

        Build build = buildRepository.findByIdAndUserId(buildId, principal.getId())
                .orElseThrow(() -> new ResourceNotFoundException("Build not found with id: " + buildId));

        boolean hasLogs = logCollector.hasLog(principal.getId(), buildId);
        return ResponseEntity.ok(mapToResponse(build, hasLogs));
    }

    /**
     * Retrieves a lightweight status update for a build (ideal for frontend polling).
     */
    @GetMapping("/{buildId}/status")
    public ResponseEntity<BuildStatusResponse> getBuildStatus(
            @PathVariable("buildId") Long buildId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);

        Build build = buildRepository.findByIdAndUserId(buildId, principal.getId())
                .orElseThrow(() -> new ResourceNotFoundException("Build not found with id: " + buildId));

        return ResponseEntity.ok(BuildStatusResponse.builder()
                .buildId(build.getId())
                .buildNumber(build.getBuildNumber())
                .status(build.getStatus())
                .startedAt(build.getStartedAt())
                .completedAt(build.getCompletedAt())
                .durationSeconds(build.getDurationSeconds())
                .errorMessage(SecureLogSanitizer.sanitize(build.getErrorMessage()))
                .build());
    }

    /**
     * Retrieves ordered stages for a build owned by the authenticated tenant.
     */
    @GetMapping("/{buildId}/stages")
    public ResponseEntity<List<BuildStageResponse>> getBuildStages(
            @PathVariable("buildId") Long buildId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);

        // Enforce tenant ownership of build first
        buildRepository.findByIdAndUserId(buildId, principal.getId())
                .orElseThrow(() -> new ResourceNotFoundException("Build not found with id: " + buildId));

        List<BuildStage> stages = stageCoordinator.getStagesForBuild(principal.getId(), buildId);
        List<BuildStageResponse> stageResponses = stages.stream()
                .map(this::mapStageToResponse)
                .toList();

        return ResponseEntity.ok(stageResponses);
    }

    /**
     * Retrieves build logs using byte offsets and line counts with automated secret redaction.
     */
    @GetMapping("/{buildId}/logs")
    public ResponseEntity<BuildLogResponse> getBuildLogs(
            @PathVariable("buildId") Long buildId,
            @RequestParam(value = "byteOffset", defaultValue = "0") long byteOffset,
            @RequestParam(value = "maxLines", defaultValue = "100") int maxLines,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);

        Build build = buildRepository.findByIdAndUserId(buildId, principal.getId())
                .orElseThrow(() -> new ResourceNotFoundException("Build not found with id: " + buildId));

        if (byteOffset < 0) {
            throw new IllegalArgumentException("byteOffset must be non-negative");
        }
        int clampedLines = Math.min(Math.max(1, maxLines), 500);

        boolean hasLogs = logCollector.hasLog(principal.getId(), buildId);
        if (!hasLogs) {
            return ResponseEntity.ok(BuildLogResponse.builder()
                    .buildId(buildId)
                    .hasLogs(false)
                    .isEndOfLog(isTerminal(build.getStatus()))
                    .nextByteOffset(0)
                    .lines(Collections.emptyList())
                    .lineCount(0)
                    .build());
        }

        try {
            BuildLogChunk chunk = logCollector.readLogs(principal.getId(), buildId, byteOffset, clampedLines);
            return ResponseEntity.ok(BuildLogResponse.builder()
                    .buildId(buildId)
                    .hasLogs(true)
                    .isEndOfLog(chunk.isEndOfLog())
                    .nextByteOffset(chunk.getNextByteOffset())
                    .lines(chunk.getLines())
                    .lineCount(chunk.getLines().size())
                    .build());
        } catch (IOException e) {
            log.warn("Failed to read build log for build ID {}: category=LOG_READ_ERROR, details={}",
                    buildId, SecureLogSanitizer.sanitize(e.getMessage()));
            return ResponseEntity.ok(BuildLogResponse.builder()
                    .buildId(buildId)
                    .hasLogs(false)
                    .isEndOfLog(isTerminal(build.getStatus()))
                    .nextByteOffset(byteOffset)
                    .lines(Collections.emptyList())
                    .lineCount(0)
                    .build());
        }
    }

    /**
     * Triggers a new build for an authorized pipeline.
     */
    @PostMapping("/trigger")
    public ResponseEntity<BuildResponse> triggerBuild(
            @Valid @RequestBody TriggerBuildRequest request,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);

        Long userId = principal.getId();
        Long pipelineId = request.getPipelineId();

        // Enforce pipeline ownership
        Pipeline pipeline = pipelineRepository.findByIdAndUserId(pipelineId, userId)
                .orElseThrow(() -> new ResourceNotFoundException("Pipeline not found with id: " + pipelineId));

        String branch = (request.getBranch() != null && !request.getBranch().isBlank())
                ? request.getBranch().trim()
                : "main";

        String commitHash = (request.getCommitHash() != null && !request.getCommitHash().isBlank())
                ? request.getCommitHash().trim()
                : "0000000000000000000000000000000000000000";

        String commitMessage = (request.getCommitMessage() != null && !request.getCommitMessage().isBlank())
                ? request.getCommitMessage().trim()
                : "Manual build trigger via REST API";

        String commitAuthor = (request.getCommitAuthor() != null && !request.getCommitAuthor().isBlank())
                ? request.getCommitAuthor().trim()
                : (principal.getUsername() != null ? principal.getUsername() : "system");

        // Evaluates admission gate and creates build in status PENDING
        Build build = buildService.createBuild(userId, pipelineId, commitHash, commitMessage, commitAuthor, branch);

        return ResponseEntity.status(HttpStatus.CREATED).body(mapToResponse(build, false));
    }

    /**
     * Retrieves paginated build history for a repository.
     */
    @GetMapping("/repository/{repositoryId}")
    public ResponseEntity<PagedBuildResponse> getBuildsByRepository(
            @PathVariable("repositoryId") Long repositoryId,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);

        // Verify repository belongs to tenant
        if (!repositoryRepository.existsByIdAndUserId(repositoryId, principal.getId())) {
            throw new ResourceNotFoundException("Repository not found with id: " + repositoryId);
        }

        int clampedPage = Math.max(0, page);
        int clampedSize = Math.min(Math.max(1, size), 100);
        Pageable pageable = PageRequest.of(clampedPage, clampedSize);

        Page<Build> buildPage = buildRepository.findByUserIdAndRepositoryId(
                principal.getId(), repositoryId, pageable);

        return ResponseEntity.ok(mapToPagedResponse(buildPage));
    }

    /**
     * Retrieves paginated build history for a pipeline.
     */
    @GetMapping("/pipeline/{pipelineId}")
    public ResponseEntity<PagedBuildResponse> getBuildsByPipeline(
            @PathVariable("pipelineId") Long pipelineId,
            @RequestParam(value = "page", defaultValue = "0") int page,
            @RequestParam(value = "size", defaultValue = "20") int size,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);

        // Verify pipeline belongs to tenant
        if (!pipelineRepository.existsByIdAndUserId(pipelineId, principal.getId())) {
            throw new ResourceNotFoundException("Pipeline not found with id: " + pipelineId);
        }

        int clampedPage = Math.max(0, page);
        int clampedSize = Math.min(Math.max(1, size), 100);
        Pageable pageable = PageRequest.of(clampedPage, clampedSize);

        Page<Build> buildPage = buildRepository.findByUserIdAndPipelineId(
                principal.getId(), pipelineId, pageable);

        return ResponseEntity.ok(mapToPagedResponse(buildPage));
    }

    /**
     * Subscribes to real-time Server-Sent Events (SSE) for a build.
     *
     * <p>Security & Concurrency:
     * <ul>
     *   <li>Enforces JWT authentication and tenant ownership of the build.</li>
     *   <li>Replays missed events if {@code Last-Event-ID} header is supplied.</li>
     *   <li>Sends periodic keepalive heartbeats.</li>
     *   <li>Protects memory via buffer limits and bounded concurrent connections per build.</li>
     * </ul>
     */
    @GetMapping(value = "/{buildId}/events", produces = {org.springframework.http.MediaType.TEXT_EVENT_STREAM_VALUE, org.springframework.http.MediaType.APPLICATION_JSON_VALUE})
    public ResponseEntity<SseEmitter> subscribeToBuildEvents(
            @PathVariable("buildId") Long buildId,
            @org.springframework.web.bind.annotation.RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);

        SseEmitter emitter = eventStreamService.subscribe(principal.getId(), buildId, lastEventId);
        return ResponseEntity.ok(emitter);
    }

    /**
     * Cancels a queued or pending build.
     *
     * <p>Security & Safety:
     * <ul>
     *   <li>Only cancels builds if termination can be guaranteed atomically.</li>
     *   <li>Never reports a build as aborted if it is already terminal or active execution cannot be confirmed.</li>
     * </ul>
     */
    @PostMapping("/{buildId}/cancel")
    public ResponseEntity<BuildResponse> cancelBuild(
            @PathVariable("buildId") Long buildId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);

        Long userId = principal.getId();
        Build aborted;
        try {
            aborted = jenkinsService.cancelBuild(userId, buildId);
        } catch (ResourceConflictException e) {
            // If the build was found to have already finished on Jenkins before cancellation took effect,
            // ensure its stages and concurrency permit are finalized for its actual terminal outcome
            Build finished = buildRepository.findByIdAndUserId(buildId, userId).orElse(null);
            if (finished != null && isTerminal(finished.getStatus()) && orchestrationEngine != null) {
                finalizeTerminalBuild(userId, finished);
            }
            throw e;
        }

        if (aborted != null && orchestrationEngine != null) {
            finalizeTerminalBuild(userId, aborted);
        }

        // Re-read build from repository to reflect finalization updates (e.g. logStorageUri, timestamps)
        Build finalBuild = buildRepository.findByIdAndUserId(buildId, userId).orElse(aborted);
        boolean hasLogs = logCollector.hasLog(userId, buildId);
        return ResponseEntity.ok(mapToResponse(finalBuild, hasLogs));
    }

    private void finalizeTerminalBuild(Long userId, Build build) {
        if (orchestrationEngine == null || build == null || !isTerminal(build.getStatus())) {
            return;
        }
        Long buildId = build.getId();
        Instant startedAt = build.getStartedAt() != null ? build.getStartedAt() : Instant.now();
        Instant completedAt = build.getCompletedAt() != null ? build.getCompletedAt() : Instant.now();
        Duration duration = (startedAt != null && completedAt != null) ? Duration.between(startedAt, completedAt) : Duration.ZERO;

        BuildExecutionResult terminalResult;
        if (build.getStatus() == BuildStatus.ABORTED) {
            terminalResult = BuildExecutionResult.aborted(
                    buildId,
                    BuildEngineType.JENKINS,
                    startedAt,
                    build.getErrorMessage() != null ? build.getErrorMessage() : "Build cancelled by user"
            );
        } else if (build.getStatus() == BuildStatus.UNCERTAIN) {
            terminalResult = BuildExecutionResult.uncertain(
                    buildId,
                    BuildEngineType.JENKINS,
                    startedAt,
                    build.getErrorMessage() != null ? build.getErrorMessage() : "Build cancellation outcome uncertain"
            );
        } else if (build.getStatus() == BuildStatus.SUCCESS) {
            terminalResult = BuildExecutionResult.builder()
                    .buildId(buildId)
                    .finalStatus(BuildStatus.SUCCESS)
                    .engineType(BuildEngineType.JENKINS)
                    .startedAt(startedAt)
                    .completedAt(completedAt)
                    .duration(duration)
                    .imageTag(build.getImageTag())
                    .build();
        } else {
            terminalResult = BuildExecutionResult.failure(
                    buildId,
                    BuildEngineType.JENKINS,
                    startedAt,
                    completedAt,
                    build.getErrorMessage() != null ? build.getErrorMessage() : "Build failed",
                    null,
                    Collections.emptyMap()
            );
        }

        try {
            orchestrationEngine.completeBuildExecution(userId, buildId, terminalResult);
        } catch (Exception e) {
            log.warn("Failed to complete build execution via orchestration engine for build ID {}: category=CANCELLATION_FINALIZATION_ERROR, details={}",
                    buildId, SecureLogSanitizer.sanitize(e.getMessage()));
        }
    }

    private void requireAuthenticatedPrincipal(CustomUserDetails principal) {
        if (principal == null || principal.getId() == null) {
            throw new BadCredentialsException("Authentication required to access build management APIs");
        }
    }

    private BuildResponse mapToResponse(Build build, boolean hasLogs) {
        return BuildResponse.builder()
                .id(build.getId())
                .buildNumber(build.getBuildNumber())
                .pipelineId(build.getPipeline() != null ? build.getPipeline().getId() : null)
                .pipelineName(build.getPipeline() != null ? build.getPipeline().getName() : null)
                .repositoryId(build.getRepository() != null ? build.getRepository().getId() : null)
                .repositoryName(build.getRepository() != null
                        ? build.getRepository().getOwnerName() + "/" + build.getRepository().getRepoName()
                        : null)
                .commitHash(build.getCommitHash())
                .commitMessage(build.getCommitMessage())
                .commitAuthor(build.getCommitAuthor())
                .branch(build.getBranch())
                .status(build.getStatus())
                .imageTag(build.getImageTag())
                .startedAt(build.getStartedAt())
                .completedAt(build.getCompletedAt())
                .durationSeconds(build.getDurationSeconds())
                .errorMessage(SecureLogSanitizer.sanitize(build.getErrorMessage()))
                .hasLogs(hasLogs)
                .createdAt(build.getCreatedAt())
                .updatedAt(build.getUpdatedAt())
                .build();
    }

    private BuildStageResponse mapStageToResponse(BuildStage stage) {
        return BuildStageResponse.builder()
                .id(stage.getId())
                .buildId(stage.getBuild() != null ? stage.getBuild().getId() : null)
                .stageName(stage.getStageName())
                .stageOrder(stage.getStageOrder())
                .status(stage.getStatus())
                .startedAt(stage.getStartedAt())
                .completedAt(stage.getCompletedAt())
                .durationSeconds(stage.getDurationSeconds())
                .errorMessage(SecureLogSanitizer.sanitize(stage.getErrorMessage()))
                .build();
    }

    private PagedBuildResponse mapToPagedResponse(Page<Build> page) {
        List<BuildResponse> content = page.getContent().stream()
                .map(b -> mapToResponse(b, logCollector.hasLog(b.getUser().getId(), b.getId())))
                .toList();

        return PagedBuildResponse.builder()
                .content(content)
                .page(page.getNumber())
                .size(page.getSize())
                .totalElements(page.getTotalElements())
                .totalPages(page.getTotalPages())
                .last(page.isLast())
                .build();
    }

    private boolean isTerminal(BuildStatus status) {
        return status == BuildStatus.SUCCESS || status == BuildStatus.FAILED || status == BuildStatus.ABORTED || status == BuildStatus.UNCERTAIN;
    }
}

