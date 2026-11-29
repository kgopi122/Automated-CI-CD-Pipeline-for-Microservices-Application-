package com.platform.cicd.github;

import com.platform.cicd.auth.GithubAccountService;
import com.platform.cicd.jenkins.JenkinsPipelineXmlGenerator;
import com.platform.cicd.pipeline.CreatePipelineRequest;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.pipeline.PipelineService;
import com.platform.cicd.pipeline.ProjectDetectionResponse;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.repository.RepositoryRepository;
import com.platform.cicd.repository.RepositoryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.BadCredentialsException;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RepositoryConfigDetectionAndAuthTest {

    @Mock private GithubApiClient githubApiClient;
    @Mock private RepositoryService repositoryService;
    @Mock private RepositoryRepository repositoryRepository;
    @Mock private GithubAppService githubAppService;
    @Mock private GithubAccountService githubAccountService;

    private GithubRepositoryService service;

    @BeforeEach
    void setUp() {
        service = new GithubRepositoryService(
                githubApiClient,
                repositoryService,
                repositoryRepository,
                githubAppService,
                githubAccountService
        );
    }

    private GithubRepoDto repoDto(long id, String owner, String name, boolean isPrivate) {
        return GithubRepoDto.builder()
                .id(id)
                .ownerName(owner)
                .name(name)
                .fullName(owner + "/" + name)
                .defaultBranch("main")
                .isPrivate(isPrivate)
                .cloneUrl("https://github.com/" + owner + "/" + name + ".git")
                .build();
    }

    private void stubValidOAuth(long repoId, GithubRepoDto repo) {
        when(githubAccountService.hasConnectedAccount(1L)).thenReturn(true);
        when(githubAccountService.getDecryptedAccessToken(1L)).thenReturn("gho_valid");
        when(githubApiClient.hasRepositoryAccess("gho_valid", repoId)).thenReturn(true);
        when(githubApiClient.getRepositoryById("gho_valid", repoId)).thenReturn(repo);
        when(githubApiClient.getRepositoryBranches("gho_valid", repo.getOwnerName(), repo.getName()))
                .thenReturn(List.of("main"));
    }

    @Test
    @DisplayName("1. Repository with a root Jenkinsfile")
    void rootJenkinsfileDetected() {
        GithubRepoDto repo = repoDto(101L, "kgopi122", "app", false);
        stubValidOAuth(101L, repo);
        when(githubApiClient.getRepositoryTreePaths("gho_valid", "kgopi122", "app", "main"))
                .thenReturn(List.of("Jenkinsfile", "pom.xml"));
        when(githubApiClient.getRepositoryFileContent("gho_valid", "kgopi122", "app", "pom.xml", "main"))
                .thenReturn(Optional.of("<project><dependencies><dependency>spring-boot</dependency></dependencies></project>"));
        when(githubApiClient.getRepositoryFileContent("gho_valid", "kgopi122", "app", "Jenkinsfile", "main"))
                .thenReturn(Optional.of("pipeline { agent any stages { stage('Build') { steps { sh 'mvn clean package' } } } }"));

        ProjectDetectionResponse res = service.detectProjectStack(1L, 101L, "main");
        assertTrue(res.getLiveInspectionSucceeded());
        assertEquals(1, res.getJenkinsfiles().size());
        assertEquals("DETECTED", res.getJenkinsfiles().get(0).getSource());
        assertEquals("Jenkinsfile", res.getJenkinsfiles().get(0).getPath());
        assertTrue(res.getJenkinsfiles().get(0).getContent().contains("mvn clean package"));
    }

    @Test
    @DisplayName("2. Repository with nested Jenkinsfiles")
    void nestedJenkinsfilesDetected() {
        GithubRepoDto repo = repoDto(102L, "kgopi122", "mono", false);
        stubValidOAuth(102L, repo);
        when(githubApiClient.getRepositoryTreePaths("gho_valid", "kgopi122", "mono", "main"))
                .thenReturn(List.of("api-gateway/Jenkinsfile", "order-service/Jenkinsfile.groovy"));
        when(githubApiClient.getRepositoryFileContent("gho_valid", "kgopi122", "mono", "api-gateway/Jenkinsfile", "main"))
                .thenReturn(Optional.of("pipeline { agent any }"));
        when(githubApiClient.getRepositoryFileContent("gho_valid", "kgopi122", "mono", "order-service/Jenkinsfile.groovy", "main"))
                .thenReturn(Optional.of("pipeline { agent any }"));

        ProjectDetectionResponse res = service.detectProjectStack(1L, 102L, "main");
        assertEquals(2, res.getJenkinsfiles().size());
        assertEquals("api-gateway/Jenkinsfile", res.getJenkinsfiles().get(0).getPath());
        assertEquals("order-service/Jenkinsfile.groovy", res.getJenkinsfiles().get(1).getPath());
        assertEquals("DETECTED", res.getJenkinsfiles().get(0).getSource());
    }

    @Test
    @DisplayName("3. Repository with multiple Dockerfiles")
    void multipleDockerfilesDetected() {
        GithubRepoDto repo = repoDto(103L, "kgopi122", "micro", false);
        stubValidOAuth(103L, repo);
        when(githubApiClient.getRepositoryTreePaths("gho_valid", "kgopi122", "micro", "main"))
                .thenReturn(List.of("api-gateway/Dockerfile", "product-service/Dockerfile.prod", "web/app.Dockerfile"));
        when(githubApiClient.getRepositoryFileContent(eq("gho_valid"), eq("kgopi122"), eq("micro"), anyString(), eq("main")))
                .thenReturn(Optional.of("FROM eclipse-temurin:21-jre"));

        ProjectDetectionResponse res = service.detectProjectStack(1L, 103L, "main");
        assertEquals(3, res.getDockerfiles().size());
        assertTrue(res.getDockerfiles().stream().allMatch(d -> "DETECTED".equals(d.getSource())));
        assertEquals("api-gateway", res.getDockerfiles().get(0).getBuildContext());
    }

    @Test
    @DisplayName("4 & 5. Root and nested Compose files parsed with services")
    void rootAndNestedComposeFilesDetectedAndParsed() {
        GithubRepoDto repo = repoDto(104L, "kgopi122", "micro", false);
        stubValidOAuth(104L, repo);
        when(githubApiClient.getRepositoryTreePaths("gho_valid", "kgopi122", "micro", "main"))
                .thenReturn(List.of("docker-compose.yml", "infra/compose.yaml"));
        when(githubApiClient.getRepositoryFileContent("gho_valid", "kgopi122", "micro", "docker-compose.yml", "main"))
                .thenReturn(Optional.of("services:\n  api-gateway:\n    build: ./api-gateway\n    ports:\n      - \"8080:8080\"\n"));
        when(githubApiClient.getRepositoryFileContent("gho_valid", "kgopi122", "micro", "infra/compose.yaml", "main"))
                .thenReturn(Optional.of("services:\n  redis:\n    image: redis:7\n"));

        ProjectDetectionResponse res = service.detectProjectStack(1L, 104L, "main");
        assertEquals(2, res.getComposeFiles().size());
        assertEquals("DETECTED", res.getComposeFiles().get(0).getSource());
        assertEquals(List.of("api-gateway"), res.getComposeFiles().get(0).getParsedServices());
        assertEquals("./api-gateway", res.getComposeFiles().get(0).getParsedServiceDetails().get(0).getBuildContext());
    }

    @Test
    @DisplayName("6. Compose without Dockerfile generates missing Dockerfile")
    void composeWithoutDockerfile() {
        GithubRepoDto repo = repoDto(105L, "kgopi122", "app", false);
        stubValidOAuth(105L, repo);
        when(githubApiClient.getRepositoryTreePaths("gho_valid", "kgopi122", "app", "main"))
                .thenReturn(List.of("compose.yaml", "pom.xml"));
        when(githubApiClient.getRepositoryFileContent("gho_valid", "kgopi122", "app", "pom.xml", "main"))
                .thenReturn(Optional.of("<project>spring-boot</project>"));
        when(githubApiClient.getRepositoryFileContent("gho_valid", "kgopi122", "app", "compose.yaml", "main"))
                .thenReturn(Optional.of("services:\n  app:\n    build: .\n"));

        ProjectDetectionResponse res = service.detectProjectStack(1L, 105L, "main");
        assertEquals("DETECTED", res.getComposeFiles().get(0).getSource());
        assertEquals("AI_GENERATED", res.getDockerfiles().get(0).getSource());
    }

    @Test
    @DisplayName("7. Dockerfiles without Compose")
    void dockerfilesWithoutCompose() {
        GithubRepoDto repo = repoDto(106L, "kgopi122", "app", false);
        stubValidOAuth(106L, repo);
        when(githubApiClient.getRepositoryTreePaths("gho_valid", "kgopi122", "app", "main"))
                .thenReturn(List.of("Dockerfile", "package.json"));
        when(githubApiClient.getRepositoryFileContent("gho_valid", "kgopi122", "app", "package.json", "main"))
                .thenReturn(Optional.of("{\"scripts\":{\"build\":\"vite build\"}}"));
        when(githubApiClient.getRepositoryFileContent("gho_valid", "kgopi122", "app", "Dockerfile", "main"))
                .thenReturn(Optional.of("FROM node:20-alpine"));

        ProjectDetectionResponse res = service.detectProjectStack(1L, 106L, "main");
        assertEquals("DETECTED", res.getDockerfiles().get(0).getSource());
        assertEquals("NOT_REQUIRED", res.getComposeFiles().get(0).getSource());
    }

    @Test
    @DisplayName("8, 13 & 14. Empty repo generates AI configs labeled AI_GENERATED without overwriting")
    void noConfigsGeneratesLabeledAiConfigs() {
        GithubRepoDto repo = repoDto(107L, "kgopi122", "app", false);
        stubValidOAuth(107L, repo);
        when(githubApiClient.getRepositoryTreePaths("gho_valid", "kgopi122", "app", "main"))
                .thenReturn(List.of("pom.xml"));
        when(githubApiClient.getRepositoryFileContent("gho_valid", "kgopi122", "app", "pom.xml", "main"))
                .thenReturn(Optional.of("<project>spring-boot</project>"));

        ProjectDetectionResponse res = service.detectProjectStack(1L, 107L, "main");
        assertEquals("AI_GENERATED", res.getJenkinsfiles().get(0).getSource());
        assertEquals("AI_GENERATED", res.getDockerfiles().get(0).getSource());
        assertEquals("NOT_REQUIRED", res.getComposeFiles().get(0).getSource());
    }

    @Test
    @DisplayName("9. Microservices repo with nested Maven projects provides service-wise analysis")
    void microservicesNestedMavenServiceWiseAnalysis() {
        GithubRepoDto repo = repoDto(108L, "kgopi122", "Ecommerce-Micro-Services-Application", false);
        stubValidOAuth(108L, repo);
        when(githubApiClient.getRepositoryTreePaths("gho_valid", "kgopi122", "Ecommerce-Micro-Services-Application", "main"))
                .thenReturn(List.of(
                        "api-gateway/pom.xml",
                        "api-gateway/Dockerfile",
                        "product-service/pom.xml",
                        "product-service/Dockerfile",
                        "order-service/pom.xml"
                ));
        when(githubApiClient.getRepositoryFileContent(eq("gho_valid"), eq("kgopi122"), eq("Ecommerce-Micro-Services-Application"), endsWith("pom.xml"), eq("main")))
                .thenReturn(Optional.of("<project>spring-boot</project>"));
        when(githubApiClient.getRepositoryFileContent(eq("gho_valid"), eq("kgopi122"), eq("Ecommerce-Micro-Services-Application"), endsWith("Dockerfile"), eq("main")))
                .thenReturn(Optional.of("FROM eclipse-temurin:21-jre"));

        ProjectDetectionResponse res = service.detectProjectStack(1L, 108L, "main");
        assertNotEquals("Custom / Generic Project", res.getTechnologyLabel());
        assertEquals(3, res.getServices().size());
        assertEquals("api-gateway", res.getServices().get(0).getServiceName());
        assertEquals("JAVA_SPRING_MAVEN", res.getServices().get(0).getTechnology());
        assertEquals("api-gateway/Dockerfile", res.getServices().get(0).getDockerfilePath());
    }

    @Test
    @DisplayName("10 & 11. Expired OAuth token falls back to unauthenticated inspection ONLY for public repos")
    void expiredOAuthPublicRepoInspectsLiveWithoutAuth() {
        Repository linked = Repository.builder()
                .id(10L).githubRepoId(109L).ownerName("kgopi122").repoName("Ecommerce-Micro-Services-Application")
                .fullName("kgopi122/Ecommerce-Micro-Services-Application").defaultBranch("main").isPrivate(false).build();
        when(repositoryRepository.findByUserIdAndGithubRepoId(1L, 109L)).thenReturn(Optional.of(linked));
        when(githubAccountService.hasConnectedAccount(1L)).thenReturn(true);
        when(githubAccountService.getDecryptedAccessToken(1L)).thenReturn("gho_expired");
        when(githubApiClient.hasRepositoryAccess("gho_expired", 109L)).thenReturn(false);
        when(githubApiClient.getRepositoryById("gho_expired", 109L)).thenThrow(new BadCredentialsException("401"));

        GithubRepoDto publicRepo = repoDto(109L, "kgopi122", "Ecommerce-Micro-Services-Application", false);
        when(githubApiClient.getRepositoryById(null, 109L)).thenReturn(publicRepo);
        when(githubApiClient.getRepositoryBranches(null, "kgopi122", "Ecommerce-Micro-Services-Application")).thenReturn(List.of("main"));
        when(githubApiClient.getRepositoryTreePaths(null, "kgopi122", "Ecommerce-Micro-Services-Application", "main"))
                .thenReturn(List.of("api-gateway/pom.xml", "api-gateway/Dockerfile", "docker-compose.yml"));
        when(githubApiClient.getRepositoryFileContent(isNull(), eq("kgopi122"), eq("Ecommerce-Micro-Services-Application"), anyString(), eq("main")))
                .thenReturn(Optional.of("FROM eclipse-temurin:21-jre"));

        ProjectDetectionResponse res = service.detectProjectStack(1L, 109L, "main");
        assertTrue(res.getLiveInspectionSucceeded());
        assertTrue(res.getGithubTokenExpired());
        assertFalse(res.getDockerfiles().isEmpty());
        assertEquals("DETECTED", res.getDockerfiles().get(0).getSource());
    }

    @Test
    @DisplayName("12. Private repository without authorization blocks inspection and never fabricates files")
    void privateRepoWithoutAuthShowsInspectionUnavailable() {
        Repository linked = Repository.builder()
                .id(11L).githubRepoId(110L).ownerName("kgopi122").repoName("private-app")
                .fullName("kgopi122/private-app").defaultBranch("main").isPrivate(true).build();
        when(repositoryRepository.findByUserIdAndGithubRepoId(1L, 110L)).thenReturn(Optional.of(linked));
        when(githubAccountService.hasConnectedAccount(1L)).thenReturn(true);
        when(githubAccountService.getDecryptedAccessToken(1L)).thenReturn("gho_expired");
        when(githubApiClient.hasRepositoryAccess("gho_expired", 110L)).thenReturn(false);
        when(githubApiClient.getRepositoryById("gho_expired", 110L)).thenThrow(new BadCredentialsException("401"));

        ProjectDetectionResponse res = service.detectProjectStack(1L, 110L, "main");
        assertFalse(res.getLiveInspectionSucceeded());
        assertTrue(res.getGithubTokenExpired());
        assertNull(res.getJenkinsfiles());
        assertNull(res.getDockerfiles());
        assertTrue(res.getDetectionWarning().contains("Live repository inspection unavailable"));
    }

    @Test
    @DisplayName("15. Editor changes correctly passed into Jenkins XML build configuration")
    void editorChangesPassedToBuildConfig() {
        Pipeline p = Pipeline.builder()
                .name("ecom-ci")
                .jenkinsfileSource("CUSTOM")
                .jenkinsfilePath("api-gateway/Jenkinsfile")
                .jenkinsfileContent("pipeline { agent any stages { stage('Custom') { steps { echo 'custom' } } } }")
                .build();
        String xml = JenkinsPipelineXmlGenerator.generateConfiguredPipelineXml(
                p, "https://github.com/kgopi122/Ecommerce-Micro-Services-Application.git");
        assertTrue(xml.contains("CpsFlowDefinition"));
        assertTrue(xml.contains("Custom"));
    }
}
