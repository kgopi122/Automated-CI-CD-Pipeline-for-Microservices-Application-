package com.platform.cicd.pipeline;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface PipelineRepository extends JpaRepository<Pipeline, Long> {

    List<Pipeline> findByRepositoryIdAndUserId(Long repositoryId, Long userId);

    List<Pipeline> findByUserId(Long userId);

    Optional<Pipeline> findByIdAndUserId(Long id, Long userId);

    Optional<Pipeline> findByIdAndRepositoryIdAndUserId(Long id, Long repositoryId, Long userId);

    boolean existsByIdAndUserId(Long id, Long userId);
}

