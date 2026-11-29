package com.platform.cicd.deployment;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStage;
import com.platform.cicd.build.BuildStageRepository;
import com.platform.cicd.build.BuildStageStatus;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.build.log.BuildLogChunk;
import com.platform.cicd.build.log.BuildLogCollector;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.docker.DockerContainerConfig;
import com.platform.cicd.docker.DockerContainerInspectResult;
import com.platform.cicd.docker.DockerImageInspectResult;
import com.platform.cicd.docker.DockerImageTransferService;
import com.platform.cicd.docker.DockerProperties;
import com.platform.cicd.docker.DockerService;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.repository.RepositoryRepository;
import com.platform.cicd.security.EncryptionService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;

@Service
@Slf4j
public class DeploymentService {

    private static final Pattern CONTAINER_NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9_.-]{1,63}$");
    private static final Pattern ENV_KEY_PATTERN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");
    private static final Set<DeploymentStatus> ACTIVE_PORT_STATUSES = EnumSet.of(
            DeploymentStatus.PENDING,
            DeploymentStatus.VALIDATING,
            DeploymentStatus.IMAGE_PREPARATION,
            DeploymentStatus.DEPLOYING,
            DeploymentStatus.STARTING,
            DeploymentStatus.HEALTH_CHECKING,
            DeploymentStatus.RUNNING,
            DeploymentStatus.RESTARTING
    );

    private final DeploymentRepository deploymentRepository;
    private final BuildRepository buildRepository;
    private final RepositoryRepository repositoryRepository;
    private final DockerService dockerService;
    private final DeploymentPortDetectorService portDetectorService;
    private final DeploymentHealthCheckService healthCheckService;
    private final DeploymentEventStreamService eventStreamService;
    private final EncryptionService encryptionService;
    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private DockerImageTransferService imageTransferService;

    @Autowired(required = false)
    private BuildStageRepository buildStageRepository;

    @Autowired(required = false)
    private BuildLogCollector buildLogCollector;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private DockerProperties dockerProperties;

    @Autowired(required = false)
    private DeploymentNetworkResolverService networkResolverService;

    private final ConcurrentHashMap<String, Object> deploymentLocks = new ConcurrentHashMap<>();

    private static final Set<DeploymentStatus> IN_FLIGHT_STATUSES = EnumSet.of(
            DeploymentStatus.PENDING,
            DeploymentStatus.VALIDATING,
            DeploymentStatus.IMAGE_PREPARATION,
            DeploymentStatus.DEPLOYING,
            DeploymentStatus.STARTING,
            DeploymentStatus.HEALTH_CHECKING,
            DeploymentStatus.RESTARTING
    );

    @Autowired
    public DeploymentService(DeploymentRepository deploymentRepository,
                             BuildRepository buildRepository,
                             RepositoryRepository repositoryRepository,
                             DockerService dockerService,
                             DeploymentPortDetectorService portDetectorService,
                             DeploymentHealthCheckService healthCheckService,
                             DeploymentEventStreamService eventStreamService,
                             EncryptionService encryptionService,
                             ObjectMapper objectMapper) {
        this.deploymentRepository = deploymentRepository;
        this.buildRepository = buildRepository;
        this.repositoryRepository = repositoryRepository;
        this.dockerService = dockerService;
        this.portDetectorService = portDetectorService;
        this.healthCheckService = healthCheckService;
        this.eventStreamService = eventStreamService;
        this.encryptionService = encryptionService;
        this.objectMapper = objectMapper;
    }

    public DeploymentService(DeploymentRepository deploymentRepository,
                             BuildRepository buildRepository,
                             RepositoryRepository repositoryRepository) {
        this(deploymentRepository, buildRepository, repositoryRepository,
                null, null, null, new DeploymentEventStreamService(), null, new ObjectMapper());
    }

    @Transactional(readOnly = true)
    public DeploymentPreflightResponse preflightDeployment(Long trustedUserId, Long buildId) {
        Build build = buildRepository.findByIdAndUserId(buildId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Build not found with id: " + buildId));

        Pipeline pipeline = build.getPipeline();
        Repository repository = build.getRepository();
        boolean dockerConnected = dockerService.isConnected();

        boolean dockerBuildStageSucceeded = isDockerBuildStageSucceeded(build);
        List<String> candidateImages = dockerBuildStageSucceeded
                ? BuildDockerImageExtractor.extractCandidateImageRefs(build, readBuildLogText(build))
                : List.of();
        boolean dindConfigured = imageTransferService != null && imageTransferService.isJenkinsDindConfigured();

        List<DeploymentPreflightResponse.AvailableImageOption> availableImages = new ArrayList<>();
        String resolvedImage = candidateImages.isEmpty() ? null : candidateImages.get(0);
        boolean imageExistsLocal = false;
        boolean imageExistsDind = false;
        DockerImageInspectResult imageInspect = null;

        if (dockerConnected && !candidateImages.isEmpty()) {
            DeploymentPreflightResponse.AvailableImageOption selectedOption = null;
            DockerImageInspectResult selectedInspect = null;

            for (String candidate : candidateImages) {
                try {
                    boolean localFound = dockerService.imageExists(candidate);
                    boolean dindFound = !localFound && imageTransferService != null && imageTransferService.imageExistsInJenkinsDind(candidate);
                    DockerImageInspectResult inspect = localFound
                            ? dockerService.inspectImage(candidate)
                            : (dindFound ? imageTransferService.inspectImageInJenkinsDind(candidate) : null);

                    String optDigest = extractDigest(inspect);
                    int optPort = portDetectorService.detectContainerPort(pipeline, inspect);
                    String optState = localFound ? "IMAGE_AVAILABLE_LOCAL"
                            : (dindFound ? "IMAGE_IN_JENDIND_ONLY" : "IMAGE_NOT_BUILT");

                    DeploymentPreflightResponse.AvailableImageOption opt = DeploymentPreflightResponse.AvailableImageOption.builder()
                            .imageTag(candidate)
                            .imageId(inspect != null ? inspect.getId() : null)
                            .imageDigest(optDigest)
                            .imageSizeBytes(inspect != null ? inspect.getSize() : null)
                            .availabilityState(optState)
                            .transferRequired(dindFound)
                            .detectedContainerPort(optPort)
                            .build();
                    availableImages.add(opt);

                    if (selectedOption == null && (localFound || dindFound)) {
                        selectedOption = opt;
                        selectedInspect = inspect;
                    } else if (localFound && selectedOption != null && !"IMAGE_AVAILABLE_LOCAL".equals(selectedOption.getAvailabilityState())) {
                        selectedOption = opt;
                        selectedInspect = inspect;
                    }
                } catch (Exception e) {
                    log.warn("Docker image inspection failed during preflight for candidate {}: {}", candidate, e.getMessage());
                }
            }

            if (selectedOption != null) {
                resolvedImage = selectedOption.getImageTag();
                imageExistsLocal = "IMAGE_AVAILABLE_LOCAL".equals(selectedOption.getAvailabilityState());
                imageExistsDind = "IMAGE_IN_JENDIND_ONLY".equals(selectedOption.getAvailabilityState());
                imageInspect = selectedInspect;
            }
        }

        int detectedContainerPort = portDetectorService.detectContainerPort(pipeline, imageInspect);
        int suggestedHostPort = portDetectorService.suggestAvailableHostPort(detectedContainerPort);
        boolean hostPortAvailable = dockerService.isHostPortAvailable(suggestedHostPort);

        String baseName = sanitizeContainerName(
                (pipeline != null ? pipeline.getName() : (repository != null ? repository.getFullName() : "app")) + "-b" + build.getBuildNumber()
        );

        List<String> envKeys = new ArrayList<>();
        if (pipeline != null && pipeline.getEnvVariablesEncrypted() != null && !pipeline.getEnvVariablesEncrypted().isBlank()) {
            envKeys.addAll(decryptEnvMap(pipeline.getEnvVariablesEncrypted()).keySet());
        }

        boolean eligible = true;
        boolean transferRequired = false;
        String availabilityState;
        String reason = null;

        if (build.getStatus() != BuildStatus.SUCCESS) {
            eligible = false;
            availabilityState = "IMAGE_NOT_BUILT";
            reason = "Build status is " + build.getStatus() + ". Only SUCCESS builds can be deployed.";
        } else if (!dockerBuildStageSucceeded || resolvedImage == null || resolvedImage.isBlank()) {
            eligible = false;
            availabilityState = "IMAGE_NOT_BUILT";
            reason = "Docker Build stage did not complete or produce an image for this build.";
        } else if (!dockerConnected) {
            eligible = false;
            availabilityState = "DOCKER_UNAVAILABLE";
            reason = "Local Docker daemon is not reachable.";
        } else if (imageExistsLocal) {
            availabilityState = "IMAGE_AVAILABLE_LOCAL";
        } else if (imageExistsDind) {
            availabilityState = "IMAGE_IN_JENDIND_ONLY";
            transferRequired = true;
            eligible = true;
            reason = "Docker image '" + resolvedImage + "' exists in Jenkins DinD and must be transferred to local Docker before startup.";
        } else {
            eligible = false;
            availabilityState = "IMAGE_NOT_BUILT";
            reason = "Docker image '" + resolvedImage + "' does not exist in local Docker"
                    + (dindConfigured ? " or Jenkins DinD" : "")
                    + ". Run the Docker Build stage first.";
        }

        String digest = null;
        if (imageInspect != null) {
            if (imageInspect.getRepoDigests() != null && !imageInspect.getRepoDigests().isEmpty()) {
                digest = imageInspect.getRepoDigests().get(0);
            } else {
                digest = imageInspect.getId();
            }
        }

        DeploymentNetworkResolverService.NetworkResolution netResolution =
                (networkResolverService != null && resolvedImage != null)
                        ? networkResolverService.resolve(pipeline, resolvedImage)
                        : null;

        return DeploymentPreflightResponse.builder()
                .buildId(build.getId())
                .buildNumber(build.getBuildNumber())
                .pipelineId(pipeline != null ? pipeline.getId() : null)
                .pipelineName(pipeline != null ? pipeline.getName() : null)
                .repositoryId(repository != null ? repository.getId() : null)
                .repositoryFullName(repository != null ? repository.getFullName() : null)
                .branch(build.getBranch())
                .buildStatus(build.getStatus() != null ? build.getStatus().name() : null)
                .buildCompletedAt(build.getCompletedAt())
                .dockerConnected(dockerConnected)
                .imageTag(resolvedImage)
                .imageExists(imageExistsLocal)
                .imageAvailabilityState(availabilityState)
                .transferRequired(transferRequired)
                .jenkinsDindConfigured(dindConfigured)
                .dockerBuildStageSucceeded(dockerBuildStageSucceeded)
                .imageId(imageInspect != null ? imageInspect.getId() : null)
                .imageDigest(digest)
                .imageSizeBytes(imageInspect != null ? imageInspect.getSize() : null)
                .detectedContainerPort(detectedContainerPort)
                .suggestedHostPort(suggestedHostPort)
                .hostPortAvailable(hostPortAvailable)
                .suggestedContainerName(baseName)
                .composeDetected(pipeline != null && pipeline.getComposeContent() != null && !pipeline.getComposeContent().isBlank())
                .pipelineEnvKeys(envKeys)
                .eligibleForDeploy(eligible)
                .ineligibilityReason(reason)
                .architectureType(netResolution != null ? netResolution.getArchitectureType() : null)
                .targetNetwork(netResolution != null ? netResolution.getTargetNetwork() : null)
                .requiredUpstreamServices(netResolution != null ? netResolution.getRequiredUpstreamServices() : null)
                .missingUpstreamServices(netResolution != null ? netResolution.getMissingUpstreamServices() : null)
                .availableImages(availableImages)
                .build();
    }

    @Transactional(readOnly = true)
    public DockerImageTransferService.TransferResult transferBuildImage(Long trustedUserId, Long buildId) {
        return transferBuildImage(trustedUserId, buildId, null);
    }

    @Transactional(readOnly = true)
    public DockerImageTransferService.TransferResult transferBuildImage(Long trustedUserId, Long buildId, String requestedImageTag) {
        Build build = buildRepository.findByIdAndUserId(buildId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Build not found with id: " + buildId));
        if (build.getStatus() != BuildStatus.SUCCESS) {
            throw new IllegalStateException("Cannot transfer image: build status is " + build.getStatus());
        }
        String imageTag = (requestedImageTag != null && !requestedImageTag.isBlank())
                ? requestedImageTag.trim()
                : resolveBuildImageTag(build, build.getPipeline(), isDockerBuildStageSucceeded(build));
        if (imageTag == null || imageTag.isBlank()) {
            throw new IllegalStateException("No Docker image tag was produced by this build.");
        }
        if (dockerService.isConnected() && dockerService.imageExists(imageTag)) {
            DockerImageInspectResult inspect = dockerService.inspectImage(imageTag);
            return DockerImageTransferService.TransferResult.builder()
                    .transferred(false)
                    .imageRef(imageTag)
                    .destinationImageId(inspect != null ? inspect.getId() : null)
                    .digestMatched(true)
                    .message("Image '" + imageTag + "' is already available in local Docker daemon.")
                    .build();
        }
        if (imageTransferService == null || !imageTransferService.isJenkinsDindConfigured()) {
            throw new IllegalStateException("Docker image '" + imageTag + "' is not in local Docker and Jenkins DinD transfer is not configured.");
        }
        return imageTransferService.transferImageToLocal(imageTag);
    }

    @Transactional
    public Deployment triggerLocalDeployment(Long trustedUserId, CreateDeploymentRequest request) {
        if (request == null || request.getBuildId() == null) {
            throw new IllegalArgumentException("buildId is required");
        }

        Build build = buildRepository.findByIdAndUserId(request.getBuildId(), trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Build not found with id: " + request.getBuildId()));

        if (build.getStatus() != BuildStatus.SUCCESS) {
            throw new IllegalStateException("Cannot deploy build #" + build.getBuildNumber() + " because status is " + build.getStatus());
        }

        Pipeline pipeline = build.getPipeline();
        Repository repository = build.getRepository();
        boolean dockerStageOk = isDockerBuildStageSucceeded(build);
        String imageTag = (request.getImageTag() != null && !request.getImageTag().isBlank())
                ? request.getImageTag().trim()
                : resolveBuildImageTag(build, pipeline, dockerStageOk);
        if (!dockerStageOk || imageTag == null || imageTag.isBlank()) {
            throw new IllegalStateException("Cannot deploy: Docker Build stage did not produce an image for this build");
        }

        if (!dockerService.isConnected()) {
            throw new IllegalStateException("Local Docker daemon is not reachable");
        }
        DockerImageInspectResult imageInspect;
        if (dockerService.imageExists(imageTag)) {
            imageInspect = dockerService.inspectImage(imageTag);
        } else if (imageTransferService != null && imageTransferService.imageExistsInJenkinsDind(imageTag)) {
            imageInspect = imageTransferService.inspectImageInJenkinsDind(imageTag);
        } else {
            throw new IllegalStateException("Docker image '" + imageTag + "' does not exist in local Docker daemon");
        }
        int containerPort = request.getContainerPort() != null
                ? request.getContainerPort()
                : portDetectorService.detectContainerPort(pipeline, imageInspect);
        int hostPort = request.getHostPort() != null
                ? request.getHostPort()
                : portDetectorService.suggestAvailableHostPort(containerPort);

        String containerName = (request.getContainerName() != null && !request.getContainerName().isBlank())
                ? sanitizeContainerName(request.getContainerName())
                : sanitizeContainerName((pipeline != null ? pipeline.getName() : (repository != null ? repository.getFullName() : "app")) + "-b" + build.getBuildNumber());

        if (!CONTAINER_NAME_PATTERN.matcher(containerName).matches()) {
            throw new IllegalArgumentException("Invalid container name: " + containerName);
        }

        Object lock = deploymentLocks.computeIfAbsent(trustedUserId + ":" + containerName, k -> new Object());
        synchronized (lock) {
            Optional<Deployment> existingActive = deploymentRepository
                    .findFirstByUserIdAndBuildIdAndImageTagAndContainerNameAndStatusInOrderByCreatedAtDesc(
                            trustedUserId, build.getId(), imageTag, containerName, ACTIVE_PORT_STATUSES);

            if (existingActive.isPresent()) {
                Deployment active = existingActive.get();
                if (IN_FLIGHT_STATUSES.contains(active.getStatus())) {
                    // Idempotent return for simultaneous/repeated triggers while deployment is in progress
                    return active;
                }
                if (active.getStatus() == DeploymentStatus.RUNNING && !request.isReplaceExisting()) {
                    throw new ResourceConflictException(
                            "Deployment is already running for container '" + containerName + "' (id=" + active.getId() + ").");
                }
                if (active.getStatus() == DeploymentStatus.RUNNING && request.isReplaceExisting()) {
                    if (active.getContainerId() != null && dockerService.isConnected()) {
                        dockerService.removeContainer(active.getContainerId(), true);
                    }
                    active.setStatus(DeploymentStatus.STOPPED);
                    active.setStoppedAt(Instant.now());
                    deploymentRepository.save(active);
                }
            }

            if (portDetectorService.isReservedPlatformPort(hostPort)) {
                throw new IllegalArgumentException("Host port " + hostPort + " is reserved by the CI/CD platform");
            }
            if (!dockerService.isHostPortAvailable(hostPort)
                    || deploymentRepository.existsByAllocatedPortAndStatusIn(hostPort, ACTIVE_PORT_STATUSES)) {
                throw new ResourceConflictException("Host port " + hostPort + " is already in use");
            }

            String existingContainerId = dockerService.findContainerIdByName(containerName);
            if (existingContainerId != null) {
                if (request.isReplaceExisting()) {
                    dockerService.removeContainer(existingContainerId, true);
                } else {
                    throw new ResourceConflictException("Docker container '" + containerName + "' already exists. Enable replaceExisting or choose another name.");
                }
            }

            String envEncrypted = encryptEnvMap(request.getEnvVariables());
            String restartPolicy = normalizeRestartPolicy(request.getRestartPolicy());
            String healthCheckPath = normalizeHealthPath(request.getHealthCheckPath());
            String deploymentMode = (request.getDeploymentMode() != null && !request.getDeploymentMode().isBlank())
                    ? request.getDeploymentMode().trim().toUpperCase()
                    : "CONTAINER";
            String environmentName = (request.getEnvironmentName() != null && !request.getEnvironmentName().isBlank())
                    ? request.getEnvironmentName().trim()
                    : "local";

            String subdomain = sanitizeContainerName(containerName) + "-" + UUID.randomUUID().toString().substring(0, 6);
            String previewUrl = "http://" + resolveReachableDockerHost() + ":" + hostPort;

            Deployment deployment = Deployment.builder()
                    .build(build)
                    .user(build.getUser())
                    .repository(repository)
                    .pipelineId(pipeline != null ? pipeline.getId() : null)
                    .environmentName(environmentName)
                    .deploymentMode(deploymentMode)
                    .restartPolicy(restartPolicy)
                    .containerName(containerName)
                    .previewSubdomain(subdomain)
                    .previewUrl(previewUrl)
                    .allocatedPort(hostPort)
                    .containerPort(containerPort)
                    .status(DeploymentStatus.VALIDATING)
                    .healthStatus(DeploymentHealthStatus.UNKNOWN)
                    .healthCheckPath(healthCheckPath)
                    .approvalStatus(DeploymentApprovalStatus.APPROVED)
                    .approvedBy(trustedUserId)
                    .approvedAt(Instant.now())
                    .approvalComment("Triggered via Local Docker Deployment")
                    .envVariablesEncrypted(envEncrypted)
                    .imageTag(imageTag)
                    .dockerImageName(imageTag)
                    .imagePublished(true)
                    .build();

            Deployment saved = deploymentRepository.save(deployment);
            eventStreamService.appendLog(saved.getId(), "Deployment #" + saved.getId() + " queued for image " + imageTag);
            eventStreamService.publishStatus(DeploymentResponse.fromEntity(saved));

            Long deploymentId = saved.getId();
            dispatchAsyncDeployment(deploymentId, trustedUserId);
            return saved;
        }
    }

    @Transactional
    public DeploymentResponse triggerLocalDeploymentResponse(Long trustedUserId, CreateDeploymentRequest request) {
        Deployment saved = triggerLocalDeployment(trustedUserId, request);
        return DeploymentResponse.fromEntity(saved);
    }

    private void dispatchAsyncDeployment(Long deploymentId, Long trustedUserId) {
        Runnable task = () -> CompletableFuture.runAsync(() -> executeContainerDeployment(deploymentId, trustedUserId));
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    task.run();
                }
            });
        } else {
            task.run();
        }
    }

    private static class ExecutionSnapshot {
        Long deploymentId;
        Long buildId;
        String imageTag;
        String containerName;
        Integer hostPort;
        Integer containerPort;
        String restartPolicy;
        String healthCheckPath;
        String previewUrl;
        List<String> envList;
        String networkName;
        List<String> networkAliases;
    }

    protected void executeContainerDeployment(Long deploymentId, Long trustedUserId) {
        ExecutionSnapshot snap = executeInTx(true, () -> {
            Deployment deployment = deploymentRepository.findByIdAndUserId(deploymentId, trustedUserId).orElse(null);
            if (deployment == null) {
                return null;
            }
            ExecutionSnapshot s = new ExecutionSnapshot();
            s.deploymentId = deployment.getId();
            s.buildId = deployment.getBuild() != null ? deployment.getBuild().getId() : null;
            s.imageTag = deployment.getImageTag();
            s.containerName = deployment.getContainerName();
            s.hostPort = deployment.getAllocatedPort();
            s.containerPort = deployment.getContainerPort();
            s.restartPolicy = deployment.getRestartPolicy();
            s.healthCheckPath = deployment.getHealthCheckPath();
            s.previewUrl = deployment.getPreviewUrl();
            s.envList = buildMergedEnvList(deployment);
            Pipeline p = deployment.getBuild() != null ? deployment.getBuild().getPipeline() : null;
            if (networkResolverService != null) {
                DeploymentNetworkResolverService.NetworkResolution net = networkResolverService.resolve(p, s.imageTag);
                s.networkName = net.getTargetNetwork();
                s.networkAliases = net.getServiceAliases();
            }
            return s;
        });

        if (snap == null) {
            return;
        }

        boolean containerCreated = false;
        try {
            transitionStatusById(deploymentId, trustedUserId, DeploymentStatus.IMAGE_PREPARATION,
                    "Verifying local Docker image " + snap.imageTag);

            if (!dockerService.imageExists(snap.imageTag)) {
                if (imageTransferService != null && imageTransferService.imageExistsInJenkinsDind(snap.imageTag)) {
                    eventStreamService.appendLog(deploymentId, "Image not in local Docker; transferring '" + snap.imageTag + "' from Jenkins DinD...");
                    DockerImageTransferService.TransferResult transfer = imageTransferService.transferImageToLocal(snap.imageTag);
                    eventStreamService.appendLog(deploymentId, transfer.getMessage());
                } else {
                    throw new IllegalStateException("Docker image '" + snap.imageTag + "' not found on local daemon");
                }
            }

            transitionStatusById(deploymentId, trustedUserId, DeploymentStatus.DEPLOYING,
                    "Creating container '" + snap.containerName + "' (host " + snap.hostPort
                            + " -> container " + snap.containerPort + ")");

            Map<String, String> labels = new LinkedHashMap<>();
            labels.put("cicd.platform.deploymentId", String.valueOf(snap.deploymentId));
            if (snap.buildId != null) {
                labels.put("cicd.platform.buildId", String.valueOf(snap.buildId));
            }
            labels.put("cicd.platform.managed", "true");

            DockerContainerConfig config = DockerContainerConfig.builder()
                    .image(snap.imageTag)
                    .containerName(snap.containerName)
                    .hostPort(snap.hostPort)
                    .containerPort(snap.containerPort)
                    .restartPolicy(snap.restartPolicy)
                    .envList(snap.envList)
                    .labels(labels)
                    .networkName(snap.networkName)
                    .networkAliases(snap.networkAliases)
                    .build();

            if (snap.networkName != null && !snap.networkName.isBlank()) {
                eventStreamService.appendLog(deploymentId, "Attaching container to Docker network '" + snap.networkName + "'");
            }

            String containerId = dockerService.createAndStartContainer(config);
            containerCreated = true;

            DeploymentResponse startingDto = executeInTx(false, () -> {
                Deployment d = deploymentRepository.findByIdAndUserId(deploymentId, trustedUserId).orElse(null);
                if (d == null) return null;
                d.setContainerId(containerId);
                d.setStartedAt(Instant.now());
                d.setStatus(DeploymentStatus.STARTING);
                return DeploymentResponse.fromEntity(deploymentRepository.save(d));
            });
            eventStreamService.appendLog(deploymentId, "Container started with ID " + containerId.substring(0, Math.min(12, containerId.length())));
            if (startingDto != null) eventStreamService.publishStatus(startingDto);

            transitionStatusById(deploymentId, trustedUserId, DeploymentStatus.HEALTH_CHECKING,
                    "Verifying application readiness at " + snap.previewUrl + (snap.healthCheckPath != null ? snap.healthCheckPath : "/"));

            String reachableHost = resolveReachableDockerHost();
            DeploymentHealthCheckService.HealthCheckResult health = "localhost".equals(reachableHost)
                    ? healthCheckService.verifyContainerAndEndpoint(
                            containerId,
                            snap.hostPort,
                            snap.healthCheckPath,
                            6,
                            2000L
                    )
                    : healthCheckService.verifyContainerAndEndpoint(
                            containerId,
                            reachableHost,
                            snap.hostPort,
                            snap.healthCheckPath,
                            6,
                            2000L
                    );

            DockerContainerInspectResult inspect = dockerService.inspectContainer(containerId);
            if (inspect == null || !Boolean.TRUE.equals(inspect.getRunning()) || Boolean.TRUE.equals(inspect.getRestarting()) || !health.isHealthy()) {
                String containerLogs = dockerService.getContainerLogs(containerId, 50);
                String missingUpstream = DeploymentNetworkResolverService.extractUpstreamHostNotFound(containerLogs);
                if (missingUpstream != null) {
                    throw new IllegalStateException("Nginx upstream DNS resolution failed: host '" + missingUpstream
                            + "' could not be resolved on Docker network '"
                            + (snap.networkName != null ? snap.networkName : "bridge")
                            + "'. Ensure '" + missingUpstream + "' is running on the same Docker network.\n"
                            + containerLogs);
                }
                throw new IllegalStateException("Container failed startup/health check: " + health.getDetail()
                        + (containerLogs.isBlank() ? "" : "\n" + containerLogs));
            }

            Integer confirmedPort = health.getPublishedHostPort() != null ? health.getPublishedHostPort() : snap.hostPort;
            String confirmedPreviewUrl = "http://" + reachableHost + ":" + confirmedPort;

            DeploymentResponse runningDto = executeInTx(false, () -> {
                Deployment d = deploymentRepository.findByIdAndUserId(deploymentId, trustedUserId).orElse(null);
                if (d == null) return null;
                d.setAllocatedPort(confirmedPort);
                d.setPreviewUrl(confirmedPreviewUrl);
                d.setLastHealthCheck(Instant.now());
                d.setHealthStatus(health.getHealthStatus());
                d.setStatus(DeploymentStatus.RUNNING);
                d.setErrorMessage(null);
                return DeploymentResponse.fromEntity(deploymentRepository.save(d));
            });
            eventStreamService.appendLog(deploymentId, "Deployment RUNNING (" + health.getDetail() + ") -> " + confirmedPreviewUrl);
            if (runningDto != null) eventStreamService.publishStatus(runningDto);
        } catch (Exception e) {
            log.error("Deployment {} failed: {}", deploymentId, e.getMessage(), e);
            final boolean markUnhealthy = containerCreated;
            DeploymentResponse failedDto = executeInTx(false, () -> {
                Deployment d = deploymentRepository.findByIdAndUserId(deploymentId, trustedUserId).orElse(null);
                if (d == null) return null;
                d.setStatus(DeploymentStatus.FAILED);
                // Separate Docker/container health failures from pre-container or DB/Hibernate errors
                if (markUnhealthy) {
                    d.setHealthStatus(DeploymentHealthStatus.UNHEALTHY);
                } else if (d.getHealthStatus() == null) {
                    d.setHealthStatus(DeploymentHealthStatus.UNKNOWN);
                }
                d.setErrorMessage(e.getMessage());
                return DeploymentResponse.fromEntity(deploymentRepository.save(d));
            });
            eventStreamService.appendLog(deploymentId, "ERROR: " + e.getMessage());
            if (failedDto != null) eventStreamService.publishStatus(failedDto);
        }
    }

    private void transitionStatusById(Long deploymentId, Long trustedUserId, DeploymentStatus status, String logMessage) {
        DeploymentResponse dto = executeInTx(false, () -> {
            Deployment d = deploymentRepository.findByIdAndUserId(deploymentId, trustedUserId).orElse(null);
            if (d == null) return null;
            d.setStatus(status);
            return DeploymentResponse.fromEntity(deploymentRepository.save(d));
        });
        eventStreamService.appendLog(deploymentId, logMessage);
        if (dto != null) {
            eventStreamService.publishStatus(dto);
        }
    }

    private <T> T executeInTx(boolean readOnly, Supplier<T> action) {
        if (transactionManager == null) {
            return action.get();
        }
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setReadOnly(readOnly);
        return template.execute(status -> action.get());
    }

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

        Repository repository = repositoryRepository.findByIdAndUserId(repositoryId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Repository not found with id: " + repositoryId));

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
                .pipelineId(build.getPipeline() != null ? build.getPipeline().getId() : null)
                .environmentName(environmentName.trim())
                .previewSubdomain(sanitizedSubdomain)
                .previewUrl(previewUrl.trim())
                .allocatedPort(allocatedPort)
                .status(DeploymentStatus.STARTING)
                .healthStatus(DeploymentHealthStatus.UNKNOWN)
                .approvalStatus(DeploymentApprovalStatus.PENDING)
                .imageTag(build.getImageTag())
                .dockerImageName(build.getImageTag())
                .imagePublished(false)
                .expiresAt(expiresAt)
                .build();

        return deploymentRepository.save(deployment);
    }

    @Transactional
    public Deployment approveDeployment(Long trustedUserId, Long deploymentId, String comment) {
        Deployment deployment = getDeployment(trustedUserId, deploymentId);
        if (deployment.getStatus() == DeploymentStatus.TERMINATED) {
            throw new IllegalStateException("Cannot approve a terminated deployment");
        }
        deployment.setApprovalStatus(DeploymentApprovalStatus.APPROVED);
        deployment.setApprovedBy(trustedUserId);
        deployment.setApprovedAt(Instant.now());
        deployment.setApprovalComment(comment != null ? comment.trim() : "Approved by user");
        return deploymentRepository.save(deployment);
    }

    @Transactional
    public Deployment rejectDeployment(Long trustedUserId, Long deploymentId, String comment) {
        Deployment deployment = getDeployment(trustedUserId, deploymentId);
        if (deployment.getStatus() == DeploymentStatus.TERMINATED) {
            throw new IllegalStateException("Cannot reject a terminated deployment");
        }
        deployment.setApprovalStatus(DeploymentApprovalStatus.REJECTED);
        deployment.setStatus(DeploymentStatus.STOPPED);
        deployment.setApprovedBy(trustedUserId);
        deployment.setApprovedAt(Instant.now());
        deployment.setApprovalComment(comment != null ? comment.trim() : "Rejected by user");
        return deploymentRepository.save(deployment);
    }

    @Transactional(readOnly = true)
    public Deployment getDeployment(Long trustedUserId, Long deploymentId) {
        return deploymentRepository.findByIdAndUserId(deploymentId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Deployment not found with id: " + deploymentId));
    }

    @Transactional(readOnly = true)
    public DeploymentResponse getDeploymentResponse(Long trustedUserId, Long deploymentId) {
        return DeploymentResponse.fromEntity(getDeployment(trustedUserId, deploymentId));
    }

    @Transactional(readOnly = true)
    public List<Deployment> getUserDeployments(Long trustedUserId) {
        return deploymentRepository.findByUserIdOrderByCreatedAtDesc(trustedUserId);
    }

    @Transactional(readOnly = true)
    public List<DeploymentResponse> getUserDeploymentResponses(Long trustedUserId) {
        return getUserDeployments(trustedUserId).stream()
                .map(DeploymentResponse::fromEntity)
                .toList();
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
        if (deployment.getContainerId() != null && dockerService.isConnected()) {
            dockerService.stopContainer(deployment.getContainerId());
        }
        deployment.setStatus(DeploymentStatus.STOPPED);
        deployment.setStoppedAt(Instant.now());
        Deployment saved = deploymentRepository.save(deployment);
        eventStreamService.appendLog(deploymentId, "Container stopped by user");
        eventStreamService.publishStatus(DeploymentResponse.fromEntity(saved));
        return saved;
    }

    @Transactional
    public Deployment restartDeployment(Long trustedUserId, Long deploymentId) {
        Deployment deployment = getDeployment(trustedUserId, deploymentId);
        if (deployment.getStatus() == DeploymentStatus.TERMINATED) {
            throw new IllegalStateException("Cannot restart a terminated deployment");
        }
        if (deployment.getContainerId() != null && dockerService.isConnected()) {
            if (networkResolverService != null) {
                com.platform.cicd.pipeline.Pipeline pipeline = deployment.getBuild() != null ? deployment.getBuild().getPipeline() : null;
                DeploymentNetworkResolverService.NetworkResolution netRes =
                        networkResolverService.resolve(pipeline, deployment.getImageTag());
                if (netRes != null && netRes.getTargetNetwork() != null && !netRes.getTargetNetwork().isBlank()) {
                    dockerService.connectContainerToNetwork(deployment.getContainerId(), netRes.getTargetNetwork());
                }
            }
            dockerService.restartContainer(deployment.getContainerId());
            deployment.setStartedAt(Instant.now());
            deployment.setStoppedAt(null);
            deployment.setStatus(DeploymentStatus.RUNNING);
            deployment.setHealthStatus(DeploymentHealthStatus.HEALTHY);
            deployment.setLastHealthCheck(Instant.now());
        } else {
            deployment.setStatus(DeploymentStatus.STARTING);
            deployment.setHealthStatus(DeploymentHealthStatus.UNKNOWN);
        }
        Deployment saved = deploymentRepository.save(deployment);
        eventStreamService.appendLog(deploymentId, "Container restarted");
        eventStreamService.publishStatus(DeploymentResponse.fromEntity(saved));
        return saved;
    }

    @Transactional
    public Deployment redeploy(Long trustedUserId, Long deploymentId, Long newBuildId) {
        Deployment deployment = getDeployment(trustedUserId, deploymentId);
        if (deployment.getStatus() == DeploymentStatus.TERMINATED) {
            throw new IllegalStateException("Cannot redeploy a terminated deployment");
        }
        if (deployment.getApprovalStatus() != DeploymentApprovalStatus.APPROVED) {
            throw new ResourceConflictException("Explicit deployment approval is required before deployment");
        }

        Long repositoryId = deployment.getRepository().getId();
        Long targetBuildId = newBuildId != null ? newBuildId : deployment.getBuild().getId();
        Build newBuild = buildRepository.findByIdAndUserIdAndRepositoryId(targetBuildId, trustedUserId, repositoryId)
                .orElseThrow(() -> new ResourceNotFoundException("Build id " + targetBuildId + " does not belong to user id " + trustedUserId + " and repository id " + repositoryId));

        if (deployment.getContainerId() != null && dockerService.isConnected()) {
            dockerService.removeContainer(deployment.getContainerId(), true);
            deployment.setContainerId(null);
        }

        String resolvedImage = resolveBuildImageTag(newBuild, newBuild.getPipeline());
        deployment.setBuild(newBuild);
        deployment.setImageTag(resolvedImage);
        deployment.setDockerImageName(resolvedImage);
        deployment.setStatus(DeploymentStatus.VALIDATING);
        deployment.setHealthStatus(DeploymentHealthStatus.UNKNOWN);
        deployment.setErrorMessage(null);
        Deployment saved = deploymentRepository.save(deployment);
        eventStreamService.appendLog(deploymentId, "Redeploying with build #" + newBuild.getBuildNumber() + " (" + resolvedImage + ")");
        eventStreamService.publishStatus(DeploymentResponse.fromEntity(saved));

        dispatchAsyncDeployment(saved.getId(), trustedUserId);
        return saved;
    }

    @Transactional
    public Deployment terminateDeployment(Long trustedUserId, Long deploymentId) {
        Deployment deployment = getDeployment(trustedUserId, deploymentId);
        if (deployment.getContainerId() != null && dockerService.isConnected()) {
            dockerService.removeContainer(deployment.getContainerId(), true);
        }
        deployment.setStatus(DeploymentStatus.TERMINATED);
        deployment.setStoppedAt(Instant.now());
        Deployment saved = deploymentRepository.save(deployment);
        eventStreamService.appendLog(deploymentId, "Container removed and deployment terminated");
        eventStreamService.publishStatus(DeploymentResponse.fromEntity(saved));
        return saved;
    }

    @Transactional(readOnly = true)
    public Map<String, Object> getDeploymentLogs(Long trustedUserId, Long deploymentId, int tailLines) {
        Deployment deployment = getDeployment(trustedUserId, deploymentId);
        List<String> platformLogs = eventStreamService.getBufferedLogs(deploymentId);
        String containerLogs = "";
        if (deployment.getContainerId() != null && dockerService.isConnected()) {
            containerLogs = dockerService.getContainerLogs(deployment.getContainerId(), tailLines);
        }
        return Map.of(
                "deploymentId", deploymentId,
                "status", deployment.getStatus().name(),
                "platformLogs", platformLogs,
                "containerLogs", containerLogs != null ? containerLogs : ""
        );
    }

    @Transactional
    public DeploymentResponse stopDeploymentResponse(Long trustedUserId, Long deploymentId) {
        return DeploymentResponse.fromEntity(stopDeployment(trustedUserId, deploymentId));
    }

    @Transactional
    public DeploymentResponse restartDeploymentResponse(Long trustedUserId, Long deploymentId) {
        return DeploymentResponse.fromEntity(restartDeployment(trustedUserId, deploymentId));
    }

    @Transactional
    public DeploymentResponse redeployResponse(Long trustedUserId, Long deploymentId, Long newBuildId) {
        return DeploymentResponse.fromEntity(redeploy(trustedUserId, deploymentId, newBuildId));
    }

    @Transactional
    public DeploymentResponse terminateDeploymentResponse(Long trustedUserId, Long deploymentId) {
        return DeploymentResponse.fromEntity(terminateDeployment(trustedUserId, deploymentId));
    }

    @Transactional
    public DeploymentResponse approveDeploymentResponse(Long trustedUserId, Long deploymentId, String comment) {
        return DeploymentResponse.fromEntity(approveDeployment(trustedUserId, deploymentId, comment));
    }

    @Transactional
    public DeploymentResponse rejectDeploymentResponse(Long trustedUserId, Long deploymentId, String comment) {
        return DeploymentResponse.fromEntity(rejectDeployment(trustedUserId, deploymentId, comment));
    }

    @Transactional
    public int recoverInterruptedDeployments() {
        List<Deployment> stuck = deploymentRepository.findByStatusIn(IN_FLIGHT_STATUSES);
        int recovered = 0;
        for (Deployment d : stuck) {
            DeploymentStatus prior = d.getStatus();
            d.setStatus(DeploymentStatus.FAILED);
            if (d.getContainerId() == null || d.getContainerId().isBlank()) {
                d.setHealthStatus(DeploymentHealthStatus.UNKNOWN);
            } else {
                d.setHealthStatus(DeploymentHealthStatus.UNHEALTHY);
            }
            d.setErrorMessage("Deployment interrupted during " + prior + " (backend restarted before completion). Retry deployment.");
            deploymentRepository.save(d);
            recovered++;
        }
        if (recovered > 0) {
            log.warn("Recovered {} interrupted in-flight deployment(s) on startup", recovered);
        }
        return recovered;
    }

    @Transactional
    public PreviewStatusResponse verifyPreviewStatus(Long trustedUserId, Long deploymentId) {
        Deployment d = getDeployment(trustedUserId, deploymentId);
        if (!dockerService.isConnected()) {
            return PreviewStatusResponse.builder()
                    .deploymentId(d.getId())
                    .containerName(d.getContainerName())
                    .containerStatus("docker-unavailable")
                    .internalHealth(DeploymentHealthStatus.UNKNOWN)
                    .hostPortPublished(false)
                    .publishedHostPort(d.getAllocatedPort())
                    .containerPort(d.getContainerPort())
                    .externalHttpReachable(false)
                    .previewAvailable(false)
                    .previewUrl(null)
                    .diagnosticMessage("Local Docker daemon is not reachable.")
                    .build();
        }

        if (d.getContainerId() == null || d.getContainerId().isBlank()) {
            return PreviewStatusResponse.builder()
                    .deploymentId(d.getId())
                    .containerName(d.getContainerName())
                    .containerStatus("not-created")
                    .internalHealth(d.getHealthStatus())
                    .hostPortPublished(false)
                    .publishedHostPort(d.getAllocatedPort())
                    .containerPort(d.getContainerPort())
                    .externalHttpReachable(false)
                    .previewAvailable(false)
                    .previewUrl(null)
                    .diagnosticMessage("No Docker container is associated with this deployment.")
                    .build();
        }

        String host = resolveReachableDockerHost();
        DockerContainerInspectResult inspect = dockerService.inspectContainer(d.getContainerId());
        if (inspect == null || !Boolean.TRUE.equals(inspect.getRunning()) || Boolean.TRUE.equals(inspect.getRestarting())) {
            String state = inspect != null ? inspect.getStateStatus() : "not-found";
            boolean restarting = inspect != null && Boolean.TRUE.equals(inspect.getRestarting());
            String logs = dockerService.getContainerLogs(d.getContainerId(), 20);
            String msg = (restarting ? "Container is crash-looping/restarting" : "Container is not running")
                    + " (state=" + state + ")"
                    + (logs != null && !logs.isBlank() ? ": " + logs.trim() : "");

            d.setStatus(DeploymentStatus.FAILED);
            d.setHealthStatus(DeploymentHealthStatus.UNHEALTHY);
            d.setErrorMessage(msg);
            d.setLastHealthCheck(Instant.now());
            deploymentRepository.save(d);

            String nginxStatus = (logs != null && logs.contains("nginx: [emerg]"))
                    ? "CONFIG_ERROR"
                    : (restarting ? "CRASH_LOOPING" : "NOT_RUNNING");

            return PreviewStatusResponse.builder()
                    .deploymentId(d.getId())
                    .containerName(d.getContainerName())
                    .containerStatus(state)
                    .restartCount(inspect != null ? inspect.getRestartCount() : null)
                    .exitCode(inspect != null ? inspect.getExitCode() : null)
                    .nginxStatus(nginxStatus)
                    .internalHealth(DeploymentHealthStatus.UNHEALTHY)
                    .hostPortPublished(false)
                    .publishedHostPort(null)
                    .containerPort(d.getContainerPort())
                    .tcpReachable(false)
                    .externalHttpReachable(false)
                    .httpStatusCode(null)
                    .previewAvailable(false)
                    .previewUrl(null)
                    .diagnosticMessage(msg)
                    .recentLogs(logs)
                    .build();
        }

        DeploymentHealthCheckService.HealthCheckResult result = healthCheckService.verifyContainerAndEndpoint(
                d.getContainerId(), host, d.getAllocatedPort(), d.getHealthCheckPath(), 1, 0L);

        Integer publishedPort = result.getPublishedHostPort() != null ? result.getPublishedHostPort() : d.getAllocatedPort();
        String verifiedUrl = result.isPortPublished() && publishedPort != null
                ? "http://" + host + ":" + publishedPort
                : null;

        d.setLastHealthCheck(Instant.now());
        d.setHealthStatus(result.getHealthStatus());
        if (verifiedUrl != null) {
            d.setPreviewUrl(verifiedUrl);
        }
        deploymentRepository.save(d);

        String logs = result.isHealthy() ? null : dockerService.getContainerLogs(d.getContainerId(), 20);
        String nginxStatus = (logs != null && logs.contains("nginx: [emerg]"))
                ? "CONFIG_ERROR"
                : (result.isHttpReachable() ? "RUNNING" : "NOT_RESPONDING");

        return PreviewStatusResponse.builder()
                .deploymentId(d.getId())
                .containerName(d.getContainerName())
                .containerStatus(inspect.getStateStatus() != null ? inspect.getStateStatus() : "running")
                .restartCount(inspect.getRestartCount())
                .exitCode(inspect.getExitCode())
                .nginxStatus(nginxStatus)
                .internalHealth(result.getHealthStatus())
                .hostPortPublished(result.isPortPublished())
                .publishedHostPort(publishedPort)
                .containerPort(d.getContainerPort())
                .tcpReachable(result.isTcpReachable())
                .externalHttpReachable(result.isHttpReachable())
                .httpStatusCode(result.getHttpStatusCode())
                .previewAvailable(result.isHealthy() && verifiedUrl != null)
                .previewUrl(verifiedUrl)
                .diagnosticMessage(result.getDetail())
                .recentLogs(logs)
                .build();
    }

    public String resolveReachableDockerHost() {
        if (dockerProperties == null || dockerProperties.getHost() == null || dockerProperties.getHost().isBlank()) {
            return "localhost";
        }
        String raw = dockerProperties.getHost().trim();
        if (raw.startsWith("npipe://") || raw.startsWith("unix://")) {
            return "localhost";
        }
        try {
            java.net.URI uri = java.net.URI.create(raw);
            String host = uri.getHost();
            if (host == null || host.isBlank() || "127.0.0.1".equals(host) || "0.0.0.0".equals(host)) {
                return "localhost";
            }
            return host;
        } catch (Exception e) {
            return "localhost";
        }
    }

    @Transactional
    public void recordScheduledHealthCheck(Long deploymentId,
                                           DeploymentStatus newStatus,
                                           DeploymentHealthStatus healthStatus,
                                           String errorDetail) {
        Deployment d = deploymentRepository.findById(deploymentId).orElse(null);
        if (d == null || d.getStatus() == DeploymentStatus.STOPPED || d.getStatus() == DeploymentStatus.TERMINATED) {
            return;
        }
        d.setLastHealthCheck(Instant.now());
        if (healthStatus != null) {
            d.setHealthStatus(healthStatus);
        }
        if (newStatus != null && newStatus != d.getStatus()) {
            d.setStatus(newStatus);
            if (newStatus == DeploymentStatus.FAILED && errorDetail != null) {
                d.setErrorMessage(errorDetail);
            }
        }
        deploymentRepository.save(d);
    }

    @Transactional(readOnly = true)
    public List<Deployment> getExpiredDeployments(Instant now) {
        return deploymentRepository.findByStatusAndExpiresAtBefore(DeploymentStatus.RUNNING, now);
    }

    private String readBuildLogText(Build build) {
        if (buildLogCollector == null || build == null || build.getUser() == null) {
            return null;
        }
        try {
            BuildLogChunk chunk = buildLogCollector.readLogs(build.getUser().getId(), build.getId(), 0, 5000);
            if (chunk != null && chunk.getLines() != null) {
                return String.join("\n", chunk.getLines());
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private String extractDigest(DockerImageInspectResult inspect) {
        if (inspect == null) return null;
        if (inspect.getRepoDigests() != null && !inspect.getRepoDigests().isEmpty()) {
            return inspect.getRepoDigests().get(0);
        }
        return inspect.getId();
    }

    private boolean isDockerBuildStageSucceeded(Build build) {
        if (buildStageRepository == null || build == null || build.getId() == null) {
            return true;
        }
        List<BuildStage> stages = buildStageRepository.findByBuildIdOrderByStageOrderAsc(build.getId());
        if (stages == null || stages.isEmpty()) {
            return true;
        }
        boolean foundDockerStage = false;
        for (BuildStage stage : stages) {
            if (stage.getStageName() != null && stage.getStageName().toLowerCase().contains("docker")) {
                foundDockerStage = true;
                if (stage.getStatus() != BuildStageStatus.SUCCESS) {
                    return false;
                }
            }
        }
        return !foundDockerStage || true;
    }

    private String resolveBuildImageTag(Build build, Pipeline pipeline) {
        return resolveBuildImageTag(build, pipeline, true);
    }

    private String resolveBuildImageTag(Build build, Pipeline pipeline, boolean dockerStageSucceeded) {
        if (build.getImageTag() != null && !build.getImageTag().isBlank()) {
            return build.getImageTag().trim();
        }
        if (!dockerStageSucceeded) {
            return null;
        }
        List<String> extracted = BuildDockerImageExtractor.extractCandidateImageRefs(build, readBuildLogText(build));
        if (!extracted.isEmpty()) {
            return extracted.get(0);
        }
        return null;
    }

    private List<String> buildMergedEnvList(Deployment deployment) {
        Map<String, String> merged = new LinkedHashMap<>();
        Pipeline pipeline = deployment.getBuild() != null ? deployment.getBuild().getPipeline() : null;
        if (pipeline != null && pipeline.getEnvVariablesEncrypted() != null) {
            merged.putAll(decryptEnvMap(pipeline.getEnvVariablesEncrypted()));
        }
        if (deployment.getEnvVariablesEncrypted() != null) {
            merged.putAll(decryptEnvMap(deployment.getEnvVariablesEncrypted()));
        }
        if (deployment.getContainerPort() != null) {
            merged.putIfAbsent("PORT", String.valueOf(deployment.getContainerPort()));
        }
        List<String> envList = new ArrayList<>();
        merged.forEach((k, v) -> {
            if (k != null && ENV_KEY_PATTERN.matcher(k).matches() && v != null) {
                envList.add(k + "=" + v);
            }
        });
        return envList;
    }

    private String encryptEnvMap(Map<String, String> envVariables) {
        if (envVariables == null || envVariables.isEmpty()) {
            return null;
        }
        Map<String, String> sanitized = new LinkedHashMap<>();
        envVariables.forEach((k, v) -> {
            if (k != null && !k.isBlank() && ENV_KEY_PATTERN.matcher(k.trim()).matches() && v != null) {
                sanitized.put(k.trim(), v);
            }
        });
        if (sanitized.isEmpty()) {
            return null;
        }
        try {
            return encryptionService.encrypt(objectMapper.writeValueAsString(sanitized));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to encrypt deployment environment variables", e);
        }
    }

    private Map<String, String> decryptEnvMap(String encrypted) {
        if (encrypted == null || encrypted.isBlank()) {
            return Map.of();
        }
        try {
            String json = encryptionService.decrypt(encrypted);
            return objectMapper.readValue(json, new TypeReference<Map<String, String>>() {});
        } catch (Exception e) {
            log.warn("Could not decrypt deployment env variables: {}", e.getMessage());
            return Map.of();
        }
    }

    private String sanitizeContainerName(String raw) {
        if (raw == null || raw.isBlank()) {
            return "cicd-app";
        }
        String cleaned = raw.trim().toLowerCase().replaceAll("[^a-z0-9_.-]+", "-").replaceAll("^[^a-z0-9]+", "");
        if (cleaned.isEmpty()) {
            cleaned = "cicd-app";
        }
        return cleaned.length() > 50 ? cleaned.substring(0, 50) : cleaned;
    }

    private String normalizeRestartPolicy(String policy) {
        if (policy == null || policy.isBlank()) {
            return "unless-stopped";
        }
        return switch (policy.trim().toLowerCase()) {
            case "no", "always", "on-failure", "unless-stopped" -> policy.trim().toLowerCase();
            default -> "unless-stopped";
        };
    }

    private String normalizeHealthPath(String path) {
        if (path == null || path.isBlank()) {
            return "/";
        }
        String trimmed = path.trim();
        return trimmed.startsWith("/") ? trimmed : "/" + trimmed;
    }
}
