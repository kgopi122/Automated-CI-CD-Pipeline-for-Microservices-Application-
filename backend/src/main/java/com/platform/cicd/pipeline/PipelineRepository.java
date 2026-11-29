package com.platform.cicd.pipeline;

import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface PipelineRepository extends JpaRepository<Pipeline, Long> {

    @EntityGraph(attributePaths = {"repository"})
    List<Pipeline> findByRepositoryIdAndUserId(Long repositoryId, Long userId);

    @EntityGraph(attributePaths = {"repository"})
    List<Pipeline> findByUserId(Long userId);

    @EntityGraph(attributePaths = {"repository"})
    Optional<Pipeline> findByIdAndUserId(Long id, Long userId);

    @EntityGraph(attributePaths = {"repository"})
    Optional<Pipeline> findByIdAndRepositoryIdAndUserId(Long id, Long repositoryId, Long userId);

    boolean existsByIdAndUserId(Long id, Long userId);
}
