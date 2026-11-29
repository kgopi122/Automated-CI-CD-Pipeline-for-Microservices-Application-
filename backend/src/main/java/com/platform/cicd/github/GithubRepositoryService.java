package com.platform.cicd.github;

import com.platform.cicd.auth.GithubAccountService;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.jenkins.JenkinsApiClient;
import com.platform.cicd.jenkins.JenkinsExecutionEnvironment;
import com.platform.cicd.jenkins.JenkinsNodeInfo;
import com.platform.cicd.pipeline.CiCdConfigGeneratorService;
import com.platform.cicd.pipeline.CiCdConfigValidationService;
import com.platform.cicd.pipeline.ConfigRelationshipReport;
import com.platform.cicd.pipeline.DetectedConfigFileDto;
import com.platform.cicd.pipeline.ProjectDetectionResponse;
import com.platform.cicd.pipeline.ProjectDetectionService;
import com.platform.cicd.pipeline.ServiceAnalysisDto;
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
import java.util.Optional;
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
    private final GithubAccountService githubAccountService;
    private final ProjectDetectionService projectDetectionService = new ProjectDetectionService();
    private final CiCdConfigGeneratorService configGeneratorService = new CiCdConfigGeneratorService();
    private final CiCdConfigValidationService configValidationService = new CiCdConfigValidationService();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private JenkinsApiClient jenkinsApiClient;

    @Transactional(readOnly = true)
    public GithubRepoPageResponse discoverRepositories(Long trustedUserId, int page, int perPage) {
        List<GithubRepoDto> repos = null;
        org.springframework.security.authentication.BadCredentialsException oauthFailure = null;

        // 1. Try OAuth user token first (most common for OAuth-connected users)
        if (githubAccountService != null && githubAccountService.hasConnectedAccount(trustedUserId)) {
            try {
                String accessToken = githubAccountService.getDecryptedAccessToken(trustedUserId);
                repos = githubApiClient.getUserRepositories(accessToken, page, perPage);
                log.info("Discovered {} repositories for user ID [{}] via OAuth token", repos.size(), trustedUserId);
            } catch (org.springframework.security.authentication.BadCredentialsException bce) {
                oauthFailure = bce;
                log.warn("GitHub OAuth token expired/revoked during discoverRepositories for user ID [{}]. Checking GitHub App fallback.", trustedUserId);
            }
        }

        if (repos == null && githubAppService != null && githubAppService.isConfigured()) {
            // 2. Fall back to GitHub App installations
            List<GithubAppInstallationDto> installations = githubAppService.getUserInstallations(trustedUserId);
            if (!installations.isEmpty()) {
                GithubInstallationRepositoriesResponse instRepos = githubAppService.getInstallationRepositories(
                        trustedUserId, installations.get(0).getId(), page, perPage
                );
                repos = (instRepos != null && instRepos.getRepositories() != null)
                        ? instRepos.getRepositories()
                        : Collections.emptyList();
                log.info("Discovered {} repositories for user ID [{}] via GitHub App installation", repos.size(), trustedUserId);
            }
        }

        if (repos == null) {
            if (oauthFailure != null) {
                String ghUsername = null;
                try {
                    var account = githubAccountService.getAccount(trustedUserId);
                    ghUsername = account != null ? account.getGithubUsername() : null;
                } catch (Exception ignored) {
                }
                List<GithubRepoDto> publicRepos = (ghUsername != null && !ghUsername.isBlank())
                        ? githubApiClient.getPublicUserRepositories(ghUsername, page, perPage)
                        : Collections.emptyList();

                Set<Long> linkedRepoIds = repositoryRepository.findByUserId(trustedUserId).stream()
                        .map(Repository::getGithubRepoId)
                        .collect(Collectors.toSet());
                for (GithubRepoDto repo : publicRepos) {
                    repo.setIsLinked(linkedRepoIds.contains(repo.getId()));
                }

                return GithubRepoPageResponse.builder()
                        .page(Math.max(page, 1))
                        .perPage(perPage > 0 ? perPage : 30)
                        .totalReturned(publicRepos.size())
                        .repositories(publicRepos)
                        .oauthTokenExpired(true)
                        .warning("GitHub OAuth token expired or revoked. Showing public repositories — reconnect GitHub to access private repositories.")
                        .build();
            }
            throw new ResourceNotFoundException("No authorized GitHub App installation found. Please connect your GitHub account or install the GitHub App to discover repositories.");
        }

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

        String accessToken = null;
        GithubRepoDto githubRepo = null;
        try {
            accessToken = resolveRepositoryAccessToken(trustedUserId, request.getInstallationId(), request.getGithubRepoId());
            githubRepo = githubApiClient.getRepositoryById(accessToken, request.getGithubRepoId());
        } catch (org.springframework.security.authentication.BadCredentialsException | ResourceNotFoundException authOrMissingEx) {
            if (request.getInstallationId() == null) {
                try {
                    GithubRepoDto publicRepo = githubApiClient.getRepositoryById(null, request.getGithubRepoId());
                    if (publicRepo != null && publicRepo.getId() != null && !Boolean.TRUE.equals(publicRepo.getIsPrivate())) {
                        githubRepo = publicRepo;
                        log.info("Linking public repository [{}] without active OAuth token for user ID [{}]",
                                publicRepo.getFullName(), trustedUserId);
                    }
                } catch (IllegalArgumentException rateOrApiEx) {
                    if (rateOrApiEx.getMessage() != null && rateOrApiEx.getMessage().toLowerCase().contains("rate limit")) {
                        throw new IllegalArgumentException(
                                "GitHub unauthenticated API rate limit exceeded. Please reconnect your GitHub account to link this repository.",
                                rateOrApiEx);
                    }
                } catch (Exception ignored) {
                    // Fall through and rethrow original auth/missing exception
                }
            }
            if (githubRepo == null) {
                throw authOrMissingEx;
            }
        }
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

    @Transactional
    public Repository ensureRepositoryLinked(Long trustedUserId, Long githubRepoId, Long installationId) {
        if (githubRepoId == null) {
            throw new IllegalArgumentException("GitHub repository ID is required");
        }
        return repositoryRepository.findByUserIdAndGithubRepoId(trustedUserId, githubRepoId)
                .orElseGet(() -> linkRepository(
                        trustedUserId,
                        LinkRepositoryRequest.builder()
                                .githubRepoId(githubRepoId)
                                .installationId(installationId)
                                .build()
                ));
    }

    @Transactional(readOnly = true)
    public List<String> getRepositoryBranches(Long trustedUserId, Long githubRepoId) {
        String accessToken = null;
        org.springframework.security.authentication.BadCredentialsException authFailure = null;
        try {
            accessToken = resolveRepositoryAccessToken(trustedUserId, null, githubRepoId);
        } catch (org.springframework.security.authentication.BadCredentialsException bce) {
            authFailure = bce;
        } catch (ResourceNotFoundException ignored) {
            // Will check if repository is public below
        }

        if (accessToken == null) {
            Repository linkedRepo = repositoryRepository.findByUserIdAndGithubRepoId(trustedUserId, githubRepoId).orElse(null);
            boolean knownPrivate = linkedRepo != null && Boolean.TRUE.equals(linkedRepo.getIsPrivate());
            if (!knownPrivate) {
                GithubRepoDto publicRepo = githubApiClient.getRepositoryById(null, githubRepoId);
                if (publicRepo != null && publicRepo.getId() != null && !Boolean.TRUE.equals(publicRepo.getIsPrivate())) {
                    return githubApiClient.getRepositoryBranches(null, publicRepo.getOwnerName(), publicRepo.getName());
                }
            }
            if (authFailure != null) {
                throw authFailure;
            }
            throw new org.springframework.security.authentication.BadCredentialsException(
                    "GitHub authorization is required to inspect branches for this repository. Please reconnect GitHub.");
        }

        GithubRepoDto githubRepo = githubApiClient.getRepositoryById(accessToken, githubRepoId);
        if (githubRepo == null || githubRepo.getId() == null) {
            throw new ResourceNotFoundException("Repository not found or access denied on GitHub: " + githubRepoId);
        }
        return githubApiClient.getRepositoryBranches(accessToken, githubRepo.getOwnerName(), githubRepo.getName());
    }

    @Transactional(readOnly = true)
    public ProjectDetectionResponse detectProjectStack(Long trustedUserId, Long githubRepoId, String branch) {
        Repository linkedRepo = repositoryRepository.findByUserIdAndGithubRepoId(trustedUserId, githubRepoId).orElse(null);

        String accessToken = null;
        boolean tokenExpired = false;
        try {
            accessToken = resolveRepositoryAccessToken(trustedUserId, null, githubRepoId);
        } catch (org.springframework.security.authentication.BadCredentialsException bce) {
            tokenExpired = true;
            log.warn("GitHub OAuth token expired/revoked during detectProjectStack for repo {}: {}", githubRepoId, bce.getMessage());
        } catch (ResourceNotFoundException rnfe) {
            log.warn("No GitHub auth token resolved for repo {}: {}", githubRepoId, rnfe.getMessage());
        }

        // If auth failed, allow live inspection ONLY for public repositories via unauthenticated GitHub API
        if (accessToken == null) {
            boolean knownPrivate = linkedRepo != null && Boolean.TRUE.equals(linkedRepo.getIsPrivate());
            if (!knownPrivate) {
                try {
                    GithubRepoDto publicRepo = githubApiClient.getRepositoryById(null, githubRepoId);
                    if (publicRepo != null && publicRepo.getId() != null && !Boolean.TRUE.equals(publicRepo.getIsPrivate())) {
                        return inspectLiveRepository(null, publicRepo, linkedRepo, branch, tokenExpired,
                                tokenExpired ? "GitHub OAuth token expired or revoked — inspected public repository via GitHub public API. Reconnect GitHub for private repos and higher rate limits." : null);
                    }
                } catch (Exception ex) {
                    log.debug("Unauthenticated public repo lookup failed for {}: {}", githubRepoId, ex.getMessage());
                }
            }

            if (linkedRepo != null) {
                String defaultBranch = linkedRepo.getDefaultBranch() != null ? linkedRepo.getDefaultBranch() : "main";
                String targetBranch = (branch != null && !branch.isBlank()) ? branch.trim() : defaultBranch;
                ProjectDetectionResponse fallback = projectDetectionService.detect(
                        Collections.emptyList(), null, null, linkedRepo.getFullName(), defaultBranch
                );
                fallback.setGithubRepoId(linkedRepo.getGithubRepoId());
                fallback.setLinkedRepositoryId(linkedRepo.getId());
                fallback.setIsLinked(true);
                fallback.setHasWebhookConfigured(linkedRepo.getWebhookId() != null);
                fallback.setOwnerName(linkedRepo.getOwnerName());
                fallback.setRepoName(linkedRepo.getRepoName());
                fallback.setFullName(linkedRepo.getFullName());
                fallback.setCloneUrl(linkedRepo.getCloneUrl());
                fallback.setIsPrivate(Boolean.TRUE.equals(linkedRepo.getIsPrivate()));
                fallback.setDefaultBranch(defaultBranch);
                fallback.setSelectedBranch("");
                fallback.setBranches(Collections.emptyList());
                fallback.setBranchesLive(false);
                fallback.setBranchStatus("AUTHENTICATION_REQUIRED");
                fallback.setAnalysisState("AUTHENTICATION_REQUIRED");
                fallback.setBranchValidationMessage("GitHub authorization failed or expired. Reconnect GitHub to retrieve branches.");
                fallback.setGithubTokenExpired(true);
                fallback.setLiveInspectionSucceeded(false);
                fallback.setTechnologyLabel("Inspection Unavailable (Reconnect GitHub)");
                if (fallback.getCommandSources() != null) {
                    fallback.getCommandSources().put("docker", "Inspection unavailable");
                }
                fallback.setDetectionWarning("Live repository inspection unavailable — reconnect GitHub to retrieve repository files.");
                return fallback;
            }
            throw new IllegalArgumentException("GitHub OAuth token is invalid or expired. Please disconnect and reconnect your GitHub account.");
        }

        GithubRepoDto githubRepo = githubApiClient.getRepositoryById(accessToken, githubRepoId);
        if (githubRepo == null || githubRepo.getId() == null) {
            throw new ResourceNotFoundException("Repository not found or access denied on GitHub: " + githubRepoId);
        }
        return inspectLiveRepository(accessToken, githubRepo, linkedRepo, branch, false, null);
    }

    private ProjectDetectionResponse inspectLiveRepository(String accessToken,
                                                           GithubRepoDto githubRepo,
                                                           Repository linkedRepo,
                                                           String branch,
                                                           boolean tokenExpired,
                                                           String warning) {
        String defaultBranch = githubRepo.getDefaultBranch() != null ? githubRepo.getDefaultBranch() : "";
        String requestedBranch = (branch != null && !branch.isBlank()) ? branch.trim() : null;

        List<String> branches = Collections.emptyList();
        boolean branchesLive = true;
        String branchStatus = "SUCCESS";
        String analysisState = "SUCCESS";
        String branchValidationMessage = null;
        String targetBranch = "";

        try {
            List<String> fetched = githubApiClient.getRepositoryBranches(accessToken, githubRepo.getOwnerName(), githubRepo.getName());
            branches = fetched != null ? fetched : Collections.emptyList();
            if (branches.isEmpty()) {
                branchStatus = "EMPTY_REPOSITORY";
                analysisState = "EMPTY_REPOSITORY";
                branchValidationMessage = "Repository has no branches or commits on GitHub. Push an initial commit/branch before triggering a build.";
            } else if (requestedBranch != null && branches.contains(requestedBranch)) {
                targetBranch = requestedBranch;
            } else if (requestedBranch != null) {
                branchStatus = "BRANCH_NOT_FOUND";
                analysisState = "PARTIAL_SUCCESS";
                targetBranch = (!defaultBranch.isBlank() && branches.contains(defaultBranch)) ? defaultBranch : branches.get(0);
                branchValidationMessage = "Branch '" + requestedBranch + "' was not found on GitHub. Available branches: "
                        + String.join(", ", branches) + ". Selected '" + targetBranch + "'.";
            } else {
                targetBranch = (!defaultBranch.isBlank() && branches.contains(defaultBranch)) ? defaultBranch : branches.get(0);
            }
        } catch (org.springframework.security.authentication.BadCredentialsException bce) {
            throw bce;
        } catch (ResourceNotFoundException rnfe) {
            branchesLive = false;
            branchStatus = "NOT_FOUND";
            analysisState = "NOT_FOUND";
            branchValidationMessage = rnfe.getMessage();
            log.warn("Repository not found during branch inspection for repo=[{}]: {}", githubRepo.getFullName(), rnfe.getMessage());
        } catch (Exception ex) {
            branchesLive = false;
            String msg = ex.getMessage() != null ? ex.getMessage() : "Unknown GitHub API error";
            String lower = msg.toLowerCase();
            if (lower.contains("rate limit")) {
                branchStatus = "RATE_LIMITED";
                analysisState = "RATE_LIMITED";
            } else if (lower.contains("forbidden")) {
                branchStatus = "PERMISSION_DENIED";
                analysisState = "PERMISSION_DENIED";
            } else if (lower.contains("empty")) {
                branchStatus = "EMPTY_REPOSITORY";
                analysisState = "EMPTY_REPOSITORY";
            } else {
                branchStatus = "API_UNAVAILABLE";
                analysisState = "API_UNAVAILABLE";
            }
            branchValidationMessage = "GitHub branch retrieval failed (" + branchStatus + "): " + msg;
            log.warn("Branch API failed for repo=[{}]: status={}, error={}", githubRepo.getFullName(), branchStatus, msg);
        }

        log.info("Branch inspection for repo=[{}]: state={}, branchStatus={}, defaultBranch=[{}], selectedBranch=[{}], retrievedBranches={}",
                githubRepo.getFullName(), analysisState, branchStatus, defaultBranch, targetBranch, branches);

        List<String> repoPaths = Collections.emptyList();
        boolean treeTruncated = false;
        if (!targetBranch.isBlank()) {
            GithubApiClient.TreeFetchResult treeRes = githubApiClient.getRepositoryTreeResult(
                    accessToken, githubRepo.getOwnerName(), githubRepo.getName(), targetBranch);
            if (treeRes != null) {
                repoPaths = treeRes.paths() != null ? treeRes.paths() : Collections.emptyList();
                treeTruncated = treeRes.truncated();
            } else {
                List<String> fallbackPaths = githubApiClient.getRepositoryTreePaths(
                        accessToken, githubRepo.getOwnerName(), githubRepo.getName(), targetBranch);
                repoPaths = fallbackPaths != null ? fallbackPaths : Collections.emptyList();
            }
        }
        if (treeTruncated && "SUCCESS".equals(analysisState)) {
            analysisState = "PARTIAL_SUCCESS";
        }
        java.util.Map<String, String> manifestContents = new java.util.LinkedHashMap<>();
        for (String path : repoPaths) {
            if (path.endsWith("pom.xml") || path.endsWith("build.gradle") || path.endsWith("build.gradle.kts")
                    || path.endsWith("package.json") || path.endsWith("requirements.txt")
                    || path.endsWith("pyproject.toml") || path.endsWith("go.mod") || path.endsWith("Cargo.toml")) {
                if (!manifestContents.containsKey(path) && manifestContents.size() < 25) {
                    githubApiClient.getRepositoryFileContent(accessToken, githubRepo.getOwnerName(), githubRepo.getName(), path, targetBranch)
                            .ifPresent(content -> manifestContents.put(path, content));
                }
            }
        }

        ProjectDetectionResponse detection = projectDetectionService.detect(
                repoPaths, manifestContents, githubRepo.getFullName(), defaultBranch
        );

        detection.setGithubRepoId(githubRepo.getId());
        detection.setLinkedRepositoryId(linkedRepo != null ? linkedRepo.getId() : null);
        detection.setIsLinked(linkedRepo != null);
        detection.setHasWebhookConfigured(linkedRepo != null && linkedRepo.getWebhookId() != null);
        detection.setOwnerName(githubRepo.getOwnerName());
        detection.setRepoName(githubRepo.getName());
        detection.setFullName(githubRepo.getFullName());
        detection.setCloneUrl(githubRepo.getCloneUrl());
        detection.setIsPrivate(Boolean.TRUE.equals(githubRepo.getIsPrivate()));
        detection.setDefaultBranch(defaultBranch);
        detection.setSelectedBranch(targetBranch);
        detection.setBranches(branches);
        detection.setBranchesLive(branchesLive);
        detection.setBranchStatus(branchStatus);
        detection.setAnalysisState(analysisState);
        detection.setBranchValidationMessage(branchValidationMessage);
        detection.setRepositoryDescription(githubRepo.getDescription());
        detection.setPrimaryLanguage(githubRepo.getLanguage());
        detection.setTreeTruncated(treeTruncated);
        if (!targetBranch.isBlank()) {
            Optional<GithubApiClient.CommitSummary> commitOpt = githubApiClient.getLatestCommit(
                    accessToken, githubRepo.getOwnerName(), githubRepo.getName(), targetBranch);
            if (commitOpt != null && commitOpt.isPresent()) {
                detection.setLatestCommitSha(commitOpt.get().sha());
                detection.setLatestCommitMessage(commitOpt.get().message());
            }
        }
        detection.setGithubTokenExpired(tokenExpired);
        detection.setLiveInspectionSucceeded(true);
        if (warning != null) {
            detection.setDetectionWarning(warning);
        }

        populateDetectedOrGeneratedConfigs(accessToken, githubRepo, targetBranch, repoPaths, detection);
        return detection;
    }

    private void populateDetectedOrGeneratedConfigs(String accessToken,
                                                    GithubRepoDto githubRepo,
                                                    String targetBranch,
                                                    List<String> repoPaths,
                                                    ProjectDetectionResponse detection) {
        List<DetectedConfigFileDto> jenkinsfiles = new ArrayList<>();
        List<DetectedConfigFileDto> dockerfiles = new ArrayList<>();
        List<DetectedConfigFileDto> composeFiles = new ArrayList<>();

        for (String path : repoPaths) {
            if (path == null) continue;
            String base = path.contains("/") ? path.substring(path.lastIndexOf('/') + 1) : path;
            String serviceName = path.contains("/") ? path.substring(0, path.lastIndexOf('/')) : "root";
            if (serviceName.contains("/")) {
                serviceName = serviceName.substring(serviceName.lastIndexOf('/') + 1);
            }

            if (isJenkinsfileName(base) && jenkinsfiles.size() < 5) {
                String content = githubApiClient.getRepositoryFileContent(accessToken, githubRepo.getOwnerName(), githubRepo.getName(), path, targetBranch).orElse("");
                jenkinsfiles.add(DetectedConfigFileDto.builder()
                        .filename(base).path(path).fileType("JENKINSFILE")
                        .serviceName(serviceName).source("DETECTED").content(content)
                        .build());
            } else if (isDockerfileName(base) && dockerfiles.size() < 8) {
                String content = githubApiClient.getRepositoryFileContent(accessToken, githubRepo.getOwnerName(), githubRepo.getName(), path, targetBranch).orElse("");
                String ctx = path.contains("/") ? path.substring(0, path.lastIndexOf('/')) : ".";
                dockerfiles.add(DetectedConfigFileDto.builder()
                        .filename(base).path(path).fileType("DOCKERFILE")
                        .serviceName(serviceName).source("DETECTED").content(content)
                        .buildContext(ctx)
                        .compatibilityNote("Detected Dockerfile in '" + ctx + "'")
                        .build());
            } else if (isComposeFileName(base) && composeFiles.size() < 5) {
                String content = githubApiClient.getRepositoryFileContent(accessToken, githubRepo.getOwnerName(), githubRepo.getName(), path, targetBranch).orElse("");
                DetectedConfigFileDto composeDto = DetectedConfigFileDto.builder()
                        .filename(base).path(path).fileType("DOCKER_COMPOSE")
                        .serviceName(serviceName).source("DETECTED").content(content)
                        .build();
                enrichComposeDetails(composeDto, detection.getServices());
                composeFiles.add(composeDto);
            }
        }

        if (dockerfiles.isEmpty()) {
            dockerfiles.add(configGeneratorService.generateDockerfile(detection));
        }

        if (detection.getExecutionEnvironment() == null || detection.getExecutionEnvironment().isBlank()) {
            JenkinsNodeInfo nodeInfo = jenkinsApiClient != null ? jenkinsApiClient.detectExecutionEnvironment() : null;
            if (nodeInfo != null && nodeInfo.getEnvironment() != null) {
                detection.setExecutionEnvironment(nodeInfo.getEnvironment().name());
                detection.setJenkinsNodeName(nodeInfo.getNodeName());
                detection.setJenkinsOsDescription(nodeInfo.getOsDescription());
                detection.setExecutionEnvironmentNote(nodeInfo.getDiagnosticMessage());
            } else {
                detection.setExecutionEnvironment(JenkinsExecutionEnvironment.UNKNOWN.name());
                detection.setExecutionEnvironmentNote("Jenkins execution environment could not be determined automatically.");
            }
        }
        if (detection.getWindowsShell() == null || detection.getWindowsShell().isBlank()) {
            detection.setWindowsShell("BAT");
        }

        if (jenkinsfiles.isEmpty()) {
            jenkinsfiles.add(configGeneratorService.generateJenkinsfile(detection, dockerfiles));
        }
        if (composeFiles.isEmpty()) {
            composeFiles.add(configGeneratorService.generateCompose(detection, dockerfiles));
        }

        ConfigRelationshipReport report = configValidationService.analyzeRelationships(repoPaths, jenkinsfiles, dockerfiles, composeFiles);
        detection.setJenkinsfiles(jenkinsfiles);
        detection.setDockerfiles(dockerfiles);
        detection.setComposeFiles(composeFiles);
        detection.setRelationshipReport(report);
    }

    @SuppressWarnings("unchecked")
    private void enrichComposeDetails(DetectedConfigFileDto composeDto, List<ServiceAnalysisDto> services) {
        if (composeDto.getContent() == null || composeDto.getContent().isBlank()) return;
        try {
            Object loaded = new org.yaml.snakeyaml.Yaml().load(composeDto.getContent());
            if (!(loaded instanceof java.util.Map<?, ?> root) || !(root.get("services") instanceof java.util.Map<?, ?> svcMap)) {
                return;
            }
            List<String> names = new ArrayList<>();
            List<DetectedConfigFileDto.ComposeServiceDetail> details = new ArrayList<>();
            for (java.util.Map.Entry<?, ?> entry : svcMap.entrySet()) {
                String svcName = String.valueOf(entry.getKey());
                names.add(svcName);
                if (entry.getValue() instanceof java.util.Map<?, ?> cfg) {
                    String image = cfg.get("image") != null ? String.valueOf(cfg.get("image")) : null;
                    String buildCtx = null;
                    String dockerfile = null;
                    Object buildObj = cfg.get("build");
                    if (buildObj instanceof String s) {
                        buildCtx = s;
                    } else if (buildObj instanceof java.util.Map<?, ?> bm) {
                        buildCtx = bm.get("context") != null ? String.valueOf(bm.get("context")) : null;
                        dockerfile = bm.get("dockerfile") != null ? String.valueOf(bm.get("dockerfile")) : null;
                    }
                    List<String> ports = toStringList(cfg.get("ports"));
                    List<String> networks = toStringList(cfg.get("networks"));
                    List<String> volumes = toStringList(cfg.get("volumes"));
                    List<String> dependsOn = toStringList(cfg.get("depends_on"));
                    List<String> envKeys = new ArrayList<>();
                    Object envObj = cfg.get("environment");
                    if (envObj instanceof java.util.Map<?, ?> em) {
                        em.keySet().forEach(k -> envKeys.add(String.valueOf(k)));
                    } else if (envObj instanceof List<?> el) {
                        for (Object item : el) {
                            String s = String.valueOf(item);
                            envKeys.add(s.contains("=") ? s.substring(0, s.indexOf('=')) : s);
                        }
                    }
                    details.add(DetectedConfigFileDto.ComposeServiceDetail.builder()
                            .name(svcName).image(image).buildContext(buildCtx).dockerfile(dockerfile)
                            .ports(ports).networks(networks).volumes(volumes)
                            .environmentKeys(envKeys).dependsOn(dependsOn)
                            .build());

                    if (services != null) {
                        for (ServiceAnalysisDto sa : services) {
                            if (sa.getComposeServiceName() == null && (svcName.equalsIgnoreCase(sa.getServiceName())
                                    || (buildCtx != null && buildCtx.contains(sa.getServiceName())))) {
                                sa.setComposeServiceName(svcName);
                            }
                        }
                    }
                }
            }
            composeDto.setParsedServices(names);
            composeDto.setParsedServiceDetails(details);
        } catch (Exception ex) {
            log.debug("Could not parse Compose YAML for {}: {}", composeDto.getPath(), ex.getMessage());
        }
    }

    private static List<String> toStringList(Object obj) {
        if (obj instanceof List<?> list) {
            return list.stream().map(String::valueOf).toList();
        }
        if (obj instanceof java.util.Map<?, ?> map) {
            return map.keySet().stream().map(String::valueOf).toList();
        }
        return Collections.emptyList();
    }

    private static boolean isJenkinsfileName(String name) {
        return "Jenkinsfile".equals(name) || "Jenkinsfile.groovy".equals(name) || name.startsWith("Jenkinsfile.");
    }

    private static boolean isDockerfileName(String name) {
        return "Dockerfile".equals(name) || name.startsWith("Dockerfile.") || name.endsWith(".Dockerfile");
    }

    private static boolean isComposeFileName(String name) {
        return "compose.yaml".equals(name) || "compose.yml".equals(name)
                || "docker-compose.yaml".equals(name) || "docker-compose.yml".equals(name);
    }

    private String resolveRepositoryAccessToken(Long trustedUserId, Long installationId, Long githubRepoId) {
        // 1. If a specific GitHub App installation ID is explicitly provided, use it
        if (installationId != null) {
            if (!githubAppService.isConfigured()) {
                throw new ResourceNotFoundException("GitHub App authentication is not configured on this server");
            }
            githubAppService.verifyUserInstallationAccess(trustedUserId, installationId);
            return githubAppService.getInstallationAccessToken(installationId);
        }

        // 2. OAuth-First Resolution: Check whether the user has a valid, connected OAuth account
        boolean hasOAuth = githubAccountService != null && githubAccountService.hasConnectedAccount(trustedUserId);
        boolean oauthTokenInvalidOrExpired = false;
        if (hasOAuth) {
            try {
                String oauthToken = githubAccountService.getDecryptedAccessToken(trustedUserId);
                if (oauthToken != null && !oauthToken.isBlank()) {
                    boolean hasAccess = (githubRepoId == null) || githubApiClient.hasRepositoryAccess(oauthToken, githubRepoId);
                    if (hasAccess) {
                        log.info("OAuth-First: Successfully resolved OAuth token for user ID [{}] (repo ID: {})", trustedUserId, githubRepoId);
                        return oauthToken;
                    }
                    try {
                        githubApiClient.getRepositoryById(oauthToken, githubRepoId);
                    } catch (org.springframework.security.authentication.BadCredentialsException bce) {
                        oauthTokenInvalidOrExpired = true;
                        log.warn("GitHub OAuth token for user ID [{}] is invalid or expired (401 Unauthorized)", trustedUserId);
                    } catch (Exception ignored) {
                        // Not a 401 token expiry
                    }
                    if (!oauthTokenInvalidOrExpired) {
                        log.warn("OAuth token for user ID [{}] lacks sufficient permissions for repository ID [{}]. Attempting fallback.", trustedUserId, githubRepoId);
                    }
                }
            } catch (Exception e) {
                log.warn("Failed retrieving or decrypting OAuth access token for user ID [{}]: {}", trustedUserId, e.getMessage());
            }
        }

        // 3. Fallback: Check whether GitHub App authentication is configured and has access
        if (githubAppService != null && githubAppService.isConfigured()) {
            List<GithubAppInstallationDto> installations = githubAppService.getUserInstallations(trustedUserId);
            if (!installations.isEmpty()) {
                if (githubRepoId != null) {
                    for (GithubAppInstallationDto inst : installations) {
                        try {
                            String token = githubAppService.getInstallationAccessToken(inst.getId());
                            if (githubApiClient.hasRepositoryAccess(token, githubRepoId)) {
                                log.info("App-Fallback: Resolved installation token [{}] for user ID [{}] (repo ID: {})", inst.getId(), trustedUserId, githubRepoId);
                                return token;
                            }
                        } catch (Exception e) {
                            log.warn("Error checking installation ID [{}] for repo ID [{}]: {}", inst.getId(), githubRepoId, e.getMessage());
                        }
                    }
                    throw new ResourceNotFoundException("No authorized GitHub App installation found with access to repository ID: " + githubRepoId + ". Please ensure the repository is added to your GitHub App installation.");
                } else {
                    return githubAppService.getInstallationAccessToken(installations.get(0).getId());
                }
            }
        }

        // 4. Actionable error when neither method is available or sufficient
        if (oauthTokenInvalidOrExpired) {
            throw new org.springframework.security.authentication.BadCredentialsException("GitHub OAuth token is invalid or expired. Please reconnect your GitHub account.");
        }
        if (hasOAuth) {
            throw new ResourceNotFoundException("Connected GitHub account does not have access to repository ID: " + githubRepoId + ". Please verify repository permissions on GitHub.");
        }

        throw new ResourceNotFoundException("No authorized GitHub App installation found. Please connect your GitHub account or install the GitHub App.");
    }

    private void markRepositoryInactive(Repository repo, String reason) {
        log.warn("Marking repository [{}] (id: {}) inactive: {}", repo.getFullName(), repo.getId(), reason);
        repo.setIsActive(false);
        repositoryRepository.save(repo);
    }
}

