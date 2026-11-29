package com.platform.cicd.docker;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.core.DefaultDockerClientConfig;
import com.github.dockerjava.core.DockerClientConfig;
import com.github.dockerjava.core.DockerClientImpl;
import com.github.dockerjava.httpclient5.ApacheDockerHttpClient;
import com.github.dockerjava.transport.DockerHttpClient;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.regex.Pattern;

/**
 * Spring configuration for the backend Docker Java client.
 *
 * <p>Security & Isolation:
 * <ul>
 *   <li>The Docker client is instantiated exclusively in the backend server.</li>
 *   <li>Connection endpoints are determined strictly via environment configuration; user-supplied endpoints are disallowed.</li>
 *   <li>Local Unix domain sockets and Windows named pipes are supported without TLS.</li>
 *   <li>Unsecured remote TCP endpoints (plain tcp://) are strictly prohibited and rejected at startup.</li>
 *   <li>Secured TCP endpoints require explicit TLS verification (tlsVerify=true) and certificate directory (ca.pem, cert.pem, key.pem).</li>
 *   <li>Endpoint and TLS validation is enforced during application startup.</li>
 *   <li>Certificates, private keys, and credentials are never logged.</li>
 *   <li>Applies bounded connection and response timeouts.</li>
 * </ul>
 */
@Configuration
@RequiredArgsConstructor
@Slf4j
public class DockerConfiguration {

    private static final Pattern VALID_DOCKER_HOST_PATTERN = Pattern.compile("^(unix|npipe|tcp)://.*$");

    private final DockerProperties properties;

    @PostConstruct
    public void validateOnStartup() {
        if (properties.isEnabled()) {
            validateDockerEndpoint(properties);
        }
    }

    @Bean
    @ConditionalOnProperty(prefix = "app.docker", name = "enabled", havingValue = "true", matchIfMissing = true)
    public DockerClient dockerClient() {
        validateDockerEndpoint(properties);

        DefaultDockerClientConfig.Builder configBuilder = DefaultDockerClientConfig.createDefaultConfigBuilder();

        if (properties.getHost() != null && !properties.getHost().isBlank()) {
            String host = properties.getHost().trim();
            configBuilder.withDockerHost(host);
        } else {
            // Default to platform-specific local daemon when host is blank/null
            String os = System.getProperty("os.name", "").toLowerCase();
            String defaultHost = os.contains("win") ? "npipe:////./pipe/docker_engine" : "unix:///var/run/docker.sock";
            configBuilder.withDockerHost(defaultHost);
        }

        if (properties.isTlsVerify()) {
            configBuilder.withDockerTlsVerify(true);
            if (properties.getCertPath() != null && !properties.getCertPath().isBlank()) {
                configBuilder.withDockerCertPath(properties.getCertPath().trim());
            }
        }

        DockerClientConfig clientConfig = configBuilder.build();
        URI dockerHost = clientConfig.getDockerHost();
        if (dockerHost == null || dockerHost.getScheme() == null || dockerHost.toString().isBlank()) {
            String os = System.getProperty("os.name", "").toLowerCase();
            String defaultHost = os.contains("win") ? "npipe:////./pipe/docker_engine" : "unix:///var/run/docker.sock";
            configBuilder.withDockerHost(defaultHost);
            clientConfig = configBuilder.build();
            dockerHost = clientConfig.getDockerHost();
        }

        // Never log certificate contents or keys; only log non-sensitive metadata
        log.info("Configuring Docker client: endpoint={}, tlsVerify={}, connectTimeout={}ms, responseTimeout={}ms",
                dockerHost, properties.isTlsVerify(), properties.getConnectTimeoutMs(), properties.getResponseTimeoutMs());

        DockerHttpClient httpClient = new ApacheDockerHttpClient.Builder()
                .dockerHost(dockerHost)
                .sslConfig(clientConfig.getSSLConfig())
                .connectionTimeout(properties.getConnectTimeout())
                .responseTimeout(properties.getResponseTimeout())
                .build();

        return DockerClientImpl.getInstance(clientConfig, httpClient);
    }

    /**
     * Validates that the provided Docker endpoint and TLS configuration meet security requirements.
     *
     * @param properties Docker configuration properties to validate
     * @throws IllegalArgumentException if host scheme is invalid, TCP is unsecured, or TLS certificates are missing
     */
    public static void validateDockerEndpoint(DockerProperties properties) {
        if (properties == null || !properties.isEnabled()) {
            return;
        }

        String host = properties.getHost();
        if (host == null || host.isBlank()) {
            // Null or blank defaults to local platform socket (unix:// or npipe://)
            return;
        }

        String trimmed = host.trim();
        if (!VALID_DOCKER_HOST_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "Invalid Docker host scheme: must start with unix://, npipe://, or tcp://. Provided: " + trimmed
            );
        }

        if (trimmed.startsWith("tcp://")) {
            // Unsecured TCP Docker endpoints are prohibited
            if (!properties.isTlsVerify()) {
                throw new IllegalArgumentException(
                        "Unsecured Docker TCP endpoints are prohibited. Remote TCP connections require explicit TLS configuration " +
                        "(app.docker.tls-verify=true) and a valid certificate path containing ca.pem, cert.pem, and key.pem."
                );
            }

            String certPath = properties.getCertPath();
            if (certPath == null || certPath.isBlank()) {
                throw new IllegalArgumentException(
                        "Docker TLS verification is enabled for TCP endpoint, but app.docker.cert-path is not configured."
                );
            }

            Path certDirectory = Paths.get(certPath.trim());
            if (!Files.exists(certDirectory) || !Files.isDirectory(certDirectory)) {
                throw new IllegalArgumentException(
                        "Docker TLS certificate path does not exist or is not a directory: " + certPath
                );
            }

            Path caFile = certDirectory.resolve("ca.pem");
            Path certFile = certDirectory.resolve("cert.pem");
            Path keyFile = certDirectory.resolve("key.pem");

            if (!Files.exists(caFile) || !Files.exists(certFile) || !Files.exists(keyFile)) {
                throw new IllegalArgumentException(
                        "Missing required TLS certificate file(s) in certPath [" + certPath +
                        "]. ca.pem, cert.pem, and key.pem are all required for secured Docker TCP connections."
                );
            }
        }
    }
}
