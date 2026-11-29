package com.platform.cicd.pipeline;

import com.platform.cicd.jenkins.JenkinsPipelineXmlGenerator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class CiCdConfigGeneratorAndValidationTest {

    private final CiCdConfigGeneratorService generator = new CiCdConfigGeneratorService();
    private final CiCdConfigValidationService validator = new CiCdConfigValidationService();

    @Test
    @DisplayName("Should generate valid multi-stage Dockerfile for Java Spring Boot and React")
    void testGenerateDockerfiles() {
        ProjectDetectionResponse spring = ProjectDetectionResponse.builder()
                .detectedTechnology("JAVA_SPRING_MAVEN")
                .technologyLabel("Java / Spring Boot (Maven)")
                .build();
        DetectedConfigFileDto springDf = generator.generateDockerfile(spring);
        assertEquals("AI_GENERATED", springDf.getSource());
        assertTrue(springDf.getContent().contains("FROM maven:3.9-eclipse-temurin-21"));
        assertTrue(validator.validate("DOCKERFILE", springDf.getContent()).isValid());

        ProjectDetectionResponse react = ProjectDetectionResponse.builder()
                .detectedTechnology("NODE_REACT")
                .technologyLabel("React / Vite / Node.js")
                .build();
        DetectedConfigFileDto reactDf = generator.generateDockerfile(react);
        assertEquals("AI_GENERATED", reactDf.getSource());
        assertTrue(reactDf.getContent().contains("FROM nginx:alpine"));
        assertTrue(validator.validate("DOCKERFILE", reactDf.getContent()).isValid());
    }

    @Test
    @DisplayName("Should generate valid Jenkinsfile and mark Compose NOT_REQUIRED for single service")
    void testGenerateJenkinsfileAndSingleServiceCompose() {
        ProjectDetectionResponse detection = ProjectDetectionResponse.builder()
                .repoName("order-svc")
                .defaultBranch("develop")
                .selectedBranch("develop")
                .branchesLive(true)
                .branchStatus("SUCCESS")
                .detectedTechnology("JAVA_SPRING_MAVEN")
                .detectedTechnologies(List.of("JAVA_SPRING_MAVEN"))
                .suggestedInstallCommand("mvn dependency:resolve")
                .suggestedBuildCommand("mvn clean package -DskipTests")
                .suggestedTestCommand("mvn test")
                .suggestedDockerImageName("kgopi122/order-svc")
                .suggestedDockerImageTag("latest")
                .build();

        DetectedConfigFileDto df = generator.generateDockerfile(detection);
        DetectedConfigFileDto jf = generator.generateJenkinsfile(detection, List.of(df));
        assertEquals("AI_GENERATED", jf.getSource());
        assertTrue(jf.getContent().contains("stage('Checkout')"));
        assertTrue(jf.getContent().contains("git branch: 'develop'"));
        assertFalse(jf.getContent().contains("DOCKER_BUILDKIT=1"));
        assertTrue(jf.getContent().contains("stage('Docker Build')"));
        assertTrue(validator.validate("JENKINSFILE", jf.getContent()).isValid());

        DetectedConfigFileDto compose = generator.generateCompose(detection, List.of(df));
        assertEquals("NOT_REQUIRED", compose.getSource());
    }

    @Test
    @DisplayName("Should generate multi-service Compose when multiple services are detected")
    void testGenerateMultiServiceCompose() {
        ProjectDetectionResponse detection = ProjectDetectionResponse.builder()
                .repoName("ecommerce")
                .detectedTechnologies(List.of("JAVA_SPRING_MAVEN", "NODE_REACT"))
                .build();

        List<DetectedConfigFileDto> dfs = List.of(
                DetectedConfigFileDto.builder().filename("Dockerfile").path("services/api/Dockerfile").serviceName("api").buildContext("services/api").build(),
                DetectedConfigFileDto.builder().filename("Dockerfile").path("services/web/Dockerfile").serviceName("web").buildContext("services/web").build()
        );

        DetectedConfigFileDto compose = generator.generateCompose(detection, dfs);
        assertEquals("AI_GENERATED", compose.getSource());
        assertTrue(compose.getContent().contains("api:"));
        assertTrue(compose.getContent().contains("web:"));
        assertTrue(validator.validate("DOCKER_COMPOSE", compose.getContent()).isValid());
    }

    @Test
    @DisplayName("Should return line-numbered errors for invalid Jenkinsfile, Dockerfile, and Compose")
    void testLineNumberedValidationErrors() {
        ConfigValidationResult badJf = validator.validate("JENKINSFILE", "pipeline {\n  stages {\n}");
        assertFalse(badJf.isValid());
        assertFalse(badJf.getErrors().isEmpty());

        ConfigValidationResult badDf = validator.validate("DOCKERFILE", "RUN echo hello\nENV API_KEY='secret12345'\n");
        assertFalse(badDf.isValid());
        assertTrue(badDf.getErrors().stream().anyMatch(e -> e.getLine() == 2 && e.getMessage().contains("secrets")));

        ConfigValidationResult badYaml = validator.validate("DOCKER_COMPOSE", "services:\n  api:\n    ports: [\n");
        assertFalse(badYaml.isValid());
        assertNotNull(badYaml.getErrors().get(0).getLine());
    }

    @Test
    @DisplayName("Should analyze cross-file relationships and detect missing Dockerfile references")
    void testRelationshipAnalysis() {
        DetectedConfigFileDto cf = DetectedConfigFileDto.builder()
                .path("compose.yaml")
                .source("DETECTED")
                .content("services:\n  api:\n    build: ./services/api\n  redis:\n    image: redis:7\n")
                .build();

        ConfigRelationshipReport report = validator.analyzeRelationships(
                List.of("compose.yaml", "services/api/pom.xml"),
                List.of(),
                List.of(),
                List.of(cf)
        );
        assertTrue(report.getRelationships().stream().anyMatch(r -> r.contains("prebuilt image 'redis:7'")));
        assertTrue(report.getFindings().stream().anyMatch(f -> f.contains("services/api/Dockerfile")));
    }

    @Test
    @DisplayName("JenkinsPipelineXmlGenerator should honor DETECTED Jenkinsfile path and AI_GENERATED script")
    void testJenkinsXmlRespectsDetectedVsGenerated() {
        Pipeline detectedPipeline = Pipeline.builder()
                .name("repo-jf")
                .branch("main")
                .jenkinsfileSource("DETECTED")
                .jenkinsfilePath("services/api/Jenkinsfile")
                .build();

        String scmXml = JenkinsPipelineXmlGenerator.generateConfiguredPipelineXml(detectedPipeline, "https://github.com/owner/repo.git");
        assertTrue(scmXml.contains("CpsScmFlowDefinition"));
        assertTrue(scmXml.contains("<scriptPath>services/api/Jenkinsfile</scriptPath>"));

        Pipeline aiPipeline = Pipeline.builder()
                .name("ai-jf")
                .branch("main")
                .jenkinsfileSource("AI_GENERATED")
                .jenkinsfileContent("pipeline { agent any; stages { stage('Build') { steps { sh 'mvn test' } } } }")
                .build();

        String cpsXml = JenkinsPipelineXmlGenerator.generateConfiguredPipelineXml(aiPipeline, "https://github.com/owner/repo.git");
        assertTrue(cpsXml.contains("CpsFlowDefinition"));
        assertTrue(cpsXml.contains("mvn test"));
    }
}
