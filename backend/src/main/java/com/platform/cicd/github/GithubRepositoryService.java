package com.platform.cicd.github;

import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.repository.RepositoryRepository;
import com.platform.cicd.repository.RepositoryService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
public class GithubRepositoryService {

    private final GithubApiClient githubApiClient;
    private final RepositoryService repositoryService;
    private final RepositoryRepository repositoryRepository;
    private final GithubAppService githubAppService;

    @Transactional(readOnly = true)
    public GithubRepoPageResponse discoverRepositories(Long trustedUserId, int page, int perPage) {
        List<GithubAppInstallationDto> installations = githubAppService.getUserInstallations(trustedUserId);
        if (installations.isEmpty()) {
            throw new ResourceNotFoundException("No authorized GitHub App installation found for your account. Please install the GitHub App to discover repositories.");
        }

        // Query the user's primary authorized GitHub App installation
        GithubInstallationRepositoriesResponse instRepos = githubAppService.getInstallationRepositories(
                trustedUserId, installations.get(0).getId(), page, perPage
        );
        List<GithubRepoDto> repos = (instRepos != null && instRepos.getRepositories() != null)
                ? instRepos.getRepositories()
                : Collections.emptyList();

        Set<Long> linkedRepoIds = repositoryRepository.findByUserId(trustedUserId).stream()
                .map(Repository::getGithubRepoId)
                .collect(Collectors.toSet());

        for (GithubRepoDto repo : repos) {
            repo.setIsLinked(linkedRepoIds.contains(repo.getId()));
        }

        return GithubRepoPageResponse.builder()
                .page(Math.max(page, 1))
                .perPage(perPage > 0 ? perPage : 30)
                .totalReturned(repos.size())
                .repositories(repos)
                .build();
    }

    @Transactional
    public Repository linkRepository(Long trustedUserId, LinkRepositoryRequest request) {
        if (request == null || request.getGithubRepoId() == null) {
            throw new IllegalArgumentException("GitHub repository ID is required for linking");
        }

        if (repositoryRepository.existsByUserIdAndGithubRepoId(trustedUserId, request.getGithubRepoId())) {
            throw new ResourceConflictException("Repository is already linked to your account");
        }

        String accessToken = resolveRepositoryAccessToken(trustedUserId, request.getInstallationId(), request.getGithubRepoId());

        GithubRepoDto githubRepo = githubApiClient.getRepositoryById(accessToken, request.getGithubRepoId());
        if (githubRepo == null || githubRepo.getId() == null) {
            throw new ResourceNotFoundException("Repository not found or access denied on GitHub: " + request.getGithubRepoId());
        }

        Repository savedRepository = repositoryService.linkRepository(
                trustedUserId,
                githubRepo.getId(),
                githubRepo.getOwnerName(),
                githubRepo.getName(),
                githubRepo.getFullName(),
                githubRepo.getCloneUrl(),
                githubRepo.getDefaultBranch(),
                Boolean.TRUE.equals(githubRepo.getIsPrivate())
        );

        log.info("Platform user ID [{}] successfully linked repository [{}] via GitHub App", trustedUserId, githubRepo.getFullName());
        return savedRepository;
    }

    @Transactional
    public Repository syncRepository(Long trustedUserId, Long repositoryId) {
        Repository repo = repositoryRepository.findByIdAndUserId(repositoryId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Repository not found with id: " + repositoryId));

        try {
            String accessToken = resolveRepositoryAccessToken(trustedUserId, null, repo.getGithubRepoId());
            GithubRepoDto githubRepo = githubApiClient.getRepositoryById(accessToken, repo.getGithubRepoId());
            if (githubRepo == null || githubRepo.getId() == null) {
                markRepositoryInactive(repo, "GitHub repository not found during sync");
            } else {
                repo.setRepoName(githubRepo.getName());
                repo.setOwnerName(githubRepo.getOwnerName());
                repo.setFullName(githubRepo.getFullName());
                repo.setDefaultBranch(githubRepo.getDefaultBranch());
                repo.setCloneUrl(githubRepo.getCloneUrl());
                repo.setIsPrivate(Boolean.TRUE.equals(githubRepo.getIsPrivate()));
                repo.setIsActive(true);
                repositoryRepository.save(repo);
                log.info("Refreshed metadata for repository [{}] (id: {})", repo.getFullName(), repo.getId());
            }
        } catch (ResourceNotFoundException e) {
            markRepositoryInactive(repo, "Repository was deleted or installation access was revoked on GitHub: " + e.getMessage());
        } catch (Exception e) {
            log.error("Failed to sync repository [{}] with GitHub: {}", repo.getFullName(), e.getMessage());
            throw new IllegalArgumentException("GitHub synchronization failed: " + e.getMessage());
        }

        return repositoryRepository.findByIdAndUserId(repositoryId, trustedUserId).orElse(repo);
    }

    @Transactional
    public List<Repository> syncAllRepositories(Long trustedUserId) {
        List<Repository> userRepos = repositoryRepository.findByUserId(trustedUserId);
        List<Repository> syncedList = new ArrayList<>();

        for (Repository repo : userRepos) {
            try {
                syncedList.add(syncRepository(trustedUserId, repo.getId()));
            } catch (Exception e) {
                log.warn("Could not sync repository id {} for user {}: {}", repo.getId(), trustedUserId, e.getMessage());
                syncedList.add(repo);
            }
        }
        return syncedList;
    }

    @Transactional(readOnly = true)
    public List<Repository> getLinkedRepositories(Long trustedUserId) {
        return repositoryService.getUserRepositories(trustedUserId);
    }

    @Transactional
    public void unlinkRepository(Long trustedUserId, Long repositoryId) {
        repositoryService.unlinkRepository(trustedUserId, repositoryId);
        log.info("User ID [{}] unlinked repository ID [{}]", trustedUserId, repositoryId);
    }

    private String resolveRepositoryAccessToken(Long trustedUserId, Long installationId, Long githubRepoId) {
        if (installationId != null) {
            githubAppService.verifyUserInstallationAccess(trustedUserId, installationId);
            return githubAppService.getInstallationAccessToken(installationId);
        }

        List<GithubAppInstallationDto> installations = githubAppService.getUserInstallations(trustedUserId);
        if (installations.isEmpty()) {
            throw new ResourceNotFoundException("No authorized GitHub App installation found. Please install the GitHub App first.");
        }

        if (githubRepoId != null) {
            for (GithubAppInstallationDto inst : installations) {
                String token = githubAppService.getInstallationAccessToken(inst.getId());
                if (githubApiClient.hasRepositoryAccess(token, githubRepoId)) {
                    return token;
                }
            }
            throw new ResourceNotFoundException("No authorized GitHub App installation found with access to repository ID: " + githubRepoId + ". Please ensure the repository is added to your GitHub App installation.");
        }

        return githubAppService.getInstallationAccessToken(installations.get(0).getId());
    }

    private void markRepositoryInactive(Repository repo, String reason) {
        log.warn("Marking repository [{}] (id: {}) inactive: {}", repo.getFullName(), repo.getId(), reason);
        repo.setIsActive(false);
        repositoryRepository.save(repo);
    }
}

