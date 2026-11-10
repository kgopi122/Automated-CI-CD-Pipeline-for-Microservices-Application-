package com.platform.cicd.jenkins;

import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.repository.RepositoryRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class JenkinsJobService {

    private final JenkinsJobRepository jenkinsJobRepository;
    private final RepositoryRepository repositoryRepository;

    @Transactional
    public JenkinsJob createJenkinsJob(Long trustedUserId,
                                       Long repositoryId,
                                       String jobType,
                                       String jobName,
                                       String jobUrl,
                                       String jenkinsfileStrategy) {
        Repository repository = repositoryRepository.findByIdAndUserId(repositoryId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Repository not found with id: " + repositoryId));

        String resolvedType = (jobType != null && !jobType.isBlank()) ? jobType.trim().toUpperCase() : "DEFAULT";

        if (jenkinsJobRepository.findByRepositoryIdAndJobType(repositoryId, resolvedType).isPresent()) {
            throw new ResourceConflictException("Jenkins job of type '" + resolvedType + "' already exists for repository id: " + repositoryId);
        }

        if (jobName == null || jobName.isBlank()) {
            throw new IllegalArgumentException("Jenkins job name cannot be empty");
        }

        if (jenkinsJobRepository.existsByJobName(jobName.trim())) {
            throw new ResourceConflictException("Jenkins job with name '" + jobName + "' already exists");
        }

        if (jobUrl == null || jobUrl.isBlank()) {
            throw new IllegalArgumentException("Jenkins job URL cannot be empty");
        }

        JenkinsJob job = JenkinsJob.builder()
                .repository(repository)
                .jobType(resolvedType)
                .jobName(jobName.trim())
                .jobUrl(jobUrl.trim())
                .jenkinsfileStrategy(jenkinsfileStrategy != null ? jenkinsfileStrategy.trim() : "DYNAMIC")
                .build();

        return jenkinsJobRepository.save(job);
    }

    @Transactional(readOnly = true)
    public JenkinsJob getJobByRepository(Long trustedUserId, Long repositoryId, String jobType) {
        String resolvedType = (jobType != null && !jobType.isBlank()) ? jobType.trim().toUpperCase() : "DEFAULT";
        return jenkinsJobRepository.findByRepositoryIdAndRepositoryUserIdAndJobType(repositoryId, trustedUserId, resolvedType)
                .orElseThrow(() -> new ResourceNotFoundException("Jenkins job of type '" + resolvedType + "' not found for repository id: " + repositoryId));
    }

    @Transactional
    public JenkinsJob updateJenkinsJob(Long trustedUserId, Long jobId, String jobUrl, String jenkinsfileStrategy) {
        JenkinsJob job = jenkinsJobRepository.findById(jobId)
                .orElseThrow(() -> new ResourceNotFoundException("Jenkins job not found with id: " + jobId));

        // Enforce repository ownership
        if (!job.getRepository().getUser().getId().equals(trustedUserId)) {
            throw new ResourceNotFoundException("Jenkins job not found with id: " + jobId);
        }

        if (jobUrl != null && !jobUrl.isBlank()) {
            job.setJobUrl(jobUrl.trim());
        }
        if (jenkinsfileStrategy != null && !jenkinsfileStrategy.isBlank()) {
            job.setJenkinsfileStrategy(jenkinsfileStrategy.trim());
        }

        return jenkinsJobRepository.save(job);
    }

    @Transactional
    public void deleteJenkinsJob(Long trustedUserId, Long jobId) {
        JenkinsJob job = jenkinsJobRepository.findById(jobId)
                .orElseThrow(() -> new ResourceNotFoundException("Jenkins job not found with id: " + jobId));

        if (!job.getRepository().getUser().getId().equals(trustedUserId)) {
            throw new ResourceNotFoundException("Jenkins job not found with id: " + jobId);
        }

        jenkinsJobRepository.delete(job);
    }
}

