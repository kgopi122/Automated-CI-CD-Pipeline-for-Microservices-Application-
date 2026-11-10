package com.platform.cicd.deployment;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.repository.RepositoryRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

@Service
@RequiredArgsConstructor
public class DeploymentService {

    private final DeploymentRepository deploymentRepository;
    private final BuildRepository buildRepository;
    private final RepositoryRepository repositoryRepository;

    @Transactional
    public Deployment createDeployment(Long trustedUserId,
                                       Long repositoryId,
                                       Long buildId,
                                       String environmentName,
                                       String previewSubdomain,
                                       String previewUrl,
                                       Integer allocatedPort,
                                       Instant expiresAt) {
        if (environmentName == null || environmentName.isBlank()) {
            throw new IllegalArgumentException("Environment name cannot be empty");
        }
        if (previewSubdomain == null || previewSubdomain.isBlank()) {
            throw new IllegalArgumentException("Preview subdomain cannot be empty");
        }
        if (previewUrl == null || previewUrl.isBlank()) {
            throw new IllegalArgumentException("Preview URL cannot be empty");
        }

        // Validate that the repository belongs to the trusted user
        Repository repository = repositoryRepository.findByIdAndUserId(repositoryId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Repository not found with id: " + repositoryId));

        // Validate that the referenced build belongs to the same user and repository
        Build build = buildRepository.findByIdAndUserIdAndRepositoryId(buildId, trustedUserId, repositoryId)
                .orElseThrow(() -> new ResourceNotFoundException("Build id " + buildId + " does not belong to user id " + trustedUserId + " and repository id " + repositoryId));

        String sanitizedSubdomain = previewSubdomain.trim().toLowerCase();
        if (deploymentRepository.existsByPreviewSubdomain(sanitizedSubdomain)) {
            throw new ResourceConflictException("Preview subdomain already in use: " + sanitizedSubdomain);
        }

        Deployment deployment = Deployment.builder()
                .build(build)
                .user(repository.getUser())
                .repository(repository)
                .environmentName(environmentName.trim())
                .previewSubdomain(sanitizedSubdomain)
                .previewUrl(previewUrl.trim())
                .allocatedPort(allocatedPort)
                .status(DeploymentStatus.STARTING)
                .healthStatus(DeploymentHealthStatus.UNKNOWN)
                .expiresAt(expiresAt)
                .build();

        return deploymentRepository.save(deployment);
    }

    @Transactional(readOnly = true)
    public Deployment getDeployment(Long trustedUserId, Long deploymentId) {
        return deploymentRepository.findByIdAndUserId(deploymentId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Deployment not found with id: " + deploymentId));
    }

    @Transactional(readOnly = true)
    public List<Deployment> getUserDeployments(Long trustedUserId) {
        return deploymentRepository.findByUserId(trustedUserId);
    }

    @Transactional(readOnly = true)
    public List<Deployment> getDeploymentsByRepository(Long trustedUserId, Long repositoryId) {
        if (!repositoryRepository.existsById(repositoryId)) {
            throw new ResourceNotFoundException("Repository not found with id: " + repositoryId);
        }
        return deploymentRepository.findByRepositoryIdAndUserId(repositoryId, trustedUserId);
    }

    @Transactional(readOnly = true)
    public Deployment getDeploymentBySubdomain(String previewSubdomain) {
        return deploymentRepository.findByPreviewSubdomain(previewSubdomain.trim().toLowerCase())
                .orElseThrow(() -> new ResourceNotFoundException("Deployment not found for subdomain: " + previewSubdomain));
    }

    @Transactional
    public Deployment stopDeployment(Long trustedUserId, Long deploymentId) {
        Deployment deployment = getDeployment(trustedUserId, deploymentId);
        if (deployment.getStatus() == DeploymentStatus.TERMINATED) {
            throw new IllegalStateException("Cannot stop a terminated deployment");
        }
        deployment.setStatus(DeploymentStatus.STOPPED);
        return deploymentRepository.save(deployment);
    }

    @Transactional
    public Deployment restartDeployment(Long trustedUserId, Long deploymentId) {
        Deployment deployment = getDeployment(trustedUserId, deploymentId);
        if (deployment.getStatus() == DeploymentStatus.TERMINATED) {
            throw new IllegalStateException("Cannot restart a terminated deployment");
        }
        deployment.setStatus(DeploymentStatus.STARTING);
        deployment.setHealthStatus(DeploymentHealthStatus.UNKNOWN);
        return deploymentRepository.save(deployment);
    }

    @Transactional
    public Deployment redeploy(Long trustedUserId, Long deploymentId, Long newBuildId) {
        Deployment deployment = getDeployment(trustedUserId, deploymentId);
        if (deployment.getStatus() == DeploymentStatus.TERMINATED) {
            throw new IllegalStateException("Cannot redeploy a terminated deployment");
        }

        Long repositoryId = deployment.getRepository().getId();
        Build newBuild = buildRepository.findByIdAndUserIdAndRepositoryId(newBuildId, trustedUserId, repositoryId)
                .orElseThrow(() -> new ResourceNotFoundException("Build id " + newBuildId + " does not belong to user id " + trustedUserId + " and repository id " + repositoryId));

        deployment.setBuild(newBuild);
        deployment.setStatus(DeploymentStatus.STARTING);
        deployment.setHealthStatus(DeploymentHealthStatus.UNKNOWN);
        return deploymentRepository.save(deployment);
    }

    @Transactional
    public Deployment terminateDeployment(Long trustedUserId, Long deploymentId) {
        Deployment deployment = getDeployment(trustedUserId, deploymentId);
        deployment.setStatus(DeploymentStatus.TERMINATED);
        return deploymentRepository.save(deployment);
    }

    @Transactional(readOnly = true)
    public List<Deployment> getExpiredDeployments(Instant now) {
        return deploymentRepository.findByStatusAndExpiresAtBefore(DeploymentStatus.RUNNING, now);
    }
}

