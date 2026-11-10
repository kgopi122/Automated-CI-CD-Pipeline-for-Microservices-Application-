package com.platform.cicd.docker;

import com.github.dockerjava.api.DockerClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class DockerConfigurationTest {

    private DockerProperties properties;

    @BeforeEach
    void setUp() {
        properties = new DockerProperties();
        properties.setEnabled(true);
        properties.setConnectTimeoutMs(5000);
        properties.setResponseTimeoutMs(30000);
    }

    @Test
    @DisplayName("Should accept Windows named pipe endpoint without requiring TLS")
    void validate_WindowsNamedPipe_Accepted() {
        properties.setHost("npipe:////./pipe/docker_engine");
        properties.setTlsVerify(false);

        assertDoesNotThrow(() -> DockerConfiguration.validateDockerEndpoint(properties));
    }

    @Test
    @DisplayName("Should accept Unix domain socket endpoint without requiring TLS")
    void validate_UnixSocket_Accepted() {
        properties.setHost("unix:///var/run/docker.sock");
        properties.setTlsVerify(false);

        assertDoesNotThrow(() -> DockerConfiguration.validateDockerEndpoint(properties));
    }

    @Test
    @DisplayName("Should accept default endpoint when host is null or blank (uses local socket)")
    void validate_DefaultHost_Accepted() {
        properties.setHost(null);
        assertDoesNotThrow(() -> DockerConfiguration.validateDockerEndpoint(properties));

        properties.setHost("   ");
        assertDoesNotThrow(() -> DockerConfiguration.validateDockerEndpoint(properties));
    }

    @Test
    @DisplayName("Should strictly reject unsecured remote TCP Docker endpoints (tlsVerify=false)")
    void validate_UnsecuredTcp_Rejected() {
        properties.setHost("tcp://localhost:2375");
        properties.setTlsVerify(false);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> DockerConfiguration.validateDockerEndpoint(properties));
        assertTrue(ex.getMessage().contains("Unsecured Docker TCP endpoints are prohibited"),
                "Exception message must explain that unsecured TCP is prohibited");
    }

    @Test
    @DisplayName("Should strictly reject unsecured remote TCP Docker endpoints on remote IP")
    void validate_UnsecuredTcp_RemoteIp_Rejected() {
        properties.setHost("tcp://192.168.1.100:2375");
        properties.setTlsVerify(false);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> DockerConfiguration.validateDockerEndpoint(properties));
        assertTrue(ex.getMessage().contains("Unsecured Docker TCP endpoints are prohibited"));
    }

    @Test
    @DisplayName("Should accept secured TCP endpoint when explicit TLS and valid certificates are configured")
    void validate_SecuredTcp_Accepted(@TempDir Path tempDir) throws IOException {
        Files.writeString(tempDir.resolve("ca.pem"), "dummy-ca-cert");
        Files.writeString(tempDir.resolve("cert.pem"), "dummy-client-cert");
        Files.writeString(tempDir.resolve("key.pem"), "dummy-client-key");

        properties.setHost("tcp://remote-docker.internal:2376");
        properties.setTlsVerify(true);
        properties.setCertPath(tempDir.toString());

        assertDoesNotThrow(() -> DockerConfiguration.validateDockerEndpoint(properties));
    }

    @Test
    @DisplayName("Should reject invalid or unsupported endpoint schemes (http, https, ftp, file)")
    void validate_InvalidEndpointSchemes_Rejected() {
        properties.setHost("http://localhost:2375");
        assertThrows(IllegalArgumentException.class, () -> DockerConfiguration.validateDockerEndpoint(properties));

        properties.setHost("https://localhost:2375");
        assertThrows(IllegalArgumentException.class, () -> DockerConfiguration.validateDockerEndpoint(properties));

        properties.setHost("ftp://localhost:2375");
        assertThrows(IllegalArgumentException.class, () -> DockerConfiguration.validateDockerEndpoint(properties));

        properties.setHost("file:///var/run/docker.sock");
        assertThrows(IllegalArgumentException.class, () -> DockerConfiguration.validateDockerEndpoint(properties));

        properties.setHost("invalid_endpoint_without_scheme");
        assertThrows(IllegalArgumentException.class, () -> DockerConfiguration.validateDockerEndpoint(properties));
    }

    @Test
    @DisplayName("Should reject secured TCP when certPath is missing or blank")
    void validate_MissingTlsCertificates_NullOrBlankCertPath_Rejected() {
        properties.setHost("tcp://remote-docker.internal:2376");
        properties.setTlsVerify(true);
        properties.setCertPath(null);

        IllegalArgumentException ex1 = assertThrows(IllegalArgumentException.class,
                () -> DockerConfiguration.validateDockerEndpoint(properties));
        assertTrue(ex1.getMessage().contains("app.docker.cert-path is not configured"));

        properties.setCertPath("   ");
        IllegalArgumentException ex2 = assertThrows(IllegalArgumentException.class,
                () -> DockerConfiguration.validateDockerEndpoint(properties));
        assertTrue(ex2.getMessage().contains("app.docker.cert-path is not configured"));
    }

    @Test
    @DisplayName("Should reject secured TCP when certPath points to non-existent directory")
    void validate_MissingTlsCertificates_NonExistentPath_Rejected() {
        properties.setHost("tcp://remote-docker.internal:2376");
        properties.setTlsVerify(true);
        properties.setCertPath("/non/existent/directory/for/docker/certs");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> DockerConfiguration.validateDockerEndpoint(properties));
        assertTrue(ex.getMessage().contains("does not exist or is not a directory"));
    }

    @Test
    @DisplayName("Should reject secured TCP when required certificate file key.pem is missing")
    void validate_MissingTlsCertificates_MissingKeyFile_Rejected(@TempDir Path tempDir) throws IOException {
        Files.writeString(tempDir.resolve("ca.pem"), "dummy-ca");
        Files.writeString(tempDir.resolve("cert.pem"), "dummy-cert");
        // key.pem is deliberately omitted

        properties.setHost("tcp://remote-docker.internal:2376");
        properties.setTlsVerify(true);
        properties.setCertPath(tempDir.toString());

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> DockerConfiguration.validateDockerEndpoint(properties));
        assertTrue(ex.getMessage().contains("Missing required TLS certificate file(s)"));
    }

    @Test
    @DisplayName("Should reject secured TCP when required certificate file cert.pem is missing")
    void validate_MissingTlsCertificates_MissingCertFile_Rejected(@TempDir Path tempDir) throws IOException {
        Files.writeString(tempDir.resolve("ca.pem"), "dummy-ca");
        Files.writeString(tempDir.resolve("key.pem"), "dummy-key");
        // cert.pem is omitted

        properties.setHost("tcp://remote-docker.internal:2376");
        properties.setTlsVerify(true);
        properties.setCertPath(tempDir.toString());

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> DockerConfiguration.validateDockerEndpoint(properties));
        assertTrue(ex.getMessage().contains("Missing required TLS certificate file(s)"));
    }

    @Test
    @DisplayName("Should reject secured TCP when required certificate file ca.pem is missing")
    void validate_MissingTlsCertificates_MissingCaFile_Rejected(@TempDir Path tempDir) throws IOException {
        Files.writeString(tempDir.resolve("cert.pem"), "dummy-cert");
        Files.writeString(tempDir.resolve("key.pem"), "dummy-key");
        // ca.pem is omitted

        properties.setHost("tcp://remote-docker.internal:2376");
        properties.setTlsVerify(true);
        properties.setCertPath(tempDir.toString());

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> DockerConfiguration.validateDockerEndpoint(properties));
        assertTrue(ex.getMessage().contains("Missing required TLS certificate file(s)"));
    }

    @Test
    @DisplayName("Should enforce endpoint validation at application startup via @PostConstruct")
    void validateOnStartup_EnforcesValidationOnStartup() {
        properties.setHost("tcp://localhost:2375");
        properties.setTlsVerify(false);

        DockerConfiguration configuration = new DockerConfiguration(properties);
        assertThrows(IllegalArgumentException.class, configuration::validateOnStartup);
    }

    @Test
    @DisplayName("Should bypass startup validation when Docker integration is disabled")
    void validateOnStartup_SkippedWhenDisabled() {
        properties.setEnabled(false);
        properties.setHost("invalid_host_scheme_while_disabled");

        DockerConfiguration configuration = new DockerConfiguration(properties);
        assertDoesNotThrow(configuration::validateOnStartup);
    }

    @Test
    @DisplayName("Should instantiate DockerClient when enabled with valid local configuration")
    void dockerClient_InstantiatesSuccessfully_WithLocalEndpoint() {
        properties.setEnabled(true);
        properties.setHost("npipe:////./pipe/docker_engine");
        properties.setTlsVerify(false);

        DockerConfiguration configuration = new DockerConfiguration(properties);
        DockerClient client = configuration.dockerClient();

        assertNotNull(client);
    }
}
