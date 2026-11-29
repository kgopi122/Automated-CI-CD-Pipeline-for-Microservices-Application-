package com.platform.cicd.pipeline;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.orchestration.BuildStageExecutionCoordinator;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.deployment.Deployment;
import com.platform.cicd.deployment.DeploymentApprovalStatus;
import com.platform.cicd.deployment.DeploymentRepository;
import com.platform.cicd.deployment.DeploymentService;
import com.platform.cicd.deployment.DeploymentStatus;
import com.platform.cicd.github.GithubRepositoryService;
import com.platform.cicd.jenkins.JenkinsPipelineXmlGenerator;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.repository.RepositoryRepository;
import com.platform.cicd.user.User;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ProjectDetectionAndPipelineTest {

    private final ProjectDetectionService detectionService = new ProjectDetectionService();

    @Mock
    private PipelineRepository pipelineRepository;
    @Mock
    private RepositoryRepository repositoryRepository;
    @Mock
    private GithubRepositoryService githubRepositoryService;
    @Mock
    private DeploymentRepository deploymentRepository;
    @Mock
    private BuildRepository buildRepository;

    @Test
    @DisplayName("Should detect Java Spring Boot Maven project")
    void testDetectMavenSpringBoot() {
        ProjectDetectionResponse res = detectionService.detect(
                List.of("pom.xml", "Dockerfile", "README.md"),
                "<artifactId>spring-boot-starter-web</artifactId>",
                null,
                "owner/spring-app",
                "main"
        );
        assertEquals("JAVA_SPRING_MAVEN", res.getDetectedTechnology());
        assertEquals("mvn clean package -DskipTests", res.getSuggestedBuildCommand());
        assertEquals("mvn test", res.getSuggestedTestCommand());
        assertTrue(res.getHasDockerfile());
    }

    @Test
    @DisplayName("Should detect Gradle Java project")
    void testDetectGradle() {
        ProjectDetectionResponse res = detectionService.detect(
                List.of("build.gradle"), null, null, "owner/gradle-app", "main"
        );
        assertEquals("JAVA_GRADLE", res.getDetectedTechnology());
        assertEquals("./gradlew build -x test", res.getSuggestedBuildCommand());
        assertEquals("./gradlew test", res.getSuggestedTestCommand());
    }

    @Test
    @DisplayName("Should detect React / Node.js project with actual scripts")
    void testDetectReactNode() {
        ProjectDetectionResponse res = detectionService.detect(
                List.of("package.json", "vite.config.js"),
                null,
                "{\"dependencies\":{\"react\":\"^18.0.0\"},\"scripts\":{\"build\":\"vite build\",\"test\":\"vitest\"}}",
                "owner/react-ui",
                "main"
        );
        assertEquals("NODE_REACT", res.getDetectedTechnology());
        assertEquals("npm ci", res.getSuggestedInstallCommand());
        assertEquals("npm run build", res.getSuggestedBuildCommand());
        assertEquals("npm test -- --watchAll=false", res.getSuggestedTestCommand());
        assertFalse(res.getHasDockerfile());
        assertEquals("", res.getSuggestedDockerfilePath());
    }

    @Test
    @DisplayName("Should NOT invent test command when package.json lacks real test script")
    void testNodeWithoutTestScriptDoesNotInventTestCommand() {
        ProjectDetectionResponse res = detectionService.detect(
                List.of("package.json", "next.config.js"),
                Map.of("package.json", "{\"dependencies\":{\"next\":\"14.0.0\"},\"scripts\":{\"build\":\"next build\",\"test\":\"echo \\\"Error: no test specified\\\" && exit 1\"}}"),
                "owner/next-app",
                "main"
        );
        assertEquals("NODE_NEXT", res.getDetectedTechnology());
        assertEquals("npm run build", res.getSuggestedBuildCommand());
        assertEquals("", res.getSuggestedTestCommand());
        assertFalse(res.getHasDockerfile());
    }

    @Test
    @DisplayName("Should detect Python project with pytest")
    void testDetectPython() {
        ProjectDetectionResponse res = detectionService.detect(
                List.of("requirements.txt", "tests/test_app.py"),
                Map.of("requirements.txt", "fastapi==0.110.0\npytest==8.0.0\n"),
                "owner/py-api",
                "main"
        );
        assertEquals("PYTHON", res.getDetectedTechnology());
        assertEquals("pip install -r requirements.txt", res.getSuggestedInstallCommand());
        assertEquals("pytest", res.getSuggestedTestCommand());
    }

    @Test
    @DisplayName("Should NOT invent pytest when Python project has no test framework")
    void testPythonWithoutTestsDoesNotInventPytest() {
        ProjectDetectionResponse res = detectionService.detect(
                List.of("requirements.txt", "app.py"),
                Map.of("requirements.txt", "flask==3.0.0\n"),
                "owner/py-simple",
                "main"
        );
        assertEquals("PYTHON", res.getDetectedTechnology());
        assertEquals("", res.getSuggestedTestCommand());
    }

    @Test
    @DisplayName("Should detect Go and Rust projects")
    void testDetectGoAndRust() {
        ProjectDetectionResponse goRes = detectionService.detect(
                List.of("go.mod", "main.go", "main_test.go"), Map.of(), "owner/go-svc", "main"
        );
        assertEquals("GO", goRes.getDetectedTechnology());
        assertEquals("go build ./...", goRes.getSuggestedBuildCommand());
        assertEquals("go test ./...", goRes.getSuggestedTestCommand());

        ProjectDetectionResponse rustRes = detectionService.detect(
                List.of("Cargo.toml", "src/main.rs"), Map.of(), "owner/rust-svc", "main"
        );
        assertEquals("RUST", rustRes.getDetectedTechnology());
        assertEquals("cargo build --release", rustRes.getSuggestedBuildCommand());
        assertEquals("cargo test", rustRes.getSuggestedTestCommand());
    }

    @Test
    @DisplayName("Should detect monorepo / multi-technology ambiguity and subdirectory Dockerfile")
    void testMonorepoMultiTechDetection() {
        ProjectDetectionResponse res = detectionService.detect(
                List.of("services/api/pom.xml", "services/api/Dockerfile", "services/web/package.json"),
                Map.of(
                        "services/api/pom.xml", "<artifactId>spring-boot-starter-web</artifactId>",
                        "services/web/package.json", "{\"dependencies\":{\"react\":\"^18.0.0\"}}"
                ),
                "kgopi122/Ecommerce-Micro-Services-Application",
                "main"
        );
        assertTrue(res.getAmbiguous());
        assertEquals("MEDIUM", res.getConfidence());
        assertTrue(res.getDetectedTechnologies().contains("JAVA_SPRING_MAVEN"));
        assertTrue(res.getDetectedTechnologies().contains("NODE_REACT"));
        assertTrue(res.getHasDockerfile());
        assertEquals("services/api/Dockerfile", res.getSuggestedDockerfilePath());
        assertEquals("services/api", res.getSuggestedDockerBuildContext());
        assertEquals("kgopi122/ecommerce-micro-services-application", res.getSuggestedDockerImageName());
    }

    @Test
    @DisplayName("Should reject shell injection characters and path traversal")
    void testCommandAndPathValidation() {
        assertThrows(IllegalArgumentException.class,
                () -> ProjectDetectionService.validateCommand("Build", "mvn clean && rm -rf /"));
        assertThrows(IllegalArgumentException.class,
                () -> ProjectDetectionService.validateCommand("Test", "npm test; curl evil.com"));
        assertThrows(IllegalArgumentException.class,
                () -> ProjectDetectionService.validateDockerfilePath("../../etc/passwd"));
    }

    @Test
    @DisplayName("Should internally link unlinked GitHub repository during pipeline creation")
    void testCreateConfiguredPipelineWithInternalRepoRegistration() {
        PipelineService service = new PipelineService(pipelineRepository, repositoryRepository);
        ReflectionTestUtils.setField(service, "githubRepositoryService", githubRepositoryService);

        User user = User.builder().id(10L).username("dev").build();
        Repository linkedRepo = Repository.builder()
                .id(55L)
                .user(user)
                .githubRepoId(999L)
                .fullName("dev/my-service")
                .defaultBranch("main")
                .build();

        when(githubRepositoryService.ensureRepositoryLinked(10L, 999L, null)).thenReturn(linkedRepo);
        when(pipelineRepository.save(any(Pipeline.class))).thenAnswer(inv -> {
            Pipeline p = inv.getArgument(0);
            p.setId(77L);
            return p;
        });

        CreatePipelineRequest req = CreatePipelineRequest.builder()
                .githubRepoId(999L)
                .name("my-service-ci")
                .triggerType(PipelineTriggerType.PUSH)
                .branch("main")
                .detectedTechnology("JAVA_SPRING_MAVEN")
                .buildCommand("mvn clean package -DskipTests")
                .testCommand("mvn test")
                .dockerImageName("dev/my-service")
                .dockerImageTag("v1")
                .build();

        Pipeline created = service.createConfiguredPipeline(10L, req);

        assertEquals(77L, created.getId());
        assertEquals(55L, created.getRepository().getId());
        assertEquals("JAVA_SPRING_MAVEN", created.getDetectedTechnology());
        verify(githubRepositoryService).ensureRepositoryLinked(10L, 999L, null);
    }

    @Test
    @DisplayName("Should generate configured Jenkins XML and stage list matching pipeline configuration")
    void testJenkinsXmlAndConfiguredStages() {
        Pipeline pipeline = Pipeline.builder()
                .name("demo-ci")
                .branch("main")
                .detectedTechnology("JAVA_MAVEN")
                .installCommand("mvn dependency:resolve")
                .buildCommand("mvn package")
                .testCommand("mvn test")
                .dockerImageName("demo/app")
                .dockerImageTag("latest")
                .requireApproval(true)
                .autoDeployEnabled(false)
                .build();

        String xml = JenkinsPipelineXmlGenerator.generateConfiguredPipelineXml(pipeline, "https://github.com/demo/app.git");
        assertTrue(xml.contains("Source Checkout"));
        assertTrue(xml.contains("Dependency Installation"));
        assertTrue(xml.contains("Docker Image Build"));
        assertTrue(xml.contains("PLATFORM_BUILD_ID"));

        List<String> stages = BuildStageExecutionCoordinator.resolveConfiguredStageNames(pipeline);
        assertEquals(List.of(
                "Source Checkout",
                "Dependency Installation",
                "Build",
                "Automated Testing",
                "Docker Build",
                "Image Validation",
                "Deployment Approval"
        ), stages);
    }

    @Test
    @DisplayName("Should enforce explicit deployment approval before redeploying")
    void testDeploymentApprovalEnforcement() {
        DeploymentService deploymentService = new DeploymentService(deploymentRepository, buildRepository, repositoryRepository);
        Deployment pending = Deployment.builder()
                .id(5L)
                .status(DeploymentStatus.STARTING)
                .approvalStatus(DeploymentApprovalStatus.PENDING)
                .build();

        when(deploymentRepository.findByIdAndUserId(5L, 1L)).thenReturn(Optional.of(pending));
        when(deploymentRepository.save(any(Deployment.class))).thenAnswer(inv -> inv.getArgument(0));

        assertThrows(ResourceConflictException.class, () -> deploymentService.redeploy(1L, 5L, 99L));

        Deployment approved = deploymentService.approveDeployment(1L, 5L, "LGTM");
        assertEquals(DeploymentApprovalStatus.APPROVED, approved.getApprovalStatus());
        assertEquals(1L, approved.getApprovedBy());
    }
}

