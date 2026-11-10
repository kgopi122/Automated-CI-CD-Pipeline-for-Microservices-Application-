package com.platform.cicd.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface RepositoryConfigurationRepository extends JpaRepository<RepositoryConfiguration, Long> {

    Optional<RepositoryConfiguration> findByRepositoryId(Long repositoryId);

    Optional<RepositoryConfiguration> findByRepositoryIdAndRepositoryUserId(Long repositoryId, Long userId);

    boolean existsByRepositoryId(Long repositoryId);
}

