package com.platform.cicd.build.orchestration;

import com.platform.cicd.build.BuildStatus;
import jakarta.validation.constraints.NotNull;
import lombok.Builder;
import lombok.Getter;
import lombok.ToString;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.Map;

/**
 * Structured outcome resulting from build execution or orchestration.
 *
 * <p>Accurately reflects the outcome of an attempted execution, distinguishing
 * SUCCESS, FAILED, ABORTED, UNCERTAIN, QUEUED, or ADMISSION_BLOCKED states, alongside
 * durations, log storage URIs, and failure diagnostic messages.
 */
@Getter
@Builder
@ToString
public final class BuildExecutionResult {

    @NotNull(message = "Build ID must not be null")
    private final Long buildId;

    @NotNull(message = "Final build status must not be null")
    private final BuildStatus finalStatus;

    @NotNull(message = "Engine type must not be null")
    private final BuildEngineType engineType;

    private final Instant startedAt;

    private final Instant completedAt;

    private final Duration duration;

    private final String imageTag;

    private final String logStorageUri;

    private final String errorMessage;

    private final boolean admissionBlocked;

    @Builder.Default
    private final Map<String, String> executionMetadata = Collections.emptyMap();

    public static BuildExecutionResult success(Long buildId,
                                              BuildEngineType engineType,
                                              Instant startedAt,
                                              Instant completedAt,
                                              String imageTag,
                                              String logStorageUri,
                                              Map<String, String> metadata) {
        Duration dur = (startedAt != null && completedAt != null)
                ? Duration.between(startedAt, completedAt)
                : Duration.ZERO;
        return BuildExecutionResult.builder()
                .buildId(buildId)
                .finalStatus(BuildStatus.SUCCESS)
                .engineType(engineType)
                .startedAt(startedAt)
                .completedAt(completedAt)
                .duration(dur)
                .imageTag(imageTag)
                .logStorageUri(logStorageUri)
                .admissionBlocked(false)
                .executionMetadata(metadata != null ? Map.copyOf(metadata) : Collections.emptyMap())
                .build();
    }

    public static BuildExecutionResult failure(Long buildId,
                                              BuildEngineType engineType,
                                              Instant startedAt,
                                              Instant completedAt,
                                              String errorMessage,
                                              String logStorageUri,
                                              Map<String, String> metadata) {
        Duration dur = (startedAt != null && completedAt != null)
                ? Duration.between(startedAt, completedAt)
                : Duration.ZERO;
        return BuildExecutionResult.builder()
                .buildId(buildId)
                .finalStatus(BuildStatus.FAILED)
                .engineType(engineType)
                .startedAt(startedAt)
                .completedAt(completedAt)
                .duration(dur)
                .errorMessage(errorMessage)
                .logStorageUri(logStorageUri)
                .admissionBlocked(false)
                .executionMetadata(metadata != null ? Map.copyOf(metadata) : Collections.emptyMap())
                .build();
    }

    public static BuildExecutionResult blocked(Long buildId,
                                              BuildEngineType engineType,
                                              String rejectionReason) {
        return blocked(buildId, engineType, rejectionReason, null, Collections.emptyMap());
    }

    public static BuildExecutionResult blocked(Long buildId,
                                              BuildEngineType engineType,
                                              String rejectionReason,
                                              String logStorageUri,
                                              Map<String, String> metadata) {
        Instant now = Instant.now();
        java.util.Map<String, String> meta = new java.util.HashMap<>();
        if (metadata != null) {
            meta.putAll(metadata);
        }
        meta.putIfAbsent("rejectionReason", rejectionReason != null ? rejectionReason : "Admission gate locked");
        return BuildExecutionResult.builder()
                .buildId(buildId)
                .finalStatus(BuildStatus.FAILED)
                .engineType(engineType)
                .startedAt(now)
                .completedAt(now)
                .duration(Duration.ZERO)
                .errorMessage(rejectionReason)
                .logStorageUri(logStorageUri)
                .admissionBlocked(true)
                .executionMetadata(Collections.unmodifiableMap(meta))
                .build();
    }

    public static BuildExecutionResult aborted(Long buildId,
                                              BuildEngineType engineType,
                                              Instant startedAt,
                                              String reason) {
        return aborted(buildId, engineType, startedAt, reason, null, Collections.emptyMap());
    }

    public static BuildExecutionResult aborted(Long buildId,
                                              BuildEngineType engineType,
                                              Instant startedAt,
                                              String reason,
                                              String logStorageUri,
                                              Map<String, String> metadata) {
        Instant now = Instant.now();
        Duration dur = (startedAt != null) ? Duration.between(startedAt, now) : Duration.ZERO;
        java.util.Map<String, String> meta = new java.util.HashMap<>();
        if (metadata != null) {
            meta.putAll(metadata);
        }
        meta.putIfAbsent("abortReason", reason != null ? reason : "Cancelled by user or timeout");
        return BuildExecutionResult.builder()
                .buildId(buildId)
                .finalStatus(BuildStatus.ABORTED)
                .engineType(engineType)
                .startedAt(startedAt)
                .completedAt(now)
                .duration(dur)
                .errorMessage(reason)
                .logStorageUri(logStorageUri)
                .admissionBlocked(false)
                .executionMetadata(Collections.unmodifiableMap(meta))
                .build();
    }

    public static BuildExecutionResult uncertain(Long buildId,
                                                BuildEngineType engineType,
                                                Instant startedAt,
                                                String reason) {
        return uncertain(buildId, engineType, startedAt, reason, null, Collections.emptyMap());
    }

    public static BuildExecutionResult uncertain(Long buildId,
                                                BuildEngineType engineType,
                                                Instant startedAt,
                                                String reason,
                                                String logStorageUri,
                                                Map<String, String> metadata) {
        Instant now = Instant.now();
        Duration dur = (startedAt != null) ? Duration.between(startedAt, now) : Duration.ZERO;
        java.util.Map<String, String> meta = new java.util.HashMap<>();
        if (metadata != null) {
            meta.putAll(metadata);
        }
        meta.putIfAbsent("uncertainReason", reason != null ? reason : "Execution outcome uncertain");
        return BuildExecutionResult.builder()
                .buildId(buildId)
                .finalStatus(BuildStatus.UNCERTAIN)
                .engineType(engineType)
                .startedAt(startedAt)
                .completedAt(now)
                .duration(dur)
                .errorMessage(reason)
                .logStorageUri(logStorageUri)
                .admissionBlocked(false)
                .executionMetadata(Collections.unmodifiableMap(meta))
                .build();
    }

    public static BuildExecutionResult queued(Long buildId,
                                             BuildEngineType engineType,
                                             Instant startedAt,
                                             Long queueId,
                                             String queueUrl,
                                             Map<String, String> metadata) {
        Instant now = Instant.now();
        java.util.Map<String, String> meta = new java.util.HashMap<>();
        if (metadata != null) {
            meta.putAll(metadata);
        }
        if (queueId != null) {
            meta.put("jenkinsQueueId", String.valueOf(queueId));
        }
        if (queueUrl != null) {
            meta.put("jenkinsQueueUrl", queueUrl);
        }
        return BuildExecutionResult.builder()
                .buildId(buildId)
                .finalStatus(BuildStatus.QUEUED)
                .engineType(engineType)
                .startedAt(startedAt != null ? startedAt : now)
                .completedAt(null)
                .duration(Duration.ZERO)
                .errorMessage(null)
                .admissionBlocked(false)
                .executionMetadata(Collections.unmodifiableMap(meta))
                .build();
    }

    public boolean isTerminal() {
        return finalStatus == BuildStatus.SUCCESS
                || finalStatus == BuildStatus.FAILED
                || finalStatus == BuildStatus.ABORTED
                || finalStatus == BuildStatus.UNCERTAIN;
    }

    public boolean isQueued() {
        return finalStatus == BuildStatus.QUEUED;
    }
}
