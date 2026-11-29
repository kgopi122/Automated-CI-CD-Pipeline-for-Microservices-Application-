package com.platform.cicd.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Robust .env file discovery and parser for local development.
 *
 * <p>Discovers the {@code .env} file by inspecting:
 * <ol>
 *   <li>{@code ENV_FILE_PATH} system property or OS environment variable</li>
 *   <li>Current working directory ({@code ./.env})</li>
 *   <li>Parent directory ({@code ../.env}) — essential when running from backend module</li>
 *   <li>Grandparent directory ({@code ../../.env})</li>
 *   <li>Ascending directory tree traversal from {@code user.dir}</li>
 * </ol>
 *
 * <p>Parsed variables are injected into {@link System#getProperties()} if not already
 * present in OS environment variables or JVM system properties, ensuring seamless
 * resolution by Spring Boot, {@code application.yml}, Flyway, and {@code @Value}.
 */
public final class DotenvLoader {

    private static final Logger log = LoggerFactory.getLogger(DotenvLoader.class);
    private static volatile Map<String, Object> cachedProperties = null;

    private DotenvLoader() {
        // Utility class
    }

    /**
     * Discovers, parses, and loads {@code .env} properties into JVM System Properties.
     *
     * @return unmodifiable map of loaded key-value pairs
     */
    public static synchronized Map<String, Object> load() {
        if (cachedProperties != null) {
            return cachedProperties;
        }

        File envFile = findEnvFile();
        if (envFile == null || !envFile.exists() || !envFile.isFile()) {
            log.info("No .env file found in working directory or ancestor paths. Relying on system environment variables.");
            cachedProperties = Collections.emptyMap();
            return cachedProperties;
        }

        log.info("Loading environment variables from: {}", envFile.getAbsolutePath());
        Map<String, Object> properties = parse(envFile);

        int loadedCount = 0;
        for (Map.Entry<String, Object> entry : properties.entrySet()) {
            String key = entry.getKey();
            String value = entry.getValue() != null ? entry.getValue().toString() : "";

            // Only set system property if value is non-blank and not already defined in OS environment or system properties
            if (!value.isBlank() && System.getenv(key) == null && System.getProperty(key) == null) {
                System.setProperty(key, value);
                loadedCount++;
            }
        }

        log.info("Successfully loaded {} variables from .env into system properties (total parsed: {})",
                loadedCount, properties.size());

        cachedProperties = Collections.unmodifiableMap(properties);
        return cachedProperties;
    }

    /**
     * Resolves the {@code .env} file location.
     *
     * @return File pointer to .env or null if not found
     */
    public static File findEnvFile() {
        // 1. Explicit path from System property or Environment variable
        String customPath = System.getProperty("ENV_FILE_PATH");
        if (customPath == null || customPath.isBlank()) {
            customPath = System.getenv("ENV_FILE_PATH");
        }
        if (customPath != null && !customPath.isBlank()) {
            File customFile = new File(customPath.trim());
            if (customFile.isFile()) {
                return customFile;
            }
        }

        // 2. Relative checks from user.dir
        String userDir = System.getProperty("user.dir", ".");
        File currentDir = new File(userDir);

        // Check user.dir/.env
        File env = new File(currentDir, ".env");
        if (env.isFile()) {
            return env;
        }

        // Check parent ../.env
        File parentEnv = new File(currentDir, "../.env");
        if (parentEnv.isFile()) {
            return parentEnv;
        }

        // Check grandparent ../../.env
        File grandParentEnv = new File(currentDir, "../../.env");
        if (grandParentEnv.isFile()) {
            return grandParentEnv;
        }

        // 3. Ascend up directory hierarchy
        File dir = currentDir.getParentFile();
        int levels = 0;
        while (dir != null && levels < 5) {
            File candidate = new File(dir, ".env");
            if (candidate.isFile()) {
                return candidate;
            }
            dir = dir.getParentFile();
            levels++;
        }

        return null;
    }

    /**
     * Parses the given .env file into key-value pairs.
     *
     * @param envFile the .env file to read
     * @return Map of parsed properties
     */
    public static Map<String, Object> parse(File envFile) {
        Map<String, Object> map = new LinkedHashMap<>();

        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(envFile), StandardCharsets.UTF_8))) {

            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();

                // Skip blank lines and comments
                if (line.isEmpty() || line.startsWith("#")) {
                    continue;
                }

                // Strip optional 'export ' prefix
                if (line.startsWith("export ") && line.length() > 7) {
                    line = line.substring(7).trim();
                }

                int eqIdx = line.indexOf('=');
                if (eqIdx <= 0) {
                    continue;
                }

                String key = line.substring(0, eqIdx).trim();
                String rawValue = line.substring(eqIdx + 1).trim();

                if (key.isEmpty()) {
                    continue;
                }

                String value = cleanValue(rawValue);
                map.put(key, value);
            }
        } catch (IOException e) {
            log.error("Failed to read .env file at {}: {}", envFile.getAbsolutePath(), e.getMessage());
        }

        return map;
    }

    private static String cleanValue(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }

        String val = raw.trim();

        // Remove surrounding single or double quotes
        if ((val.startsWith("\"") && val.endsWith("\"") && val.length() >= 2) ||
            (val.startsWith("'") && val.endsWith("'") && val.length() >= 2)) {
            val = val.substring(1, val.length() - 1);
        }

        // Unescape standard whitespace escape characters
        if (val.contains("\\n") || val.contains("\\r") || val.contains("\\t")) {
            val = val.replace("\\n", "\n")
                     .replace("\\r", "\r")
                     .replace("\\t", "\t");
        }

        return val;
    }

    /**
     * Resets the cached properties (useful for unit tests).
     */
    static synchronized void resetCache() {
        cachedProperties = null;
    }
}

