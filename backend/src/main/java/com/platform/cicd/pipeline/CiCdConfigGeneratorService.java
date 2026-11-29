package com.platform.cicd.pipeline;

import com.platform.cicd.jenkins.JenkinsExecutionEnvironment;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * Deterministic, repository-aware CI/CD configuration generator.
 * Synthesizes Jenkinsfile, multi-stage Dockerfile, and Docker Compose scripts
 * from actual detected repository manifests without fabricating secrets or unverified ports.
 */
@Service
public class CiCdConfigGeneratorService {

    public DetectedConfigFileDto generateJenkinsfile(ProjectDetectionResponse detection,
                                                      List<DetectedConfigFileDto> dockerfiles) {
        String tech = detection.getDetectedTechnology() != null ? detection.getDetectedTechnology() : "GENERIC";
        String installCmd = safe(detection.getSuggestedInstallCommand());
        String buildCmd = safe(detection.getSuggestedBuildCommand());
        String testCmd = safe(detection.getSuggestedTestCommand());
        String imageName = safe(detection.getSuggestedDockerImageName());
        String imageTag = detection.getSuggestedDockerImageTag() != null && !detection.getSuggestedDockerImageTag().isBlank()
                ? detection.getSuggestedDockerImageTag() : "latest";

        JenkinsExecutionEnvironment env = JenkinsCommandStrategy.parseEnvironment(detection.getExecutionEnvironment());
        JenkinsCommandStrategy.WindowsShell winShell = JenkinsCommandStrategy.parseWindowsShell(detection.getWindowsShell());
        List<String> detectedFiles = detection.getDetectedFiles();

        if (env == JenkinsExecutionEnvironment.UNKNOWN) {
            return DetectedConfigFileDto.builder()
                    .filename("Jenkinsfile")
                    .path("Jenkinsfile")
                    .fileType("JENKINSFILE")
                    .serviceName("root")
                    .source("NEEDS_CONFIGURATION")
                    .content("// Cannot generate platform-specific Jenkinsfile: Jenkins execution environment is UNKNOWN.\n"
                            + "// Ensure Jenkins is reachable or select Windows / Linux / Docker Linux above, then click Regenerate.\n")
                    .compatibilityNote("Jenkins agent OS is UNKNOWN. Select Windows, Linux, or Docker Linux to generate compatible steps.")
                    .build();
        }

        if ("EMPTY_REPOSITORY".equals(detection.getBranchStatus()) || Boolean.FALSE.equals(detection.getBranchesLive())) {
            return DetectedConfigFileDto.builder()
                    .filename("Jenkinsfile")
                    .path("Jenkinsfile")
                    .fileType("JENKINSFILE")
                    .serviceName("root")
                    .source("NEEDS_CONFIGURATION")
                    .content("// Cannot generate Jenkinsfile checkout: no verified branch found on GitHub.\n// Push a branch or resolve GitHub access, then click Regenerate.\n")
                    .compatibilityNote("Waiting for a verified GitHub branch before generating checkout configuration.")
                    .build();
        }

        String branch = (detection.getSelectedBranch() != null && !detection.getSelectedBranch().isBlank())
                ? detection.getSelectedBranch().trim()
                : (detection.getDefaultBranch() != null && !detection.getDefaultBranch().isBlank() ? detection.getDefaultBranch().trim() : "");
        if (branch.isBlank()) {
            return DetectedConfigFileDto.builder()
                    .filename("Jenkinsfile")
                    .path("Jenkinsfile")
                    .fileType("JENKINSFILE")
                    .serviceName("root")
                    .source("NEEDS_CONFIGURATION")
                    .content("// Cannot generate Jenkinsfile checkout: target branch is not verified.\n")
                    .compatibilityNote("Select a verified branch before generating Jenkinsfile.")
                    .build();
        }
        String repoUrl = safe(detection.getCloneUrl());
        if (repoUrl.isBlank() && detection.getFullName() != null && !detection.getFullName().isBlank()) {
            repoUrl = "https://github.com/" + detection.getFullName().trim() + ".git";
        }
        String checkoutStep;
        if (!repoUrl.isBlank()) {
            checkoutStep = Boolean.TRUE.equals(detection.getIsPrivate())
                    ? String.format("git branch: '%s', credentialsId: 'github-credentials', url: '%s'", escapeSingleQuotes(branch), escapeSingleQuotes(repoUrl))
                    : String.format("git branch: '%s', url: '%s'", escapeSingleQuotes(branch), escapeSingleQuotes(repoUrl));
        } else {
            checkoutStep = String.format("git branch: '%s', url: 'https://github.com/owner/repo.git'", escapeSingleQuotes(branch));
        }

        String projectRoot = (detection.getProjectRootDirectory() != null && !detection.getProjectRootDirectory().isBlank())
                ? detection.getProjectRootDirectory().trim()
                : ".";

        if (installCmd.isBlank() && buildCmd.isBlank() && testCmd.isBlank()
                && (dockerfiles == null || dockerfiles.isEmpty() || "GENERIC".equals(tech))) {
            String searched = detection.getSearchedBuildFiles() != null && !detection.getSearchedBuildFiles().isEmpty()
                    ? String.join(", ", detection.getSearchedBuildFiles())
                    : "pom.xml, build.gradle, package.json, requirements.txt, pyproject.toml, go.mod, Cargo.toml, *.sln, *.csproj, Dockerfile";
            return DetectedConfigFileDto.builder()
                    .filename("Jenkinsfile")
                    .path("Jenkinsfile")
                    .fileType("JENKINSFILE")
                    .serviceName("root")
                    .source("NEEDS_CONFIGURATION")
                    .content("// No supported build configuration found in repository.\n"
                            + "// Searched for: " + searched + "\n"
                            + "// Next step: Add a build manifest (e.g. pom.xml, package.json) or configure custom commands, then click Regenerate.\n")
                    .compatibilityNote("Missing build configuration. Searched: " + searched)
                    .build();
        }

        StringBuilder stages = new StringBuilder();
        stages.append(String.format("""
                    stage('Checkout') {
                      steps {
                        %s
                      }
                    }
                """, checkoutStep));

        if (!installCmd.isBlank()) {
            String step = wrapInProjectDir(
                    JenkinsCommandStrategy.toJenkinsStep(installCmd, env, winShell, detectedFiles),
                    projectRoot
            );
            stages.append(String.format("""
                        stage('Dependency Installation') {
                          steps {
                            %s
                          }
                        }
                    """, step));
        }

        if (!buildCmd.isBlank()) {
            String step = wrapInProjectDir(
                    JenkinsCommandStrategy.toJenkinsStep(buildCmd, env, winShell, detectedFiles),
                    projectRoot
            );
            stages.append(String.format("""
                        stage('Build') {
                          steps {
                            %s
                          }
                        }
                    """, step));
        }

        if (!testCmd.isBlank()) {
            String step = wrapInProjectDir(
                    JenkinsCommandStrategy.toJenkinsStep(testCmd, env, winShell, detectedFiles),
                    projectRoot
            );
            stages.append(String.format("""
                        stage('Test') {
                          steps {
                            %s
                          }
                        }
                    """, step));
        }

        if (dockerfiles != null && !dockerfiles.isEmpty() && !imageName.isBlank()) {
            StringBuilder dockerSteps = new StringBuilder();
            for (DetectedConfigFileDto df : dockerfiles) {
                String ctx = (df.getBuildContext() != null && !df.getBuildContext().isBlank()) ? df.getBuildContext() : ".";
                String dfPath = (df.getPath() != null && !df.getPath().isBlank()) ? df.getPath() : "Dockerfile";
                String svcSuffix = (dockerfiles.size() > 1 && df.getServiceName() != null && !"root".equals(df.getServiceName()))
                        ? "-" + df.getServiceName().toLowerCase().replaceAll("[^a-z0-9._-]", "-")
                        : "";
                String dockerCmd = String.format("docker build -f %s -t %s%s:%s %s", dfPath, imageName, svcSuffix, imageTag, ctx);
                String dockerStep = JenkinsCommandStrategy.toJenkinsStep(dockerCmd, env, winShell, detectedFiles);
                dockerSteps.append("        ").append(dockerStep).append("\n");
            }
            stages.append(String.format("""
                        stage('Docker Build') {
                          steps {
                    %s      }
                        }
                    """, dockerSteps));
        }

        String shellLabel = env == JenkinsExecutionEnvironment.WINDOWS
                ? (winShell == JenkinsCommandStrategy.WindowsShell.POWERSHELL ? "Windows PowerShell" : "Windows CMD (bat)")
                : "Linux Shell (sh)";

        String script = String.format("""
                // AI Generated — Not Present in Repository (Stack: %s | Environment: %s | Shell: %s)
                pipeline {
                  agent any
                  stages {
                %s  }
                }
                """, tech, env.name(), shellLabel, stages);

        return DetectedConfigFileDto.builder()
                .filename("Jenkinsfile")
                .path("Jenkinsfile")
                .fileType("JENKINSFILE")
                .serviceName("root")
                .source("AI_GENERATED")
                .content(script)
                .compatibilityNote("Generated from detected stack: " + (detection.getTechnologyLabel() != null ? detection.getTechnologyLabel() : tech))
                .build();
    }

    public DetectedConfigFileDto generateDockerfile(ProjectDetectionResponse detection) {
        String tech = detection.getDetectedTechnology() != null ? detection.getDetectedTechnology() : "GENERIC";
        String content;
        String note;

        switch (tech) {
            case "JAVA_SPRING_MAVEN", "JAVA_MAVEN" -> {
                content = """
                        # AI Generated — Not Present in Repository (Java / Maven Multi-Stage)
                        FROM maven:3.9-eclipse-temurin-21 AS build
                        WORKDIR /app
                        COPY pom.xml .
                        RUN mvn dependency:go-offline -B
                        COPY src ./src
                        RUN mvn clean package -DskipTests -B

                        FROM eclipse-temurin:21-jre-alpine
                        WORKDIR /app
                        COPY --from=build /app/target/*.jar app.jar
                        ENTRYPOINT ["java", "-jar", "app.jar"]
                        """;
                note = "Multi-stage Maven + Eclipse Temurin 21 JRE image";
            }
            case "JAVA_GRADLE" -> {
                content = """
                        # AI Generated — Not Present in Repository (Java / Gradle Multi-Stage)
                        FROM gradle:8-jdk21 AS build
                        WORKDIR /app
                        COPY . .
                        RUN gradle build -x test --no-daemon

                        FROM eclipse-temurin:21-jre-alpine
                        WORKDIR /app
                        COPY --from=build /app/build/libs/*.jar app.jar
                        ENTRYPOINT ["java", "-jar", "app.jar"]
                        """;
                note = "Multi-stage Gradle + Eclipse Temurin 21 JRE image";
            }
            case "NODE_REACT", "NODE_NEXT", "NODE_JS" -> {
                boolean isFrontend = "NODE_REACT".equals(tech);
                content = isFrontend
                        ? """
                          # AI Generated — Not Present in Repository (React / Vite Multi-Stage)
                          FROM node:20-alpine AS build
                          WORKDIR /app
                          COPY package*.json ./
                          RUN npm ci
                          COPY . .
                          RUN npm run build

                          FROM nginx:alpine
                          COPY --from=build /app/dist /usr/share/nginx/html
                          CMD ["nginx", "-g", "daemon off;"]
                          """
                        : """
                          # AI Generated — Not Present in Repository (Node.js)
                          FROM node:20-alpine
                          WORKDIR /app
                          COPY package*.json ./
                          RUN npm ci --omit=dev
                          COPY . .
                          CMD ["npm", "start"]
                          """;
                note = isFrontend ? "Multi-stage Node 20 build + Nginx runtime" : "Node 20 Alpine runtime";
            }
            case "PYTHON" -> {
                content = """
                        # AI Generated — Not Present in Repository (Python)
                        FROM python:3.12-slim
                        WORKDIR /app
                        COPY requirements.txt ./
                        RUN pip install --no-cache-dir -r requirements.txt
                        COPY . .
                        # Set your application entrypoint below (e.g. CMD ["python", "app.py"])
                        """;
                note = "Python 3.12 slim image (verify entrypoint command)";
            }
            case "GO" -> {
                content = """
                        # AI Generated — Not Present in Repository (Go Multi-Stage)
                        FROM golang:1.22-alpine AS build
                        WORKDIR /app
                        COPY go.mod go.sum* ./
                        RUN go mod download
                        COPY . .
                        RUN CGO_ENABLED=0 go build -o /app/server ./...

                        FROM alpine:3.20
                        WORKDIR /app
                        COPY --from=build /app/server /app/server
                        ENTRYPOINT ["/app/server"]
                        """;
                note = "Multi-stage Go 1.22 + Alpine runtime";
            }
            case "RUST" -> {
                content = """
                        # AI Generated — Not Present in Repository (Rust Multi-Stage)
                        FROM rust:1.80-slim AS build
                        WORKDIR /app
                        COPY . .
                        RUN cargo build --release

                        FROM debian:bookworm-slim
                        WORKDIR /app
                        COPY --from=build /app/target/release/* /app/
                        """;
                note = "Multi-stage Rust + Debian slim runtime (verify binary name)";
            }
            default -> {
                return DetectedConfigFileDto.builder()
                        .filename("Dockerfile")
                        .path("Dockerfile")
                        .fileType("DOCKERFILE")
                        .serviceName("root")
                        .source("NEEDS_CONFIGURATION")
                        .content("# Could not infer runtime stack automatically.\n# Add your base image and build instructions below.\nFROM alpine:3.20\nWORKDIR /app\nCOPY . .\n")
                        .buildContext(".")
                        .compatibilityNote("Ambiguous or generic project — please review Dockerfile before building.")
                        .build();
            }
        }

        return DetectedConfigFileDto.builder()
                .filename("Dockerfile")
                .path("Dockerfile")
                .fileType("DOCKERFILE")
                .serviceName("root")
                .source("AI_GENERATED")
                .content(content)
                .buildContext(".")
                .compatibilityNote(note)
                .build();
    }

    public DetectedConfigFileDto generateCompose(ProjectDetectionResponse detection,
                                                 List<DetectedConfigFileDto> dockerfiles) {
        List<DetectedConfigFileDto> safeDockerfiles = dockerfiles != null ? dockerfiles : List.of();
        boolean multiService = safeDockerfiles.size() > 1
                || (detection.getDetectedTechnologies() != null && detection.getDetectedTechnologies().size() > 1)
                || (detection.getServices() != null && detection.getServices().size() > 1);
        if (!multiService) {
            return DetectedConfigFileDto.builder()
                    .filename("compose.yaml")
                    .path("compose.yaml")
                    .fileType("DOCKER_COMPOSE")
                    .serviceName("root")
                    .source("NOT_REQUIRED")
                    .content("# Single-service repository: Docker Compose is optional.\n# Click Regenerate if you want a compose.yaml template.\n")
                    .compatibilityNote("Optional for single-service applications without multi-container orchestration.")
                    .parsedServices(List.of())
                    .build();
        }

        StringBuilder servicesYaml = new StringBuilder();
        List<String> svcNames = new ArrayList<>();
        if (!safeDockerfiles.isEmpty()) {
            for (DetectedConfigFileDto df : safeDockerfiles) {
                String svc = (df.getServiceName() != null && !"root".equals(df.getServiceName()))
                        ? df.getServiceName().toLowerCase().replaceAll("[^a-z0-9_-]", "-")
                        : "app";
                svcNames.add(svc);
                String ctx = (df.getBuildContext() != null && !df.getBuildContext().isBlank()) ? df.getBuildContext() : ".";
                String dfName = (df.getFilename() != null && !df.getFilename().isBlank()) ? df.getFilename() : "Dockerfile";
                servicesYaml.append(String.format("""
                          %s:
                            build:
                              context: %s
                              dockerfile: %s
                        """, svc, ctx, dfName));
            }
        } else {
            String baseSvc = (detection.getRepoName() != null ? detection.getRepoName() : "app")
                    .toLowerCase().replaceAll("[^a-z0-9_-]", "-");
            svcNames.add(baseSvc);
            servicesYaml.append(String.format("""
                      %s:
                        build:
                          context: .
                          dockerfile: Dockerfile
                    """, baseSvc));
        }

        String yaml = "# AI Generated — Not Present in Repository\nservices:\n" + servicesYaml + "\nnetworks:\n  default:\n    name: app-network\n";
        return DetectedConfigFileDto.builder()
                .filename("compose.yaml")
                .path("compose.yaml")
                .fileType("DOCKER_COMPOSE")
                .serviceName("root")
                .source("AI_GENERATED")
                .content(yaml)
                .compatibilityNote("Generated multi-service Compose definition from detected services: " + String.join(", ", svcNames))
                .parsedServices(svcNames)
                .build();
    }

    private static String wrapInProjectDir(String step, String projectRoot) {
        if (projectRoot == null || projectRoot.isBlank() || ".".equals(projectRoot.trim())) {
            return step;
        }
        return String.format("dir('%s') {\n          %s\n        }", escapeSingleQuotes(projectRoot.trim()), step);
    }

    private static String safe(String s) {
        return s != null ? s.trim() : "";
    }

    private static String escapeSingleQuotes(String s) {
        return s.replace("'", "\\'");
    }
}
