package com.platform.cicd.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.api.model.Image;
import com.github.dockerjava.api.model.Info;
import com.github.dockerjava.api.model.Version;
import jakarta.annotation.Nullable;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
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

