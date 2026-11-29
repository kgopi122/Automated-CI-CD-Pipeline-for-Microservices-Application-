package com.platform.cicd.pipeline;

import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.MarkedYAMLException;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Validates Jenkinsfile (Groovy), Dockerfile, and Docker Compose (YAML) scripts
 * with line-numbered diagnostics, and analyzes cross-file relationships.
 */
@Service
public class CiCdConfigValidationService {

    private static final Pattern SECRET_LEAK_PATTERN = Pattern.compile(
            "(?i)(password|secret|api[_-]?key|token)\\s*[:=]\\s*['\"][^'\"]{4,}['\"]"
    );
    private static final Pattern DOCKER_BUILD_FILE_PATTERN = Pattern.compile("-f\\s+([a-zA-Z0-9._/-]+)");

    public ConfigValidationResult validate(String fileType, String content) {
        return validate(fileType, content, null);
    }

    public ConfigValidationResult validate(String fileType, String content, String executionEnvironment) {
        String normalizedType = fileType != null ? fileType.trim().toUpperCase(Locale.ROOT) : "JENKINSFILE";
        List<ConfigValidationResult.ConfigDiagnostic> errors = new ArrayList<>();
        List<ConfigValidationResult.ConfigDiagnostic> warnings = new ArrayList<>();

        if (content == null || content.isBlank()) {
            errors.add(ConfigValidationResult.ConfigDiagnostic.builder()
                    .line(1)
                    .severity("ERROR")
                    .message("Configuration content cannot be empty")
                    .build());
            return ConfigValidationResult.builder()
                    .valid(false)
                    .fileType(normalizedType)
                    .errors(errors)
                    .warnings(warnings)
                    .build();
        }

        switch (normalizedType) {
            case "JENKINSFILE" -> validateJenkinsfile(content, executionEnvironment, errors, warnings);
            case "DOCKERFILE" -> validateDockerfile(content, errors, warnings);
            case "DOCKER_COMPOSE" -> validateCompose(content, errors, warnings);
            default -> errors.add(ConfigValidationResult.ConfigDiagnostic.builder()
                    .line(1)
                    .severity("ERROR")
                    .message("Unsupported configuration file type: " + normalizedType)
                    .build());
        }

        return ConfigValidationResult.builder()
                .valid(errors.isEmpty())
                .fileType(normalizedType)
                .errors(errors)
                .warnings(warnings)
                .build();
    }

    private void validateJenkinsfile(String content,
                                     String executionEnvironment,
                                     List<ConfigValidationResult.ConfigDiagnostic> errors,
                                     List<ConfigValidationResult.ConfigDiagnostic> warnings) {
        String envUpper = executionEnvironment != null ? executionEnvironment.trim().toUpperCase(Locale.ROOT) : "";
        String[] lines = content.split("\\r?\\n", -1);
        int braceBalance = 0;
        boolean hasPipelineOrNode = false;
        boolean hasStages = false;

        for (int i = 0; i < lines.length; i++) {
            String line = lines[i];
            int lineNum = i + 1;
            String trimmed = line.trim();
            if (trimmed.startsWith("//") || trimmed.startsWith("/*")) {
                continue;
            }
            if (trimmed.contains("pipeline {") || trimmed.startsWith("pipeline{") || trimmed.startsWith("node")) {
                hasPipelineOrNode = true;
            }
            if (trimmed.contains("stages {") || trimmed.startsWith("stages{")) {
                hasStages = true;
            }
            if ("WINDOWS".equals(envUpper) && trimmed.matches(".*\\bsh\\s*(['\"(]).*")) {
                errors.add(ConfigValidationResult.ConfigDiagnostic.builder()
                        .line(lineNum)
                        .severity("ERROR")
                        .message("Linux `sh` step is incompatible with Windows Jenkins agent; use `bat` or `powershell`.")
                        .build());
            }
            if (("LINUX".equals(envUpper) || "DOCKER_LINUX".equals(envUpper))
                    && trimmed.matches(".*\\b(bat|powershell)\\s*(['\"(]).*")) {
                errors.add(ConfigValidationResult.ConfigDiagnostic.builder()
                        .line(lineNum)
                        .severity("ERROR")
                        .message("Windows `bat`/`powershell` step is incompatible with Linux Jenkins agent; use `sh`.")
                        .build());
            }
            for (char c : line.toCharArray()) {
                if (c == '{') braceBalance++;
                if (c == '}') braceBalance--;
                if (braceBalance < 0) {
                    errors.add(diag(lineNum, "ERROR", "Unexpected closing brace '}'"));
                    braceBalance = 0;
                }
            }
            if (SECRET_LEAK_PATTERN.matcher(line).find()) {
                warnings.add(diag(lineNum, "WARNING", "Possible hardcoded credential/secret detected; use Jenkins credentials() binding instead"));
            }
        }

        if (!hasPipelineOrNode) {
            errors.add(diag(1, "ERROR", "Jenkinsfile must define a declarative 'pipeline { ... }' or scripted 'node { ... }' block"));
        }
        if (hasPipelineOrNode && content.contains("pipeline") && !hasStages) {
            warnings.add(diag(1, "WARNING", "Declarative pipeline should contain a 'stages { ... }' block"));
        }
        if (braceBalance != 0) {
            errors.add(diag(lines.length, "ERROR", "Unbalanced curly braces '{' / '}' (missing " + braceBalance + " closing brace(s))"));
        }
    }

    private void validateDockerfile(String content,
                                    List<ConfigValidationResult.ConfigDiagnostic> errors,
                                    List<ConfigValidationResult.ConfigDiagnostic> warnings) {
        String[] lines = content.split("\\r?\\n", -1);
        boolean hasFrom = false;
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            int lineNum = i + 1;
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;

            String upper = trimmed.toUpperCase(Locale.ROOT);
            if (upper.startsWith("FROM ")) {
                hasFrom = true;
                if (upper.contains(":LATEST")) {
                    warnings.add(diag(lineNum, "WARNING", "Consider pinning a specific base image version instead of :latest"));
                }
            }
            if (upper.startsWith("ADD ") && (trimmed.contains("http://") || trimmed.contains("https://"))) {
                warnings.add(diag(lineNum, "WARNING", "Prefer COPY or curl/wget with checksum verification instead of remote ADD"));
            }
            if ((upper.startsWith("ENV ") || upper.startsWith("ARG ")) && SECRET_LEAK_PATTERN.matcher(trimmed).find()) {
                errors.add(diag(lineNum, "ERROR", "Do not bake secrets or passwords into Dockerfile ENV/ARG instructions"));
            }
        }

        if (!hasFrom) {
            errors.add(diag(1, "ERROR", "Dockerfile must start with a valid 'FROM <image>' instruction"));
        }
    }

    @SuppressWarnings("unchecked")
    private void validateCompose(String content,
                                 List<ConfigValidationResult.ConfigDiagnostic> errors,
                                 List<ConfigValidationResult.ConfigDiagnostic> warnings) {
        try {
            Yaml yaml = new Yaml();
            Object parsed = yaml.load(content);
            if (!(parsed instanceof Map<?, ?> rootMap)) {
                errors.add(diag(1, "ERROR", "Compose file must be a valid YAML mapping"));
                return;
            }
            Object servicesObj = rootMap.get("services");
            if (!(servicesObj instanceof Map<?, ?> servicesMap) || servicesMap.isEmpty()) {
                errors.add(diag(1, "ERROR", "Compose file must define a non-empty 'services:' mapping"));
                return;
            }
            for (Map.Entry<?, ?> entry : servicesMap.entrySet()) {
                String svcName = String.valueOf(entry.getKey());
                if (!(entry.getValue() instanceof Map<?, ?> svcCfg)) {
                    errors.add(diag(1, "ERROR", "Service '" + svcName + "' must be a YAML mapping"));
                    continue;
                }
                if (!svcCfg.containsKey("image") && !svcCfg.containsKey("build")) {
                    errors.add(diag(1, "ERROR", "Service '" + svcName + "' must specify either 'image' or 'build'"));
                }
            }
        } catch (MarkedYAMLException mye) {
            int line = mye.getProblemMark() != null ? mye.getProblemMark().getLine() + 1 : 1;
            errors.add(diag(line, "ERROR", "YAML syntax error: " + mye.getProblem()));
        } catch (Exception ex) {
            errors.add(diag(1, "ERROR", "Invalid Compose YAML: " + ex.getMessage()));
        }
    }

    @SuppressWarnings("unchecked")
    public ConfigRelationshipReport analyzeRelationships(List<String> repoPaths,
                                                         List<DetectedConfigFileDto> jenkinsfiles,
                                                         List<DetectedConfigFileDto> dockerfiles,
                                                         List<DetectedConfigFileDto> composeFiles) {
        List<String> relationships = new ArrayList<>();
        List<String> findings = new ArrayList<>();
        Set<String> pathSet = new LinkedHashSet<>(repoPaths != null ? repoPaths : List.of());

        if (jenkinsfiles != null) {
            for (DetectedConfigFileDto jf : jenkinsfiles) {
                if (jf.getContent() == null) continue;
                Matcher m = DOCKER_BUILD_FILE_PATTERN.matcher(jf.getContent());
                while (m.find()) {
                    String refDockerfile = m.group(1);
                    relationships.add("Jenkinsfile (" + jf.getPath() + ") references Dockerfile '" + refDockerfile + "'");
                    boolean existsInDetected = dockerfiles != null && dockerfiles.stream().anyMatch(d -> refDockerfile.equals(d.getPath()));
                    if (!existsInDetected && !pathSet.contains(refDockerfile) && !"AI_GENERATED".equals(jf.getSource())) {
                        findings.add("Jenkinsfile (" + jf.getPath() + ") references missing Dockerfile: " + refDockerfile);
                    }
                }
            }
        }

        if (composeFiles != null) {
            for (DetectedConfigFileDto cf : composeFiles) {
                if (cf.getContent() == null) continue;
                try {
                    Object parsed = new Yaml().load(cf.getContent());
                    if (parsed instanceof Map<?, ?> root && root.get("services") instanceof Map<?, ?> services) {
                        String composeDir = cf.getPath() != null && cf.getPath().contains("/")
                                ? cf.getPath().substring(0, cf.getPath().lastIndexOf('/'))
                                : "";
                        for (Map.Entry<?, ?> entry : services.entrySet()) {
                            String svcName = String.valueOf(entry.getKey());
                            if (!(entry.getValue() instanceof Map<?, ?> svcCfg)) continue;
                            if (svcCfg.containsKey("image") && !svcCfg.containsKey("build")) {
                                relationships.add("Compose service '" + svcName + "' uses prebuilt image '" + svcCfg.get("image") + "' (no local Dockerfile required)");
                            }
                            Object buildObj = svcCfg.get("build");
                            if (buildObj instanceof String ctx) {
                                String resolvedDf = joinPath(composeDir, ctx, "Dockerfile");
                                relationships.add("Compose service '" + svcName + "' builds locally from context '" + ctx + "'");
                                if (!pathSet.isEmpty() && !pathSet.contains(resolvedDf)) {
                                    findings.add("Compose service '" + svcName + "' build context '" + ctx + "' expects missing '" + resolvedDf + "'");
                                }
                            } else if (buildObj instanceof Map<?, ?> buildMap) {
                                String ctx = buildMap.get("context") != null ? String.valueOf(buildMap.get("context")) : ".";
                                String df = buildMap.get("dockerfile") != null ? String.valueOf(buildMap.get("dockerfile")) : "Dockerfile";
                                String resolvedDf = joinPath(composeDir, ctx, df);
                                relationships.add("Compose service '" + svcName + "' builds from context '" + ctx + "' using '" + df + "'");
                                if (!pathSet.isEmpty() && !pathSet.contains(resolvedDf)) {
                                    findings.add("Compose service '" + svcName + "' references missing Dockerfile '" + resolvedDf + "'");
                                }
                            }
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }

        if (dockerfiles != null && dockerfiles.size() > 1) {
            relationships.add("Detected " + dockerfiles.size() + " service-specific Dockerfiles across repository modules");
        }

        return ConfigRelationshipReport.builder()
                .relationships(relationships)
                .findings(findings)
                .build();
    }

    private static String joinPath(String baseDir, String context, String file) {
        String cleanCtx = context.replaceAll("^\\./", "").replaceAll("/$", "");
        String joined = (".".equals(cleanCtx) || cleanCtx.isEmpty()) ? file : cleanCtx + "/" + file;
        return baseDir.isEmpty() ? joined : baseDir + "/" + joined;
    }

    private static ConfigValidationResult.ConfigDiagnostic diag(int line, String severity, String message) {
        return ConfigValidationResult.ConfigDiagnostic.builder()
                .line(line)
                .severity(severity)
                .message(message)
                .build();
    }
}
