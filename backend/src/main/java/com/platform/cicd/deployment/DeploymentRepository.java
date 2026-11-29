package com.platform.cicd.deployment;

import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

@Repository
public interface DeploymentRepository extends JpaRepository<Deployment, Long> {

    List<Deployment> findByUserId(Long userId);

    @EntityGraph(attributePaths = {"build", "build.pipeline", "repository"})
    List<Deployment> findByUserIdOrderByCreatedAtDesc(Long userId);

    List<Deployment> findByBuildIdAndUserIdOrderByCreatedAtDesc(Long buildId, Long userId);

    @EntityGraph(attributePaths = {"build", "build.pipeline", "repository"})
    List<Deployment> findByRepositoryIdAndUserId(Long repositoryId, Long userId);

    @EntityGraph(attributePaths = {"build", "build.pipeline", "repository"})
    Optional<Deployment> findByIdAndUserId(Long id, Long userId);

    Optional<Deployment> findByPreviewSubdomain(String previewSubdomain);

    boolean existsByPreviewSubdomain(String previewSubdomain);

    boolean existsByAllocatedPortAndStatusIn(Integer allocatedPort, Collection<DeploymentStatus> statuses);

    boolean existsByContainerNameAndStatusIn(String containerName, Collection<DeploymentStatus> statuses);

    @EntityGraph(attributePaths = {"build", "build.pipeline", "repository"})
    Optional<Deployment> findFirstByUserIdAndBuildIdAndImageTagAndContainerNameAndStatusInOrderByCreatedAtDesc(
            Long userId,
            Long buildId,
            String imageTag,
            String containerName,
            Collection<DeploymentStatus> statuses
    );

    @EntityGraph(attributePaths = {"build", "build.pipeline", "repository"})
    List<Deployment> findByStatus(DeploymentStatus status);

    List<Deployment> findByStatusIn(Collection<DeploymentStatus> statuses);

    List<Deployment> findByStatusAndExpiresAtBefore(DeploymentStatus status, Instant now);
}

