package com.platform.cicd.config;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.StandardEnvironment;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class DotenvLoaderTest {

    @TempDir
    Path tempDir;

    private String originalEnvFilePath;

    @BeforeEach
    void setUp() {
        DotenvLoader.resetCache();
        originalEnvFilePath = System.getProperty("ENV_FILE_PATH");
    }

    @AfterEach
    void tearDown() {
        DotenvLoader.resetCache();
        if (originalEnvFilePath != null) {
            System.setProperty("ENV_FILE_PATH", originalEnvFilePath);
        } else {
            System.clearProperty("ENV_FILE_PATH");
        }
        System.clearProperty("TEST_DOTENV_KEY");
        System.clearProperty("TEST_QUOTED_KEY");
        System.clearProperty("TEST_EXPORT_KEY");
    }

    @Test
    @DisplayName("Parses standard .env format with comments, whitespace, and export statements")
    void testParseDotenvFile() throws IOException {
        Path envPath = tempDir.resolve(".env");
        String content = """
                # Database Configuration
                DB_HOST=localhost
                DB_PORT=3306
                DB_NAME=cicd_platform
                DB_USERNAME=test_user
                DB_PASSWORD="test_password"
                
                # Single quoted value
                TEST_SINGLE='single_value'
                
                # Export statement
                export TEST_EXPORTED=exported_value
                
                # Empty value
                TEST_EMPTY=
                """;
        Files.writeString(envPath, content);

        Map<String, Object> parsed = DotenvLoader.parse(envPath.toFile());

        assertEquals("localhost", parsed.get("DB_HOST"));
        assertEquals("3306", parsed.get("DB_PORT"));
        assertEquals("cicd_platform", parsed.get("DB_NAME"));
        assertEquals("test_user", parsed.get("DB_USERNAME"));
        assertEquals("test_password", parsed.get("DB_PASSWORD"));
        assertEquals("single_value", parsed.get("TEST_SINGLE"));
        assertEquals("exported_value", parsed.get("TEST_EXPORTED"));
        assertEquals("", parsed.get("TEST_EMPTY"));
        assertNull(parsed.get("# Database Configuration"));
    }

    @Test
    @DisplayName("Loads .env into System properties when not already set in environment")
    void testLoadIntoSystemProperties() throws IOException {
        Path envPath = tempDir.resolve(".env");
        Files.writeString(envPath, "TEST_DOTENV_KEY=dotenv_loaded_value\n");

        System.setProperty("ENV_FILE_PATH", envPath.toAbsolutePath().toString());

        Map<String, Object> loaded = DotenvLoader.load();

        assertTrue(loaded.containsKey("TEST_DOTENV_KEY"));
        assertEquals("dotenv_loaded_value", loaded.get("TEST_DOTENV_KEY"));
        assertEquals("dotenv_loaded_value", System.getProperty("TEST_DOTENV_KEY"));
    }

    @Test
    @DisplayName("Discovers actual project .env file in parent or root directory")
    void testFindProjectEnvFile() {
        File envFile = DotenvLoader.findEnvFile();
        assertNotNull(envFile, "Should discover project .env file in working directory or parent directory");
        assertTrue(envFile.exists(), "Discovered .env file must exist");
        assertTrue(envFile.getName().endsWith(".env"), "File must be named .env");

        Map<String, Object> parsed = DotenvLoader.parse(envFile);
        assertTrue(parsed.containsKey("DB_USERNAME"), ".env must contain DB_USERNAME");
        assertTrue(parsed.containsKey("DB_PASSWORD"), ".env must contain DB_PASSWORD");
        assertTrue(parsed.containsKey("DB_NAME"), ".env must contain DB_NAME");
    }

    @Test
    @DisplayName("DotenvEnvironmentPostProcessor registers PropertySource into Spring Environment")
    void testEnvironmentPostProcessorIntegration() throws IOException {
        Path envPath = tempDir.resolve(".env");
        Files.writeString(envPath, "POST_PROCESSOR_TEST_KEY=post_processor_value\n");
        System.setProperty("ENV_FILE_PATH", envPath.toAbsolutePath().toString());

        ConfigurableEnvironment environment = new StandardEnvironment();
        DotenvEnvironmentPostProcessor postProcessor = new DotenvEnvironmentPostProcessor();

        postProcessor.postProcessEnvironment(environment, new SpringApplication());

        assertTrue(environment.getPropertySources().contains(DotenvEnvironmentPostProcessor.PROPERTY_SOURCE_NAME));
        assertEquals("post_processor_value", environment.getProperty("POST_PROCESSOR_TEST_KEY"));
    }
}

