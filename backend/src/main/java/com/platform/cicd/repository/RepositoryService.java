package com.platform.cicd.repository;

import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.security.EncryptionService;
import com.platform.cicd.user.User;
import com.platform.cicd.user.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
public class RepositoryService {

    private final RepositoryRepository repositoryRepository;
    private final UserRepository userRepository;
    private final EncryptionService encryptionService;

    @Transactional
    public Repository linkRepository(Long trustedUserId,
                                     Long githubRepoId,
                                     String ownerName,
                                     String repoName,
                                     String fullName,
                                     String cloneUrl,
                                     String defaultBranch,
                                     boolean isPrivate) {
        User user = userRepository.findById(trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("User not found with id: " + trustedUserId));

        if (repositoryRepository.existsByUserIdAndGithubRepoId(trustedUserId, githubRepoId)) {
            throw new ResourceConflictException("Repository already linked to your account: " + fullName);
        }

        Repository repository = Repository.builder()
                .user(user)
                .githubRepoId(githubRepoId)
                .ownerName(ownerName)
                .repoName(repoName)
                .fullName(fullName)
                .cloneUrl(cloneUrl)
                .defaultBranch(defaultBranch != null ? defaultBranch : "main")
                .isPrivate(isPrivate)
                .isActive(true)
                .build();

        RepositoryConfiguration config = RepositoryConfiguration.builder()
                .repository(repository)
                .dockerfilePath("Dockerfile")
                .buildContextPath(".")
                .targetPort(8080)
                .autoDeployBranch(defaultBranch != null ? defaultBranch : "main")
                .autoDeployEnabled(true)
                .previewEnvEnabled(true)
                .build();

        repository.setConfiguration(config);

        Repository saved = repositoryRepository.save(repository);
        return sanitize(saved);
    }

    @Transactional(readOnly = true)
    public List<Repository> getUserRepositories(Long trustedUserId) {
        return repositoryRepository.findByUserId(trustedUserId).stream()
                .map(this::sanitize)
                .toList();
    }

    @Transactional(readOnly = true)
    public Repository getRepository(Long trustedUserId, Long repoId) {
        Repository repo = repositoryRepository.findByIdAndUserId(repoId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Repository not found with id: " + repoId));
        return sanitize(repo);
    }

    @Transactional
    public Repository updateRepository(Long trustedUserId, Long repoId, String defaultBranch, Boolean isActive) {
        Repository repo = repositoryRepository.findByIdAndUserId(repoId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Repository not found with id: " + repoId));

        if (defaultBranch != null && !defaultBranch.isBlank()) {
            repo.setDefaultBranch(defaultBranch.trim());
        }
        if (isActive != null) {
            repo.setIsActive(isActive);
        }

        Repository updated = repositoryRepository.save(repo);
        return sanitize(updated);
    }

    @Transactional
    public void unlinkRepository(Long trustedUserId, Long repoId) {
        Repository repo = repositoryRepository.findByIdAndUserId(repoId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Repository not found with id: " + repoId));
        repositoryRepository.delete(repo);
    }

    @Transactional
    public Repository setWebhookSecret(Long trustedUserId, Long repoId, String plaintextSecret) {
        Repository repo = repositoryRepository.findByIdAndUserId(repoId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Repository not found with id: " + repoId));

        repo.setWebhookSecretEncrypted(plaintextSecret != null ? encryptionService.encrypt(plaintextSecret) : null);
        Repository updated = repositoryRepository.save(repo);
        return sanitize(updated);
    }

    @Transactional(readOnly = true)
    public String getDecryptedWebhookSecret(Long trustedUserId, Long repoId) {
        Repository repo = repositoryRepository.findByIdAndUserId(repoId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Repository not found with id: " + repoId));

        if (repo.getWebhookSecretEncrypted() == null) {
            return null;
        }
        return encryptionService.decrypt(repo.getWebhookSecretEncrypted());
    }

    @Transactional(readOnly = true)
    public String getDecryptedWebhookSecretByRepoId(Long repoId) {
        Repository repo = repositoryRepository.findById(repoId)
                .orElseThrow(() -> new ResourceNotFoundException("Repository not found with id: " + repoId));

        if (repo.getWebhookSecretEncrypted() == null) {
            return null;
        }
        return encryptionService.decrypt(repo.getWebhookSecretEncrypted());
    }

    private Repository sanitize(Repository source) {
        return Repository.builder()
                .id(source.getId())
                .user(source.getUser())
                .githubRepoId(source.getGithubRepoId())
                .ownerName(source.getOwnerName())
                .repoName(source.getRepoName())
                .fullName(source.getFullName())
                .cloneUrl(source.getCloneUrl())
                .defaultBranch(source.getDefaultBranch())
                .isPrivate(source.getIsPrivate())
                .webhookId(source.getWebhookId())
                .webhookSecretEncrypted(null)
                .isActive(source.getIsActive())
                .createdAt(source.getCreatedAt())
                .updatedAt(source.getUpdatedAt())
                .build();
    }
}

