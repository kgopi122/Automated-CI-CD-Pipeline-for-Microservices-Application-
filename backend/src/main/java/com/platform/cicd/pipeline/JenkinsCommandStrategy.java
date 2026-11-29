package com.platform.cicd.pipeline;

import com.platform.cicd.jenkins.JenkinsExecutionEnvironment;

import java.util.List;
import java.util.Locale;

/**
 * Centralized cross-platform Jenkins pipeline execution step generator.
 * Translates project commands into platform-compatible Jenkins steps (`bat`, `powershell`, `sh`)
 * and adapts Maven/Gradle wrapper executables for Windows vs Linux agents.
 */
public final class JenkinsCommandStrategy {

    public enum WindowsShell {
        BAT,
        POWERSHELL
    }

    private JenkinsCommandStrategy() {
    }

    public static JenkinsExecutionEnvironment parseEnvironment(String raw) {
        if (raw == null || raw.isBlank()) {
            return JenkinsExecutionEnvironment.UNKNOWN;
        }
        try {
            return JenkinsExecutionEnvironment.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return JenkinsExecutionEnvironment.UNKNOWN;
        }
    }

    public static WindowsShell parseWindowsShell(String raw) {
        if (raw != null && raw.trim().equalsIgnoreCase("POWERSHELL")) {
            return WindowsShell.POWERSHELL;
        }
        return WindowsShell.BAT;
    }

    /**
     * Adapts a command for the target Jenkins agent OS (e.g. `./mvnw` -> `mvnw.cmd` on Windows,
     * `./gradlew` -> `gradlew.bat` on Windows, `gradlew.bat` -> `./gradlew` on Linux)
     * and wraps it in the appropriate Jenkins step (`bat`, `powershell`, or `sh`).
     */
    public static String toJenkinsStep(String command,
                                       JenkinsExecutionEnvironment env,
                                       WindowsShell windowsShell,
                                       List<String> detectedFiles) {
        if (command == null || command.isBlank()) {
            return "";
        }
        if (env == null || env == JenkinsExecutionEnvironment.UNKNOWN) {
            throw new IllegalStateException(
                    "Cannot generate Jenkins execution step: Jenkins agent OS is UNKNOWN. "
                            + "Ensure Jenkins is reachable or explicitly select WINDOWS, LINUX, or DOCKER_LINUX."
            );
        }

        String adapted = adaptCommandForEnvironment(command.trim(), env, detectedFiles);
        String escaped = escapeSingleQuotes(adapted);

        if (env == JenkinsExecutionEnvironment.WINDOWS) {
            if (windowsShell == WindowsShell.POWERSHELL) {
                return "powershell '" + escaped + "'";
            }
            return "bat '" + escaped + "'";
        }
        return "sh '" + escaped + "'";
    }

    public static String adaptCommandForEnvironment(String command,
                                                      JenkinsExecutionEnvironment env,
                                                      List<String> detectedFiles) {
        if (command == null || command.isBlank()) {
            return "";
        }
        String trimmed = command.trim();

        boolean hasMvnwCmd = hasFile(detectedFiles, "mvnw.cmd");
        boolean hasMvnwSh = hasFile(detectedFiles, "mvnw");
        boolean hasGradlewBat = hasFile(detectedFiles, "gradlew.bat");
        boolean hasGradlewSh = hasFile(detectedFiles, "gradlew");

        if (env == JenkinsExecutionEnvironment.WINDOWS) {
            if (trimmed.startsWith("./mvnw")) {
                return (hasMvnwCmd ? "mvnw.cmd" : "mvn") + trimmed.substring("./mvnw".length());
            }
            if (trimmed.startsWith("mvn ") && hasMvnwCmd) {
                return "mvnw.cmd" + trimmed.substring(3);
            }
            if (trimmed.equals("mvn") && hasMvnwCmd) {
                return "mvnw.cmd";
            }
            if (trimmed.startsWith("./gradlew")) {
                return (hasGradlewBat ? "gradlew.bat" : "gradle") + trimmed.substring("./gradlew".length());
            }
            if (trimmed.startsWith("gradle ") && hasGradlewBat) {
                return "gradlew.bat" + trimmed.substring(6);
            }
            return trimmed;
        }

        // LINUX or DOCKER_LINUX
        if (trimmed.startsWith("mvnw.cmd")) {
            return (hasMvnwSh ? "./mvnw" : "mvn") + trimmed.substring("mvnw.cmd".length());
        }
        if (trimmed.startsWith("mvn ") && hasMvnwSh) {
            return "./mvnw" + trimmed.substring(3);
        }
        if (trimmed.startsWith("gradlew.bat")) {
            return (hasGradlewSh ? "./gradlew" : "gradle") + trimmed.substring("gradlew.bat".length());
        }
        if (trimmed.startsWith("gradle ") && hasGradlewSh) {
            return "./gradlew" + trimmed.substring(6);
        }
        return trimmed;
    }

    private static boolean hasFile(List<String> detectedFiles, String targetName) {
        if (detectedFiles == null || detectedFiles.isEmpty()) {
            return false;
        }
        for (String path : detectedFiles) {
            if (path == null) continue;
            String normalized = path.replace('\\', '/');
            int idx = normalized.lastIndexOf('/');
            String base = idx >= 0 ? normalized.substring(idx + 1) : normalized;
            if (targetName.equalsIgnoreCase(base)) {
                return true;
            }
        }
        return false;
    }

    private static String escapeSingleQuotes(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("'", "\\'");
    }
}
