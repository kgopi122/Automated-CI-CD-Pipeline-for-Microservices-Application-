package com.platform.cicd.jenkins;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JenkinsConfigurationTest {

    private static final String VALID_USERNAME = "jenkins-deployer-svc";
    private static final String VALID_TOKEN = "11a2b3c4d5e6f7a8b9c0d1e2f3a4b5c6d7";

    @Test
    @DisplayName("Should pass validation when both username and API token are valid and non-placeholder")
    void validateCredentials_Valid_Passes() {
        JenkinsConfiguration config = new JenkinsConfiguration();
        config.setUsername(VALID_USERNAME);
        config.setApiToken(VALID_TOKEN);

        assertDoesNotThrow(config::validateCredentials);
    }

    @Test
    @DisplayName("Should fail startup when username is null")
    void validateCredentials_NullUsername_Fails() {
        JenkinsConfiguration config = new JenkinsConfiguration();
        config.setUsername(null);
        config.setApiToken(VALID_TOKEN);

        IllegalStateException ex = assertThrows(IllegalStateException.class, config::validateCredentials);
        assertTrue(ex.getMessage().contains("JENKINS_USERNAME"));
        assertTrue(ex.getMessage().contains("cannot be blank"));
        assertFalse(ex.getMessage().contains(VALID_TOKEN));
    }

    @Test
    @DisplayName("Should fail startup when username is empty or whitespace")
    void validateCredentials_BlankUsername_Fails() {
        JenkinsConfiguration config = new JenkinsConfiguration();
        config.setUsername("   ");
        config.setApiToken(VALID_TOKEN);

        IllegalStateException ex = assertThrows(IllegalStateException.class, config::validateCredentials);
        assertTrue(ex.getMessage().contains("JENKINS_USERNAME"));
        assertTrue(ex.getMessage().contains("cannot be blank"));
        assertFalse(ex.getMessage().contains(VALID_TOKEN));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "placeholder_jenkins_username",
            "PLACEHOLDER_JENKINS_USERNAME",
            "placeholder",
            "changeme",
            "your_jenkins_username",
            "<jenkins_username>",
            "todo",
            "placeholder_user"
    })
    @DisplayName("Should fail startup when username matches known placeholder patterns")
    void validateCredentials_PlaceholderUsername_Fails(String placeholderUsername) {
        JenkinsConfiguration config = new JenkinsConfiguration();
        config.setUsername(placeholderUsername);
        config.setApiToken(VALID_TOKEN);

        IllegalStateException ex = assertThrows(IllegalStateException.class, config::validateCredentials);
        assertTrue(ex.getMessage().contains("JENKINS_USERNAME"));
        assertTrue(ex.getMessage().contains("placeholder"));
        assertFalse(ex.getMessage().contains(VALID_TOKEN));
    }

    @Test
    @DisplayName("Should fail startup when API token is null")
    void validateCredentials_NullApiToken_Fails() {
        JenkinsConfiguration config = new JenkinsConfiguration();
        config.setUsername(VALID_USERNAME);
        config.setApiToken(null);

        IllegalStateException ex = assertThrows(IllegalStateException.class, config::validateCredentials);
        assertTrue(ex.getMessage().contains("JENKINS_API_TOKEN"));
        assertTrue(ex.getMessage().contains("cannot be blank"));
    }

    @Test
    @DisplayName("Should fail startup when API token is empty or whitespace")
    void validateCredentials_BlankApiToken_Fails() {
        JenkinsConfiguration config = new JenkinsConfiguration();
        config.setUsername(VALID_USERNAME);
        config.setApiToken("   ");

        IllegalStateException ex = assertThrows(IllegalStateException.class, config::validateCredentials);
        assertTrue(ex.getMessage().contains("JENKINS_API_TOKEN"));
        assertTrue(ex.getMessage().contains("cannot be blank"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "placeholder_jenkins_api_token",
            "PLACEHOLDER_JENKINS_API_TOKEN",
            "placeholder",
            "changeme",
            "your_jenkins_api_token",
            "<jenkins_api_token>",
            "todo",
            "placeholder_secret_token"
    })
    @DisplayName("Should fail startup when API token matches known placeholder patterns")
    void validateCredentials_PlaceholderApiToken_Fails(String placeholderToken) {
        JenkinsConfiguration config = new JenkinsConfiguration();
        config.setUsername(VALID_USERNAME);
        config.setApiToken(placeholderToken);

        IllegalStateException ex = assertThrows(IllegalStateException.class, config::validateCredentials);
        assertTrue(ex.getMessage().contains("JENKINS_API_TOKEN"));
        assertTrue(ex.getMessage().contains("placeholder"));
    }

    @Test
    @DisplayName("Should ensure exception message does not expose candidate secret value")
    void validateCredentials_NoSecretExposureInException() {
        String sensitiveToken = "placeholder_secret_998877665544";
        JenkinsConfiguration config = new JenkinsConfiguration();
        config.setUsername(VALID_USERNAME);
        config.setApiToken(sensitiveToken);

        IllegalStateException ex = assertThrows(IllegalStateException.class, config::validateCredentials);
        assertFalse(ex.getMessage().contains(sensitiveToken),
                "Exception message must not reveal candidate token content");
    }

    @Test
    @DisplayName("Should preserve URL and timeout configuration")
    void config_PreservesUrlAndTimeoutDefaults() {
        JenkinsConfiguration config = new JenkinsConfiguration();
        assertEquals("http://localhost:8081", config.getUrl());
        assertEquals("http://localhost:8081", config.getCleanBaseUrl());
        assertEquals(5000, config.getConnectTimeoutMs());
        assertEquals(10000, config.getReadTimeoutMs());

        config.setUrl("http://ci.myorg.internal:8081///");
        assertEquals("http://ci.myorg.internal:8081", config.getCleanBaseUrl());
    }
}

