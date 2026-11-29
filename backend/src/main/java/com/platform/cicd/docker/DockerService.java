package com.platform.cicd.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.CreateContainerCmd;
import com.github.dockerjava.api.command.CreateContainerResponse;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Frame;
import com.github.dockerjava.api.model.HostConfig;
import com.github.dockerjava.api.model.Image;
import com.github.dockerjava.api.model.Info;
import com.github.dockerjava.api.model.Ports;
import com.github.dockerjava.api.model.RestartPolicy;
import com.github.dockerjava.api.model.Version;
import jakarta.annotation.Nullable;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Service encapsulating Docker daemon interactions.
 *
 * <p>Security & Operational Boundaries:
 * <ul>
 *   <li>Exclusively server-side; Docker socket access is never exposed to users or frontends.</li>
 *   <li>Only read-only daemon health, version, info, and image inspection are performed in Step 10.1.</li>
 *   <li>No container creation, execution, or privileged container modes are enabled.</li>
 *   <li>Validates image names to prevent command injection or malformed requests.</li>
 *   <li>Gracefully handles disabled states, network timeouts, and unavailable daemons.</li>
 * </ul>
 */
@Service
@Slf4j
public class DockerService {

    private static final Pattern SAFE_IMAGE_NAME_PATTERN = Pattern.compile("^[a-zA-Z0-9_./:-]{1,255}$");

    private final DockerClient dockerClient;
    private final DockerProperties properties;

    @Autowired
    public DockerService(@Nullable DockerClient dockerClient, DockerProperties properties) {
        this.dockerClient = dockerClient;
        this.properties = properties;
    }

    /**
     * Checks connectivity to the Docker daemon via a ping command.
     *
     * @return true if the Docker daemon responds successfully; false if disabled, unavailable, or unreachable
     */
    public boolean isConnected() {
        if (!properties.isEnabled() || dockerClient == null) {
            log.debug("Docker integration is disabled; isConnected returning false");
            return false;
        }

        try {
            dockerClient.pingCmd().exec();
            log.debug("Successfully connected to Docker daemon");
            return true;
        } catch (Exception e) {
            log.warn("Docker daemon is unreachable or connection failed: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Retrieves Docker server version and API specifications.
     *
     * @return DockerVersionInfo metadata
     * @throws DockerDisabledException if Docker integration is disabled
     * @throws DockerConnectionException if daemon communication fails
     */
    public DockerVersionInfo getVersion() {
        ensureDockerEnabled();

        try {
            Version version = dockerClient.versionCmd().exec();
            if (version == null) {
                throw new DockerException("Empty version response from Docker daemon");
            }
            return DockerVersionInfo.builder()
                    .version(version.getVersion())
                    .apiVersion(version.getApiVersion())
                    .minApiVersion(version.getMinAPIVersion())
                    .gitCommit(version.getGitCommit())
                    .goVersion(version.getGoVersion())
                    .os(version.getOperatingSystem())
                    .arch(version.getArch())
                    .kernelVersion(version.getKernelVersion())
                    .buildTime(version.getBuildTime())
                    .experimental(version.getExperimental())
                    .build();
        } catch (DockerException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to retrieve Docker version: {}", e.getMessage());
            throw new DockerConnectionException("Failed to retrieve Docker version from daemon: " + e.getMessage(), e);
        }
    }

    /**
     * Retrieves Docker daemon host system metrics and operating information.
     *
     * @return DockerDaemonInfo metadata
     * @throws DockerDisabledException if Docker integration is disabled
     * @throws DockerConnectionException if daemon communication fails
     */
    public DockerDaemonInfo getInfo() {
        ensureDockerEnabled();

        try {
            Info info = dockerClient.infoCmd().exec();
            if (info == null) {
                throw new DockerException("Empty info response from Docker daemon");
            }
            return DockerDaemonInfo.builder()
                    .id(info.getId())
                    .name(info.getName())
                    .operatingSystem(info.getOperatingSystem())
                    .osType(info.getOsType())
                    .architecture(info.getArchitecture())
                    .containers(info.getContainers())
                    .containersRunning(info.getContainersRunning())
                    .containersPaused(info.getContainersPaused())
                    .containersStopped(info.getContainersStopped())
                    .images(info.getImages())
                    .serverVersion(info.getServerVersion())
                    .rootDir(info.getDockerRootDir())
                    .memTotal(info.getMemTotal())
                    .ncpu(info.getNCPU())
                    .driver(info.getDriver())
                    .memoryLimit(info.getMemoryLimit())
                    .swapLimit(info.getSwapLimit())
                    .cpuCfsPeriod(info.getCpuCfsPeriod())
                    .cpuCfsQuota(info.getCpuCfsQuota())
                    .oomKillDisable(info.getOomKillDisable())
                    .build();
        } catch (DockerException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to retrieve Docker daemon info: {}", e.getMessage());
            throw new DockerConnectionException("Failed to retrieve Docker daemon info: " + e.getMessage(), e);
        }
    }

    /**
     * Lists all available images on the local Docker daemon.
     *
     * @return List of DockerImageSummary objects
     * @throws DockerDisabledException if Docker integration is disabled
     * @throws DockerConnectionException if daemon communication fails
     */
    public List<DockerImageSummary> listImages() {
        ensureDockerEnabled();

        try {
            List<Image> images = dockerClient.listImagesCmd().withShowAll(true).exec();
            if (images == null || images.isEmpty()) {
                return Collections.emptyList();
            }
            return images.stream()
                    .map(this::mapToImageSummary)
                    .collect(Collectors.toList());
        } catch (DockerException e) {
            throw e;
        } catch (Exception e) {
            log.error("Failed to list Docker images: {}", e.getMessage());
            throw new DockerConnectionException("Failed to list Docker images from daemon: " + e.getMessage(), e);
        }
    }

    /**
     * Verifies whether a requested image exists in the local Docker daemon repository.
     *
     * @param imageNameOrTag Image name or tag (e.g. "openjdk:21-slim", "sha256:abc...")
     * @return true if the image exists locally; false if not found
     * @throws IllegalArgumentException if imageNameOrTag is null, blank, or contains invalid characters
     * @throws DockerDisabledException if Docker integration is disabled
     * @throws DockerConnectionException if daemon communication fails
     */
    public boolean imageExists(String imageNameOrTag) {
        ensureDockerEnabled();
        validateImageName(imageNameOrTag);

        String trimmed = imageNameOrTag.trim();
        try {
            InspectImageResponse inspect = dockerClient.inspectImageCmd(trimmed).exec();
            return inspect != null && inspect.getId() != null;
        } catch (NotFoundException e) {
            log.debug("Docker image '{}' not found on daemon", trimmed);
            return false;
        } catch (Exception e) {
            log.error("Failed to inspect Docker image '{}': {}", trimmed, e.getMessage());
            throw new DockerConnectionException("Failed to check Docker image existence: " + e.getMessage(), e);
        }
    }

    /**
     * Inspects a local Docker image and returns exposed ports, size, and labels.
     */
    public DockerImageInspectResult inspectImage(String imageNameOrTag) {
        ensureDockerEnabled();
        validateImageName(imageNameOrTag);

        String trimmed = imageNameOrTag.trim();
        try {
            InspectImageResponse inspect = dockerClient.inspectImageCmd(trimmed).exec();
            if (inspect == null) {
                throw new DockerException("Docker image not found: " + trimmed);
            }
            List<Integer> exposedPorts = new ArrayList<>();
            if (inspect.getConfig() != null && inspect.getConfig().getExposedPorts() != null) {
                for (ExposedPort ep : inspect.getConfig().getExposedPorts()) {
                    if (ep != null && ep.getPort() > 0) {
                        exposedPorts.add(ep.getPort());
                    }
                }
            }
            return DockerImageInspectResult.builder()
                    .id(inspect.getId())
                    .repoTags(inspect.getRepoTags() != null ? inspect.getRepoTags() : Collections.emptyList())
                    .repoDigests(inspect.getRepoDigests() != null ? inspect.getRepoDigests() : Collections.emptyList())
                    .architecture(inspect.getArch())
                    .created(inspect.getCreated())
                    .size(inspect.getSize())
                    .exposedPorts(exposedPorts)
                    .labels(inspect.getConfig() != null && inspect.getConfig().getLabels() != null
                            ? inspect.getConfig().getLabels()
                            : Collections.emptyMap())
                    .build();
        } catch (NotFoundException e) {
            throw new DockerException("Docker image not found: " + trimmed, e);
        } catch (DockerException e) {
            throw e;
        } catch (Exception e) {
            throw new DockerConnectionException("Failed to inspect Docker image '" + trimmed + "': " + e.getMessage(), e);
        }
    }

    /**
     * Checks whether a host TCP port is currently available (neither bound on the host nor claimed by a running Docker container).
     */
    public boolean isHostPortAvailable(int hostPort) {
        if (hostPort < 1 || hostPort > 65535) {
            return false;
        }
        try (ServerSocket socket = new ServerSocket()) {
            socket.setReuseAddress(false);
            socket.bind(new InetSocketAddress("0.0.0.0", hostPort), 1);
        } catch (IOException e) {
            return false;
        }

        if (properties.isEnabled() && dockerClient != null) {
            try {
                List<Container> containers = dockerClient.listContainersCmd().withShowAll(false).exec();
                if (containers != null) {
                    for (Container c : containers) {
                        if (c.getPorts() != null) {
                            for (com.github.dockerjava.api.model.ContainerPort cp : c.getPorts()) {
                                if (cp.getPublicPort() != null && cp.getPublicPort() == hostPort) {
                                    return false;
                                }
                            }
                        }
                    }
                }
            } catch (Exception e) {
                log.warn("Could not query Docker containers during port check for {}: {}", hostPort, e.getMessage());
            }
        }
        return true;
    }

    /**
     * Finds an existing container ID by exact container name, or null if not found.
     */
    public String findContainerIdByName(String containerName) {
        ensureDockerEnabled();
        if (containerName == null || containerName.isBlank()) {
            return null;
        }
        String normalized = containerName.trim();
        try {
            List<Container> containers = dockerClient.listContainersCmd()
                    .withShowAll(true)
                    .withNameFilter(Collections.singletonList("^/" + Pattern.quote(normalized) + "$"))
                    .exec();
            if (containers != null) {
                for (Container c : containers) {
                    if (c.getNames() != null) {
                        for (String name : c.getNames()) {
                            if (("/" + normalized).equals(name) || normalized.equals(name)) {
                                return c.getId();
                            }
                        }
                    }
                }
            }
            return null;
        } catch (Exception e) {
            log.warn("Failed to look up container '{}': {}", normalized, e.getMessage());
            return null;
        }
    }

    /**
     * Creates and starts a local non-privileged Docker container with explicit port binding and restart policy.
     */
    public String createAndStartContainer(DockerContainerConfig config) {
        ensureDockerEnabled();
        validateImageName(config.getImage());
        if (config.getContainerName() == null || config.getContainerName().isBlank()) {
            throw new IllegalArgumentException("Container name cannot be blank");
        }

        try {
            HostConfig hostConfig = HostConfig.newHostConfig()
                    .withPrivileged(false);

            if (config.getHostPort() != null && config.getContainerPort() != null) {
                ExposedPort tcpPort = ExposedPort.tcp(config.getContainerPort());
                Ports portBindings = new Ports();
                portBindings.bind(tcpPort, Ports.Binding.bindPort(config.getHostPort()));
                hostConfig.withPortBindings(portBindings);
            }

            if (config.getRestartPolicy() != null) {
                hostConfig.withRestartPolicy(resolveRestartPolicy(config.getRestartPolicy()));
            }
            if (config.getMemoryLimitBytes() != null && config.getMemoryLimitBytes() > 0) {
                hostConfig.withMemory(config.getMemoryLimitBytes());
            }
            if (config.getCpuQuota() != null && config.getCpuQuota() > 0) {
                hostConfig.withCpuQuota(config.getCpuQuota());
            }

            CreateContainerCmd cmd = dockerClient.createContainerCmd(config.getImage().trim())
                    .withName(config.getContainerName().trim())
                    .withHostConfig(hostConfig);

            if (config.getContainerPort() != null) {
                cmd.withExposedPorts(ExposedPort.tcp(config.getContainerPort()));
            }
            if (config.getEnvList() != null && !config.getEnvList().isEmpty()) {
                cmd.withEnv(config.getEnvList());
            }
            if (config.getLabels() != null && !config.getLabels().isEmpty()) {
                cmd.withLabels(config.getLabels());
            }
            if (config.getNetworkName() != null && !config.getNetworkName().isBlank()) {
                String net = config.getNetworkName().trim();
                ensureBridgeNetworkExists(net);
                hostConfig.withNetworkMode(net);
                if (config.getNetworkAliases() != null && !config.getNetworkAliases().isEmpty()) {
                    cmd.withAliases(config.getNetworkAliases());
                }
            }

            CreateContainerResponse created = cmd.exec();
            String containerId = created.getId();
            dockerClient.startContainerCmd(containerId).exec();
            log.info("Started Docker container '{}' (id={}, image={})", config.getContainerName(), containerId, config.getImage());
            return containerId;
        } catch (DockerException e) {
            throw e;
        } catch (Exception e) {
            throw new DockerConnectionException("Failed to create/start container '" + config.getContainerName() + "': " + e.getMessage(), e);
        }
    }

    public void stopContainer(String containerId) {
        ensureDockerEnabled();
        if (containerId == null || containerId.isBlank()) {
            return;
        }
        try {
            dockerClient.stopContainerCmd(containerId.trim()).withTimeout(15).exec();
        } catch (NotFoundException e) {
            log.debug("Container {} not found when stopping", containerId);
        } catch (Exception e) {
            throw new DockerConnectionException("Failed to stop container " + containerId + ": " + e.getMessage(), e);
        }
    }

    public void restartContainer(String containerId) {
        ensureDockerEnabled();
        if (containerId == null || containerId.isBlank()) {
            throw new IllegalArgumentException("Container ID cannot be blank");
        }
        try {
            dockerClient.restartContainerCmd(containerId.trim()).withTimeout(15).exec();
        } catch (NotFoundException e) {
            throw new DockerException("Container not found: " + containerId, e);
        } catch (Exception e) {
            throw new DockerConnectionException("Failed to restart container " + containerId + ": " + e.getMessage(), e);
        }
    }

    public void removeContainer(String containerId, boolean force) {
        ensureDockerEnabled();
        if (containerId == null || containerId.isBlank()) {
            return;
        }
        try {
            dockerClient.removeContainerCmd(containerId.trim()).withForce(force).exec();
        } catch (NotFoundException e) {
            log.debug("Container {} already removed", containerId);
        } catch (Exception e) {
            throw new DockerConnectionException("Failed to remove container " + containerId + ": " + e.getMessage(), e);
        }
    }

    public DockerContainerInspectResult inspectContainer(String containerId) {
        ensureDockerEnabled();
        if (containerId == null || containerId.isBlank()) {
            return null;
        }
        try {
            InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId.trim()).exec();
            if (inspect == null) {
                return null;
            }
            InspectContainerResponse.ContainerState state = inspect.getState();
            Map<String, Integer> portMap = new HashMap<>();
            if (inspect.getNetworkSettings() != null && inspect.getNetworkSettings().getPorts() != null) {
                Map<ExposedPort, Ports.Binding[]> bindings = inspect.getNetworkSettings().getPorts().getBindings();
                if (bindings != null) {
                    bindings.forEach((ep, b) -> {
                        if (ep != null && b != null && b.length > 0 && b[0].getHostPortSpec() != null) {
                            try {
                                portMap.put(ep.toString(), Integer.parseInt(b[0].getHostPortSpec()));
                            } catch (NumberFormatException ignored) {
                            }
                        }
                    });
                }
            }
            String health = (state != null && state.getHealth() != null) ? state.getHealth().getStatus() : null;
            return DockerContainerInspectResult.builder()
                    .id(inspect.getId())
                    .name(inspect.getName())
                    .stateStatus(state != null ? state.getStatus() : null)
                    .running(state != null && Boolean.TRUE.equals(state.getRunning()))
                    .restarting(state != null && Boolean.TRUE.equals(state.getRestarting()))
                    .exitCode(state != null && state.getExitCodeLong() != null ? state.getExitCodeLong().intValue() : null)
                    .restartCount(inspect.getRestartCount())
                    .healthStatus(health)
                    .portBindings(portMap)
                    .build();
        } catch (NotFoundException e) {
            return null;
        } catch (Exception e) {
            throw new DockerConnectionException("Failed to inspect container " + containerId + ": " + e.getMessage(), e);
        }
    }

    public String getContainerLogs(String containerId, int tailLines) {
        ensureDockerEnabled();
        if (containerId == null || containerId.isBlank()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        try {
            dockerClient.logContainerCmd(containerId.trim())
                    .withStdOut(true)
                    .withStdErr(true)
                    .withTail(Math.max(1, Math.min(tailLines, 2000)))
                    .exec(new ResultCallback.Adapter<Frame>() {
                        @Override
                        public void onNext(Frame frame) {
                            if (frame != null && frame.getPayload() != null) {
                                sb.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                            }
                        }
                    })
                    .awaitCompletion(10, TimeUnit.SECONDS);
            return sb.toString();
        } catch (NotFoundException e) {
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return sb.toString();
        } catch (Exception e) {
            log.warn("Failed to fetch logs for container {}: {}", containerId, e.getMessage());
            return sb.toString();
        }
    }

    public void ensureBridgeNetworkExists(String networkName) {
        ensureDockerEnabled();
        if (networkName == null || networkName.isBlank()) {
            return;
        }
        String trimmed = networkName.trim();
        try {
            var existing = dockerClient.listNetworksCmd().withNameFilter(trimmed).exec();
            if (existing != null && existing.stream().anyMatch(n -> trimmed.equals(n.getName()))) {
                return;
            }
            dockerClient.createNetworkCmd()
                    .withName(trimmed)
                    .withDriver("bridge")
                    .withCheckDuplicate(true)
                    .exec();
            log.info("Created Docker bridge network '{}'", trimmed);
        } catch (Exception e) {
            log.warn("Could not verify/create Docker network '{}': {}", trimmed, e.getMessage());
        }
    }

    /**
     * Connects an existing container to the specified Docker network if not already connected.
     */
    public void connectContainerToNetwork(String containerId, String networkName) {
        if (!properties.isEnabled() || dockerClient == null
                || containerId == null || containerId.isBlank()
                || networkName == null || networkName.isBlank()) {
            return;
        }
        String trimmedNet = networkName.trim();
        try {
            ensureBridgeNetworkExists(trimmedNet);
            dockerClient.connectToNetworkCmd()
                    .withContainerId(containerId)
                    .withNetworkId(trimmedNet)
                    .exec();
            log.info("Connected container '{}' to Docker network '{}'", containerId, trimmedNet);
        } catch (Exception e) {
            // Ignore already-connected or transient errors so restart can proceed
            log.debug("connectContainerToNetwork({}, {}) notice: {}", containerId, trimmedNet, e.getMessage());
        }
    }

    /**
     * Finds the first non-default user-defined bridge network attached to a running container
     * matching the given container name or service hostname.
     */
    public String findNetworkForRunningService(String serviceOrContainerName) {
        if (!properties.isEnabled() || dockerClient == null || serviceOrContainerName == null || serviceOrContainerName.isBlank()) {
            return null;
        }
        String target = serviceOrContainerName.trim().toLowerCase();
        try {
            List<Container> containers = dockerClient.listContainersCmd().withShowAll(false).exec();
            if (containers == null) return null;
            for (Container c : containers) {
                boolean nameMatch = false;
                if (c.getNames() != null) {
                    for (String n : c.getNames()) {
                        String clean = n != null && n.startsWith("/") ? n.substring(1) : n;
                        if (target.equalsIgnoreCase(clean)) {
                            nameMatch = true;
                            break;
                        }
                    }
                }
                if (nameMatch && c.getNetworkSettings() != null && c.getNetworkSettings().getNetworks() != null) {
                    for (String netName : c.getNetworkSettings().getNetworks().keySet()) {
                        if (netName != null && !"bridge".equals(netName) && !"host".equals(netName) && !"none".equals(netName)) {
                            return netName;
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.debug("Failed to inspect running container networks for '{}': {}", serviceOrContainerName, e.getMessage());
        }
        return null;
    }

    public boolean isServiceRunningOnNetwork(String networkName, String serviceOrContainerName) {
        if (networkName == null || networkName.isBlank() || serviceOrContainerName == null || serviceOrContainerName.isBlank()) {
            return false;
        }
        String foundNet = findNetworkForRunningService(serviceOrContainerName);
        return networkName.trim().equals(foundNet);
    }

    private RestartPolicy resolveRestartPolicy(String policy) {
        if (policy == null) {
            return RestartPolicy.unlessStoppedRestart();
        }
        return switch (policy.trim().toLowerCase()) {
            case "always" -> RestartPolicy.alwaysRestart();
            case "on-failure" -> RestartPolicy.onFailureRestart(3);
            case "no", "none" -> RestartPolicy.noRestart();
            default -> RestartPolicy.unlessStoppedRestart();
        };
    }

    /**
     * Streams a Docker image tarball from the local Docker daemon.
     */
    public java.io.InputStream saveImageStream(String imageNameOrTag) {
        ensureDockerEnabled();
        validateImageName(imageNameOrTag);
        return dockerClient.saveImageCmd(imageNameOrTag.trim()).exec();
    }

    /**
     * Loads a Docker image tarball stream into the local Docker daemon.
     */
    public void loadImageStream(java.io.InputStream tarStream) {
        ensureDockerEnabled();
        if (tarStream == null) {
            throw new IllegalArgumentException("Image stream cannot be null");
        }
        try {
            dockerClient.loadImageCmd(tarStream).exec();
        } catch (DockerException e) {
            throw e;
        } catch (Exception e) {
            throw new DockerConnectionException("Failed to load Docker image into local daemon: " + e.getMessage(), e);
        }
    }

    private void ensureDockerEnabled() {
        if (!properties.isEnabled() || dockerClient == null) {
            throw new DockerDisabledException("Docker integration is disabled by configuration");
        }
    }

    public void validateImageName(String imageName) {
        if (imageName == null || imageName.isBlank()) {
            throw new IllegalArgumentException("Image name cannot be null or blank");
        }
        String trimmed = imageName.trim();
        if (!SAFE_IMAGE_NAME_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException("Invalid image name: must contain only alphanumeric characters, dots, underscores, slashes, and colons");
        }
    }

    private DockerImageSummary mapToImageSummary(Image image) {
        return DockerImageSummary.builder()
                .id(image.getId())
                .repoTags(image.getRepoTags() != null ? Arrays.asList(image.getRepoTags()) : Collections.emptyList())
                .created(image.getCreated())
                .size(image.getSize())
                .virtualSize(image.getVirtualSize())
                .build();
    }
}

