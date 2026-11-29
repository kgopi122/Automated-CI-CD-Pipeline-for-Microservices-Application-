package com.platform.cicd.pipeline;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.github.GithubRepositoryService;
import com.platform.cicd.jenkins.JenkinsService;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.repository.RepositoryRepository;
import com.platform.cicd.security.EncryptionService;
import com.platform.cicd.user.User;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@Service
@Slf4j
public class PipelineService {

    private final PipelineRepository pipelineRepository;
    private final RepositoryRepository repositoryRepository;
    private final CiCdConfigGeneratorService configGeneratorService = new CiCdConfigGeneratorService();
    private final CiCdConfigValidationService configValidationService = new CiCdConfigValidationService();

    @Autowired(required = false)
    private GithubRepositoryService githubRepositoryService;

    @Autowired(required = false)
    private EncryptionService encryptionService;

    @Autowired(required = false)
    private ObjectMapper objectMapper;

    @Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private JenkinsService jenkinsService;

    public void setJenkinsService(JenkinsService jenkinsService) {
        this.jenkinsService = jenkinsService;
    }

    @Autowired
    public PipelineService(PipelineRepository pipelineRepository,
                           RepositoryRepository repositoryRepository) {
        this.pipelineRepository = pipelineRepository;
        this.repositoryRepository = repositoryRepository;
    }

    @Transactional
    public Pipeline createPipeline(Long trustedUserId, Long repositoryId, String name, PipelineTriggerType triggerType) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Pipeline name cannot be empty");
        }
        if (triggerType == null) {
            throw new IllegalArgumentException("Pipeline trigger type is required");
        }

        Repository repository = repositoryRepository.findByIdAndUserId(repositoryId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Repository not found with id: " + repositoryId));

        User user = repository.getUser();

        Pipeline pipeline = Pipeline.builder()
                .repository(repository)
                .user(user)
                .name(name.trim())
                .triggerType(triggerType)
                .status(PipelineStatus.IDLE)
                .build();

        return pipelineRepository.save(pipeline);
    }

    /**
     * Creates a configured CI/CD pipeline, internally registering/linking the GitHub repository
     * if {@code githubRepoId} is provided and not yet registered in the platform.
     */
    @Transactional
    public Pipeline createConfiguredPipeline(Long trustedUserId, CreatePipelineRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("Pipeline creation request cannot be null");
        }
        if (request.getName() == null || request.getName().isBlank()) {
            throw new IllegalArgumentException("Pipeline name cannot be empty");
        }
        if (request.getTriggerType() == null) {
            throw new IllegalArgumentException("Pipeline trigger type is required");
        }

        // Validate all commands and paths before persistence
        ProjectDetectionService.validateCommand("Install command", request.getInstallCommand());
        ProjectDetectionService.validateCommand("Build command", request.getBuildCommand());
        ProjectDetectionService.validateCommand("Test command", request.getTestCommand());
        ProjectDetectionService.validateDockerfilePath(request.getDockerfilePath());
        ProjectDetectionService.validateDockerImage(request.getDockerImageName(), request.getDockerImageTag());

        Repository repository;
        if (request.getRepositoryId() != null) {
            repository = repositoryRepository.findByIdAndUserId(request.getRepositoryId(), trustedUserId)
                    .orElseThrow(() -> new ResourceNotFoundException("Repository not found with id: " + request.getRepositoryId()));
        } else if (request.getGithubRepoId() != null) {
            if (githubRepositoryService == null) {
                throw new IllegalStateException("GitHub repository service is unavailable for internal registration");
            }
            repository = githubRepositoryService.ensureRepositoryLinked(
                    trustedUserId,
                    request.getGithubRepoId(),
                    request.getInstallationId()
            );
        } else {
            throw new IllegalArgumentException("Either repositoryId or githubRepoId is required");
        }

        String branch = (request.getBranch() != null && !request.getBranch().isBlank())
                ? request.getBranch().trim()
                : (repository.getDefaultBranch() != null ? repository.getDefaultBranch() : "main");

        String dockerfilePath = (request.getDockerfilePath() != null && !request.getDockerfilePath().isBlank())
                ? request.getDockerfilePath().trim()
                : "Dockerfile";

        String imageName = (request.getDockerImageName() != null && !request.getDockerImageName().isBlank())
                ? request.getDockerImageName().trim().toLowerCase()
                : ProjectDetectionService.sanitizeDockerImageName(repository.getFullName());

        String imageTag = (request.getDockerImageTag() != null && !request.getDockerImageTag().isBlank())
                ? request.getDockerImageTag().trim()
                : "latest";

        String encryptedEnv = encryptEnvVariables(request.getEnvVariables());

        // Validate user-edited/generated scripts before persistence
        if (request.getJenkinsfileContent() != null && !request.getJenkinsfileContent().isBlank()) {
            ConfigValidationResult jfRes = configValidationService.validate("JENKINSFILE", request.getJenkinsfileContent());
            if (!jfRes.isValid()) {
                throw new IllegalArgumentException("Invalid Jenkinsfile: " + jfRes.getErrors().get(0).getMessage());
            }
        }
        if (request.getDockerfileContent() != null && !request.getDockerfileContent().isBlank()
                && !"NOT_REQUIRED".equalsIgnoreCase(request.getDockerfileSource())) {
            ConfigValidationResult dfRes = configValidationService.validate("DOCKERFILE", request.getDockerfileContent());
            if (!dfRes.isValid()) {
                throw new IllegalArgumentException("Invalid Dockerfile: " + dfRes.getErrors().get(0).getMessage());
            }
        }
        if (request.getComposeContent() != null && !request.getComposeContent().isBlank()
                && !"NOT_REQUIRED".equalsIgnoreCase(request.getComposeSource())) {
            ConfigValidationResult cpRes = configValidationService.validate("DOCKER_COMPOSE", request.getComposeContent());
            if (!cpRes.isValid()) {
                throw new IllegalArgumentException("Invalid Docker Compose YAML: " + cpRes.getErrors().get(0).getMessage());
            }
        }

        Pipeline pipeline = Pipeline.builder()
                .repository(repository)
                .user(repository.getUser())
                .name(request.getName().trim())
                .branch(branch)
                .detectedTechnology(request.getDetectedTechnology() != null ? request.getDetectedTechnology().trim() : null)
                .installCommand(trimToNull(request.getInstallCommand()))
                .buildCommand(trimToNull(request.getBuildCommand()))
                .testCommand(trimToNull(request.getTestCommand()))
                .dockerfilePath(dockerfilePath)
                .dockerImageName(imageName)
                .dockerImageTag(imageTag)
                .envVariablesEncrypted(encryptedEnv)
                .autoDeployEnabled(Boolean.TRUE.equals(request.getAutoDeployEnabled()))
                .requireApproval(request.getRequireApproval() == null || Boolean.TRUE.equals(request.getRequireApproval()))
                .jenkinsfilePath(trimToNull(request.getJenkinsfilePath()))
                .jenkinsfileSource(trimToNull(request.getJenkinsfileSource()))
                .jenkinsfileContent(request.getJenkinsfileContent())
                .dockerfileSource(trimToNull(request.getDockerfileSource()))
                .dockerfileContent(request.getDockerfileContent())
                .dockerBuildContext(trimToNull(request.getDockerBuildContext()))
                .composePath(trimToNull(request.getComposePath()))
                .composeSource(trimToNull(request.getComposeSource()))
                .composeContent(request.getComposeContent())
                .triggerType(request.getTriggerType())
                .status(PipelineStatus.IDLE)
                .build();

        Pipeline saved = pipelineRepository.save(pipeline);
        log.info("Created CI/CD pipeline [{}] (id={}) for repository [{}] branch [{}] (tech={})",
                saved.getName(), saved.getId(), repository.getFullName(), saved.getBranch(), saved.getDetectedTechnology());

        if (jenkinsService != null) {
            Runnable provisionTask = () -> {
                try {
                    if (jenkinsService.isConnected()) {
                        jenkinsService.provisionPipelineJob(trustedUserId, saved);
                    } else {
                        log.warn("Jenkins controller is unavailable during pipeline creation for [{}]; job will be provisioned on first build trigger.", saved.getName());
                    }
                } catch (Exception ex) {
                    log.warn("Deferred Jenkins job provisioning for pipeline [{}]: {}", saved.getName(), ex.getMessage());
                }
            };
            if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
                org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                        new org.springframework.transaction.support.TransactionSynchronization() {
                            @Override
                            public void afterCommit() {
                                provisionTask.run();
                            }
                        }
                );
            } else {
                provisionTask.run();
            }
        }
        return saved;
    }

    @Transactional(readOnly = true)
    public Pipeline getPipeline(Long trustedUserId, Long pipelineId) {
        return pipelineRepository.findByIdAndUserId(pipelineId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Pipeline not found with id: " + pipelineId));
    }

    @Transactional(readOnly = true)
    public List<Pipeline> getPipelinesByRepository(Long trustedUserId, Long repositoryId) {
        if (!repositoryRepository.existsById(repositoryId)) {
            throw new ResourceNotFoundException("Repository not found with id: " + repositoryId);
        }
        return pipelineRepository.findByRepositoryIdAndUserId(repositoryId, trustedUserId);
    }

    @Transactional(readOnly = true)
    public List<Pipeline> getUserPipelines(Long trustedUserId) {
        return pipelineRepository.findByUserId(trustedUserId);
    }

    @Transactional
    public Pipeline updatePipeline(Long trustedUserId, Long pipelineId, String name, PipelineTriggerType triggerType) {
        Pipeline pipeline = getPipeline(trustedUserId, pipelineId);

        if (name != null && !name.isBlank()) {
            pipeline.setName(name.trim());
        }
        if (triggerType != null) {
            pipeline.setTriggerType(triggerType);
        }

        return pipelineRepository.save(pipeline);
    }

    @Transactional
    public Pipeline updatePipelineStatus(Long trustedUserId, Long pipelineId, PipelineStatus status) {
        Pipeline pipeline = getPipeline(trustedUserId, pipelineId);
        pipeline.setStatus(status);
        if (status == PipelineStatus.RUNNING) {
            pipeline.setLastRunAt(Instant.now());
        }
        return pipelineRepository.save(pipeline);
    }

    @Transactional
    public void deletePipeline(Long trustedUserId, Long pipelineId) {
        Pipeline pipeline = getPipeline(trustedUserId, pipelineId);
        pipelineRepository.delete(pipeline);
    }

    public ConfigValidationResult validateConfig(String fileType, String content) {
        return configValidationService.validate(fileType, content);
    }

    public ConfigValidationResult validateConfig(String fileType, String content, String executionEnvironment) {
        return configValidationService.validate(fileType, content, executionEnvironment);
    }

    public DetectedConfigFileDto generateConfig(String fileType,
                                                ProjectDetectionResponse detection,
                                                List<DetectedConfigFileDto> dockerfiles) {
        String type = fileType != null ? fileType.trim().toUpperCase() : "JENKINSFILE";
        return switch (type) {
            case "DOCKERFILE" -> configGeneratorService.generateDockerfile(detection);
            case "DOCKER_COMPOSE" -> configGeneratorService.generateCompose(detection, dockerfiles);
            default -> configGeneratorService.generateJenkinsfile(detection, dockerfiles);
        };
    }

    private String encryptEnvVariables(Map<String, String> envVariables) {
        if (envVariables == null || envVariables.isEmpty() || encryptionService == null) {
            return null;
        }
        try {
            ObjectMapper mapper = this.objectMapper != null ? this.objectMapper : new ObjectMapper();
            String json = mapper.writeValueAsString(envVariables);
            return encryptionService.encrypt(json);
        } catch (Exception e) {
            throw new IllegalArgumentException("Failed to encrypt pipeline environment variables: " + e.getMessage(), e);
        }
    }

    private String trimToNull(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
