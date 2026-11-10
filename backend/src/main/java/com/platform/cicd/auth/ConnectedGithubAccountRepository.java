package com.platform.cicd.auth;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface ConnectedGithubAccountRepository extends JpaRepository<ConnectedGithubAccount, Long> {

    Optional<ConnectedGithubAccount> findByUserId(Long userId);

    Optional<ConnectedGithubAccount> findByGithubUserId(String githubUserId);

    boolean existsByGithubUserId(String githubUserId);

    boolean existsByUserId(Long userId);
}

