package com.platform.cicd.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.exception.NotFoundException;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;
import com.github.dockerjava.transport.DockerHttpClient;
import jakarta.annotation.Nullable;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.util.Collections;

/**
 * Handles image inspection and safe image transfer (docker save | docker load)
 * between a separate Jenkins Docker-in-Docker (DinD) daemon and the local deployment Docker daemon.
 */
@Service
@Slf4j
public class DockerImageTransferService {

    private final DockerService localDockerService;
    private final DockerProperties properties;
    private final DockerClient jenkinsDindClient;

    @Autowired
    public DockerImageTransferService(DockerService localDockerService, DockerProperties properties) {
        this(localDockerService, properties, buildJenkinsDindClient(properties));
    }

    public DockerImageTransferService(DockerService localDockerService,
                                      DockerProperties properties,
                                      @Nullable DockerClient jenkinsDindClient) {
        this.localDockerService = localDockerService;
        this.properties = properties;
        this.jenkinsDindClient = jenkinsDindClient;
    }

    @Getter
    @Builder
    @AllArgsConstructor
    public static class TransferResult {
        private final boolean transferred;
        private final String imageRef;
        private final String sourceImageId;
        private final String destinationImageId;
        private final boolean digestMatched;
        private final String message;
    }

    public boolean isJenkinsDindConfigured() {
        return jenkinsDindClient != null
                && properties != null
                && properties.getJenkinsHost() != null
                && !properties.getJenkinsHost().isBlank();
    }

    public boolean isJenkinsDindConnected() {
        if (jenkinsDindClient == null) {
            return false;
        }
        try {
            jenkinsDindClient.pingCmd().exec();
            return true;
        } catch (Exception e) {
            log.warn("Jenkins DinD daemon unreachable: {}", e.getMessage());
            return false;
        }
    }

    public boolean imageExistsInJenkinsDind(String imageRef) {
        if (jenkinsDindClient == null || imageRef == null || imageRef.isBlank()) {
            return false;
        }
        localDockerService.validateImageName(imageRef);
        try {
            InspectImageResponse inspect = jenkinsDindClient.inspectImageCmd(imageRef.trim()).exec();
            return inspect != null && inspect.getId() != null;
        } catch (NotFoundException e) {
            return false;
        } catch (Exception e) {
            log.warn("Failed to inspect image '{}' in Jenkins DinD: {}", imageRef, e.getMessage());
            return false;
        }
    }

    public DockerImageInspectResult inspectImageInJenkinsDind(String imageRef) {
        if (jenkinsDindClient == null || imageRef == null || imageRef.isBlank()) {
            return null;
        }
        localDockerService.validateImageName(imageRef);
        try {
            InspectImageResponse inspect = jenkinsDindClient.inspectImageCmd(imageRef.trim()).exec();
            if (inspect == null) return null;
            return DockerImageInspectResult.builder()
                    .id(inspect.getId())
                    .repoTags(inspect.getRepoTags() != null ? inspect.getRepoTags() : Collections.emptyList())
                    .repoDigests(inspect.getRepoDigests() != null ? inspect.getRepoDigests() : Collections.emptyList())
                    .architecture(inspect.getArch())
                    .created(inspect.getCreated())
                    .size(inspect.getSize())
                    .build();
        } catch (NotFoundException e) {
            return null;
        } catch (Exception e) {
            throw new DockerConnectionException("Failed to inspect image '" + imageRef + "' in Jenkins DinD: " + e.getMessage(), e);
        }
    }

    /**
     * Transfers the exact image and tag from Jenkins DinD to the local Docker daemon
     * via `saveImageCmd` -> `loadImageCmd`, then verifies image existence and identity.
     */
    public TransferResult transferImageToLocal(String imageRef) {
        localDockerService.validateImageName(imageRef);
        String trimmed = imageRef.trim();

        if (jenkinsDindClient == null) {
            throw new DockerException("Jenkins Docker-in-Docker daemon is not configured (app.docker.jenkins-host).");
        }
        if (!localDockerService.isConnected()) {
            throw new DockerConnectionException("Local Docker daemon is not reachable.");
        }

        DockerImageInspectResult sourceInspect = inspectImageInJenkinsDind(trimmed);
        if (sourceInspect == null || sourceInspect.getId() == null) {
            throw new DockerException("Image '" + trimmed + "' was not found in Jenkins DinD daemon. Run the Docker Build stage first.");
        }

        log.info("Transferring Docker image '{}' (id={}) from Jenkins DinD to local Docker daemon", trimmed, sourceInspect.getId());
        try (InputStream imageTar = jenkinsDindClient.saveImageCmd(trimmed).exec()) {
            localDockerService.loadImageStream(imageTar);
        } catch (DockerException e) {
            throw e;
        } catch (Exception e) {
            throw new DockerConnectionException("Failed to transfer image '" + trimmed + "' from Jenkins DinD: " + e.getMessage(), e);
        }

        if (!localDockerService.imageExists(trimmed)) {
            throw new DockerException("Image transfer completed but '" + trimmed + "' could not be verified in local Docker daemon.");
        }

        DockerImageInspectResult destInspect = localDockerService.inspectImage(trimmed);
        boolean idMatched = sourceInspect.getId().equals(destInspect.getId());
        if (!idMatched) {
            throw new DockerException("Image verification failed after transfer: expected ID "
                    + sourceInspect.getId() + " but found " + destInspect.getId());
        }

        return TransferResult.builder()
                .transferred(true)
                .imageRef(trimmed)
                .sourceImageId(sourceInspect.getId())
                .destinationImageId(destInspect.getId())
                .digestMatched(true)
                .message("Transferred and verified '" + trimmed + "' (" + destInspect.getId() + ").")
                .build();
    }

    private static DockerClient buildJenkinsDindClient(DockerProperties props) {
        if (props == null || props.getJenkinsHost() == null || props.getJenkinsHost().isBlank()) {
            return null;
        }
        try {
            DockerProperties tempProps = new DockerProperties();
            tempProps.setEnabled(true);
            tempProps.setHost(props.getJenkinsHost().trim());
            tempProps.setTlsVerify(props.isJenkinsTlsVerify());
            tempProps.setCertPath(props.getJenkinsCertPath());
            DockerConfiguration.validateDockerEndpoint(tempProps);

            DefaultDockerClientConfig.Builder builder = DefaultDockerClientConfig.createDefaultConfigBuilder()
                    .withDockerHost(tempProps.getHost());
            if (tempProps.isTlsVerify()) {
                builder.withDockerTlsVerify(true);
                if (tempProps.getCertPath() != null && !tempProps.getCertPath().isBlank()) {
                    builder.withDockerCertPath(tempProps.getCertPath().trim());
                }
            }
            DockerClientConfig clientConfig = builder.build();
            DockerHttpClient httpClient = new ApacheDockerHttpClient.Builder()
                    .dockerHost(clientConfig.getDockerHost())
                    .sslConfig(clientConfig.getSSLConfig())
                    .connectionTimeout(props.getConnectTimeout())
                    .responseTimeout(props.getResponseTimeout())
                    .build();
            return DockerClientImpl.getInstance(clientConfig, httpClient);
        } catch (Exception e) {
            log.warn("Could not initialize Jenkins DinD Docker client: {}", e.getMessage());
            return null;
        }
    }
}
