package com.platform.cicd.docker;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * Server-side configuration properties for Docker Engine integration.
 * Sourced strictly from application properties and environment variables.
 * User-provided endpoints or configurations are strictly disallowed.
 */
@Configuration
@ConfigurationProperties(prefix = "app.docker")
@Getter
@Setter
public class DockerProperties {

    /**
     * Master switch to enable or disable Docker daemon integration.
     */
    private boolean enabled = true;

    /**
     * Docker host/endpoint URI.
     * Supported schemes:
     * - Windows Named Pipe: npipe:////./pipe/docker_engine (local, no TLS needed)
     * - Unix Domain Socket: unix:///var/run/docker.sock (local, no TLS needed)
     * - Secured TCP Socket: tcp://<host>:<port> (requires tlsVerify=true and certPath)
     * Unsecured remote TCP endpoints are strictly rejected.
     * If blank or null, DockerClientConfig defaults to the platform-specific local daemon socket.
     */
    private String host;

    /**
     * Whether TLS verification is enabled for remote Docker TCP endpoints.
     * Required if a tcp:// endpoint is configured.
     */
    private boolean tlsVerify = false;

    /**
     * Filesystem directory path containing Docker TLS certificates (ca.pem, cert.pem, key.pem).
     * Required when connecting via a secured TCP endpoint.
     */
    private String certPath;

    /**
     * Connection timeout in milliseconds when connecting to the Docker daemon.
     */
    private long connectTimeoutMs = 5000;

    /**
     * Response timeout in milliseconds for Docker API calls.
     */
    private long responseTimeoutMs = 30000;

    /**
     * Optional Docker-in-Docker (DinD) daemon endpoint used by Jenkins when Jenkins
     * builds images in a separate Docker daemon from the local deployment daemon.
     */
    private String jenkinsHost;

    private boolean jenkinsTlsVerify = false;

    private String jenkinsCertPath;

    public Duration getConnectTimeout() {
        return Duration.ofMillis(connectTimeoutMs > 0 ? connectTimeoutMs : 5000);
    }

    public Duration getResponseTimeout() {
        return Duration.ofMillis(responseTimeoutMs > 0 ? responseTimeoutMs : 30000);
    }
}
