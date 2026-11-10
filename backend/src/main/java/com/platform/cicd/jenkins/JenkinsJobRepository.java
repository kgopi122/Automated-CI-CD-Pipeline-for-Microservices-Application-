package com.platform.cicd.jenkins;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface JenkinsJobRepository extends JpaRepository<JenkinsJob, Long> {

    Optional<JenkinsJob> findByRepositoryIdAndJobType(Long repositoryId, String jobType);

    Optional<JenkinsJob> findByRepositoryIdAndRepositoryUserIdAndJobType(Long repositoryId, Long userId, String jobType);

    Optional<JenkinsJob> findByJobName(String jobName);

    boolean existsByJobName(String jobName);
}

