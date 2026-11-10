package com.platform.cicd.repository;

import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.security.EncryptionService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class RepositoryConfigurationService {

    private final RepositoryConfigurationRepository configurationRepository;
    private final EncryptionService encryptionService;

    @Transactional(readOnly = true)
    public RepositoryConfiguration getConfiguration(Long trustedUserId, Long repoId) {
        RepositoryConfiguration config = configurationRepository.findByRepositoryIdAndRepositoryUserId(repoId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Configuration not found for repository id: " + repoId));
        return sanitize(config);
    }

    @Transactional
    public RepositoryConfiguration updateConfiguration(Long trustedUserId,
                                                       Long repoId,
                                                       String dockerfilePath,
                                                       String buildContextPath,
                                                       Integer targetPort,
                                                       String autoDeployBranch,
                                                       Boolean autoDeployEnabled,
                                                       Boolean previewEnvEnabled) {
        RepositoryConfiguration config = configurationRepository.findByRepositoryIdAndRepositoryUserId(repoId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Configuration not found for repository id: " + repoId));

        if (dockerfilePath != null && !dockerfilePath.isBlank()) {
            config.setDockerfilePath(dockerfilePath.trim());
        }
        if (buildContextPath != null && !buildContextPath.isBlank()) {
            config.setBuildContextPath(buildContextPath.trim());
        }
        if (targetPort != null) {
            if (targetPort <= 0 || targetPort > 65535) {
                throw new IllegalArgumentException("Target port must be between 1 and 65535: " + targetPort);
            }
            config.setTargetPort(targetPort);
        }
        if (autoDeployBranch != null && !autoDeployBranch.isBlank()) {
            config.setAutoDeployBranch(autoDeployBranch.trim());
        }
        if (autoDeployEnabled != null) {
            config.setAutoDeployEnabled(autoDeployEnabled);
        }
        if (previewEnvEnabled != null) {
            config.setPreviewEnvEnabled(previewEnvEnabled);
        }

        RepositoryConfiguration updated = configurationRepository.save(config);
        return sanitize(updated);
    }

    @Transactional
    public RepositoryConfiguration updateEnvironmentVariables(Long trustedUserId, Long repoId, String plaintextEnvVariables) {
        RepositoryConfiguration config = configurationRepository.findByRepositoryIdAndRepositoryUserId(repoId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Configuration not found for repository id: " + repoId));

        config.setEnvVariablesEncrypted(plaintextEnvVariables != null ? encryptionService.encrypt(plaintextEnvVariables) : null);
        RepositoryConfiguration updated = configurationRepository.save(config);
        return sanitize(updated);
    }

    @Transactional(readOnly = true)
    public String getDecryptedEnvironmentVariables(Long trustedUserId, Long repoId) {
        RepositoryConfiguration config = configurationRepository.findByRepositoryIdAndRepositoryUserId(repoId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Configuration not found for repository id: " + repoId));

        if (config.getEnvVariablesEncrypted() == null) {
            return null;
        }
        return encryptionService.decrypt(config.getEnvVariablesEncrypted());
    }

    private RepositoryConfiguration sanitize(RepositoryConfiguration source) {
        return RepositoryConfiguration.builder()
                .id(source.getId())
                .repository(source.getRepository())
                .dockerfilePath(source.getDockerfilePath())
                .buildContextPath(source.getBuildContextPath())
                .targetPort(source.getTargetPort())
                .envVariablesEncrypted(null)
                .autoDeployBranch(source.getAutoDeployBranch())
                .autoDeployEnabled(source.getAutoDeployEnabled())
                .previewEnvEnabled(source.getPreviewEnvEnabled())
                .createdAt(source.getCreatedAt())
                .updatedAt(source.getUpdatedAt())
                .build();
    }
}

