package com.platform.cicd.repository;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;

@org.springframework.stereotype.Repository
public interface RepositoryRepository extends JpaRepository<Repository, Long> {

    List<Repository> findByUserId(Long userId);

    Optional<Repository> findByIdAndUserId(Long id, Long userId);

    boolean existsByIdAndUserId(Long id, Long userId);

    Optional<Repository> findByUserIdAndGithubRepoId(Long userId, Long githubRepoId);

    boolean existsByUserIdAndGithubRepoId(Long userId, Long githubRepoId);

    Optional<Repository> findByUserIdAndFullName(Long userId, String fullName);

    List<Repository> findByGithubRepoId(Long githubRepoId);

    List<Repository> findByGithubRepoIdAndIsActiveTrue(Long githubRepoId);
}

