package com.platform.cicd.deployment;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

@Repository
public interface DeploymentRepository extends JpaRepository<Deployment, Long> {

    List<Deployment> findByUserId(Long userId);

    List<Deployment> findByRepositoryIdAndUserId(Long repositoryId, Long userId);

    Optional<Deployment> findByIdAndUserId(Long id, Long userId);

    Optional<Deployment> findByPreviewSubdomain(String previewSubdomain);

    boolean existsByPreviewSubdomain(String previewSubdomain);

    List<Deployment> findByStatusAndExpiresAtBefore(DeploymentStatus status, Instant now);
}

