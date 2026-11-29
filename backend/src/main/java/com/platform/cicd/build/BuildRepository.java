package com.platform.cicd.build;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

@Repository
public interface BuildRepository extends JpaRepository<Build, Long> {

    List<Build> findByPipelineIdAndUserIdOrderByBuildNumberDesc(Long pipelineId, Long userId);

    @EntityGraph(attributePaths = {"pipeline", "repository", "user"})
    @Query("SELECT b FROM Build b WHERE b.user.id = :userId " +
           "AND (:repositoryId IS NULL OR b.repository.id = :repositoryId) " +
           "AND (:pipelineId IS NULL OR b.pipeline.id = :pipelineId) " +
           "AND (:status IS NULL OR b.status = :status) " +
           "ORDER BY b.createdAt DESC")
    Page<Build> findUserBuildsWithFilters(
            @Param("userId") Long userId,
            @Param("repositoryId") Long repositoryId,
            @Param("pipelineId") Long pipelineId,
            @Param("status") BuildStatus status,
            Pageable pageable
    );

    @EntityGraph(attributePaths = {"pipeline", "repository", "user"})
    @Query("SELECT b FROM Build b WHERE b.user.id = :userId AND b.repository.id = :repositoryId ORDER BY b.createdAt DESC")
    Page<Build> findByUserIdAndRepositoryId(
            @Param("userId") Long userId,
            @Param("repositoryId") Long repositoryId,
            Pageable pageable
    );

    @EntityGraph(attributePaths = {"pipeline", "repository", "user"})
    @Query("SELECT b FROM Build b WHERE b.user.id = :userId AND b.pipeline.id = :pipelineId ORDER BY b.createdAt DESC")
    Page<Build> findByUserIdAndPipelineId(
            @Param("userId") Long userId,
            @Param("pipelineId") Long pipelineId,
            Pageable pageable
    );

    @EntityGraph(attributePaths = {"pipeline", "repository", "user"})
    Optional<Build> findByIdAndUserId(Long id, Long userId);

    Optional<Build> findByIdAndUserIdAndRepositoryId(Long id, Long userId, Long repositoryId);

    Optional<Build> findByPipelineIdAndBuildNumberAndUserId(Long pipelineId, Integer buildNumber, Long userId);

    Optional<Build> findTopByPipelineIdAndUserIdOrderByBuildNumberDesc(Long pipelineId, Long userId);

    @Query("SELECT b FROM Build b WHERE b.pipeline.id = :pipelineId AND b.commitHash = :commitHash AND b.createdAt >= :since ORDER BY b.createdAt DESC")
    List<Build> findExistingBuildsForWebhook(@Param("pipelineId") Long pipelineId,
                                             @Param("commitHash") String commitHash,
                                             @Param("since") Instant since);

    @Query("SELECT b FROM Build b WHERE b.pipeline.id = :pipelineId AND b.webhookDelivery.id = :webhookDeliveryId")
    Optional<Build> findByPipelineIdAndWebhookDeliveryId(@Param("pipelineId") Long pipelineId, @Param("webhookDeliveryId") Long webhookDeliveryId);

    @Query("SELECT b FROM Build b WHERE b.webhookDelivery.id = :webhookDeliveryId")
    List<Build> findByWebhookDeliveryId(@Param("webhookDeliveryId") Long webhookDeliveryId);

    /**
     * Atomically claims a build for triggering by conditionally updating its status.
     * Prevents concurrent trigger claims using database-level locking and atomic comparison.
     *
     * @param buildId ID of the build to claim
     * @param userId Authenticated user ID owning the build
     * @param expectedStatus Current required status (e.g. PENDING)
     * @param targetStatus Status to set upon successful claim (e.g. TRIGGERING)
     * @return Number of rows updated (1 if successfully claimed, 0 if already claimed or status mismatch)
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Build b SET b.status = :targetStatus WHERE b.id = :buildId AND b.user.id = :userId AND b.status = :expectedStatus")
    int claimBuildForTrigger(
            @Param("buildId") Long buildId,
            @Param("userId") Long userId,
            @Param("expectedStatus") BuildStatus expectedStatus,
            @Param("targetStatus") BuildStatus targetStatus
    );

    /**
     * Finds builds with the specified status whose last update was before the given threshold timestamp.
     */
    @Query("SELECT b FROM Build b WHERE b.status = :status AND b.updatedAt < :threshold ORDER BY b.updatedAt ASC")
    List<Build> findStaleTriggeringBuilds(@Param("status") BuildStatus status, @Param("threshold") Instant threshold);

    /**
     * Atomically claims a stale build for recovery by updating its updatedAt and recoveredAt timestamps.
     * Guarantees that only one backend instance can claim and process a specific stale build.
     *
     * @param buildId ID of the build to claim
     * @param status Expected status (TRIGGERING or CANCELLATION_REQUESTED)
     * @param now Current timestamp
     * @param threshold Stale threshold cutoff
     * @return 1 if claimed successfully, 0 if already claimed or no longer stale
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Build b SET b.updatedAt = :now, b.recoveredAt = :now WHERE b.id = :buildId AND b.status = :status AND b.updatedAt < :threshold")
    int claimStaleBuildForRecovery(
            @Param("buildId") Long buildId,
            @Param("status") BuildStatus status,
            @Param("now") Instant now,
            @Param("threshold") Instant threshold
    );

    /**
     * Atomically claims an UNCERTAIN build for authoritative recovery.
     * Prevents concurrent or duplicate recovery attempts from racing on Jenkins.
     *
     * @param buildId ID of the build to claim
     * @param status Expected status (UNCERTAIN)
     * @param now Current timestamp
     * @param threshold Stale/cooldown cutoff timestamp
     * @return 1 if claimed successfully, 0 if already claimed or status mismatch
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Build b SET b.updatedAt = :now, b.recoveredAt = :now " +
           "WHERE b.id = :buildId AND b.status = :status AND (b.recoveredAt IS NULL OR b.recoveredAt < :threshold)")
    int claimUncertainBuildForRecovery(
            @Param("buildId") Long buildId,
            @Param("status") BuildStatus status,
            @Param("now") Instant now,
            @Param("threshold") Instant threshold
    );

    boolean existsByJenkinsQueueId(Long jenkinsQueueId);

    boolean existsByPipelineIdAndJenkinsBuildNumber(Long pipelineId, Integer jenkinsBuildNumber);

    /**
     * Finds pending builds ordered by creation timestamp ascending (FIFO queue) for background execution.
     */
    @Query("SELECT b FROM Build b WHERE b.status = :status ORDER BY b.createdAt ASC")
    List<Build> findPendingBuildsForExecution(@Param("status") BuildStatus status, Pageable pageable);

    /**
     * Finds active builds by status ordered by updatedAt ascending for progress tracking.
     */
    @Query("SELECT b FROM Build b WHERE b.status = :status ORDER BY b.updatedAt ASC")
    List<Build> findBuildsByStatus(@Param("status") BuildStatus status, Pageable pageable);

    /**
     * Finds all builds matching any of the specified statuses, ordered by creation time ascending.
     */
    @Query("SELECT b FROM Build b WHERE b.status IN :statuses ORDER BY b.createdAt ASC")
    List<Build> findByStatusIn(@Param("statuses") java.util.Set<BuildStatus> statuses);

    /**
     * Atomically cancels a PENDING build, ensuring it cannot be concurrently claimed by a worker.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Build b SET b.status = :targetStatus, b.completedAt = :now, b.errorMessage = :reason " +
           "WHERE b.id = :buildId AND b.user.id = :userId AND b.status = :expectedStatus")
    int cancelPendingBuild(
            @Param("buildId") Long buildId,
            @Param("userId") Long userId,
            @Param("expectedStatus") BuildStatus expectedStatus,
            @Param("targetStatus") BuildStatus targetStatus,
            @Param("now") Instant now,
            @Param("reason") String reason
    );

    /**
     * Atomically flags a TRIGGERING build for cancellation, coordinating with active in-flight worker execution.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Build b SET b.status = :targetStatus " +
           "WHERE b.id = :buildId AND b.user.id = :userId AND b.status = :status")
    int requestTriggerCancellation(
            @Param("buildId") Long buildId,
            @Param("userId") Long userId,
            @Param("status") BuildStatus status,
            @Param("targetStatus") BuildStatus targetStatus
    );

    /**
     * Atomically transitions TRIGGERING -> QUEUED only if cancellation was NOT requested while the trigger was in-flight.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Build b SET b.status = :targetStatus, b.jenkinsQueueUrl = :queueUrl, b.jenkinsQueueId = :queueId " +
           "WHERE b.id = :buildId AND b.status = :expectedStatus")
    int transitionTriggeringToQueued(
            @Param("buildId") Long buildId,
            @Param("expectedStatus") BuildStatus expectedStatus,
            @Param("targetStatus") BuildStatus targetStatus,
            @Param("queueUrl") String queueUrl,
            @Param("queueId") Long queueId
    );

    /**
     * Atomically transitions a build to a target status verifying ownership and expected prior status.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("UPDATE Build b SET b.status = :targetStatus, b.completedAt = :now, b.errorMessage = :reason " +
           "WHERE b.id = :buildId AND b.user.id = :userId AND b.status = :expectedStatus")
    int transitionBuildStatusAtomic(
            @Param("buildId") Long buildId,
            @Param("userId") Long userId,
            @Param("expectedStatus") BuildStatus expectedStatus,
            @Param("targetStatus") BuildStatus targetStatus,
            @Param("now") Instant now,
            @Param("reason") String reason
    );
}
