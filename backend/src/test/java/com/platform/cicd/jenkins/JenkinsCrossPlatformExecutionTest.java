package com.platform.cicd.jenkins;

import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.pipeline.CiCdConfigGeneratorService;
import com.platform.cicd.pipeline.CiCdConfigValidationService;
import com.platform.cicd.pipeline.ConfigValidationResult;
import com.platform.cicd.pipeline.DetectedConfigFileDto;
import com.platform.cicd.pipeline.JenkinsCommandStrategy;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.pipeline.ProjectDetectionResponse;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.user.User;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class JenkinsCrossPlatformExecutionTest {

    private final CiCdConfigGeneratorService generator = new CiCdConfigGeneratorService();
    private final CiCdConfigValidationService validator = new CiCdConfigValidationService();

    @Mock private JenkinsApiClient jenkinsApiClient;
    @Mock private BuildRepository buildRepository;
    @Mock private JenkinsJobRepository jenkinsJobRepository;
    @Mock private JenkinsRecoveryService jenkinsRecoveryService;
    @Mock private JenkinsBuildStateManager jenkinsBuildStateManager;

    private ProjectDetectionResponse baseDetection(String env, String winShell) {
        return ProjectDetectionResponse.builder()
                .fullName("kgopi122/demo-app")
                .cloneUrl("https://github.com/kgopi122/demo-app.git")
                .isPrivate(false)
                .defaultBranch("main")
                .selectedBranch("main")
                .branchesLive(true)
                .branchStatus("SUCCESS")
                .detectedTechnology("JAVA_SPRING_MAVEN")
                .technologyLabel("Java / Spring Boot (Maven)")
                .suggestedInstallCommand("mvn dependency:resolve")
                .suggestedBuildCommand("mvn clean package -DskipTests")
                .suggestedTestCommand("mvn test")
                .suggestedDockerImageName("demo-app")
                .suggestedDockerImageTag("latest")
                .executionEnvironment(env)
                .windowsShell(winShell)
                .detectedFiles(List.of("pom.xml", "mvnw", "mvnw.cmd"))
                .build();
    }

    @Test
    void test1_windowsJenkinsAgentGeneratesBat() {
        DetectedConfigFileDto jf = generator.generateJenkinsfile(baseDetection("WINDOWS", "BAT"), List.of());
        assertEquals("AI_GENERATED", jf.getSource());
        assertTrue(jf.getContent().contains("bat 'mvnw.cmd dependency:resolve'"));
        assertTrue(jf.getContent().contains("bat 'mvnw.cmd clean package -DskipTests'"));
        assertFalse(jf.getContent().contains("sh '"));
    }

    @Test
    void test2_linuxJenkinsAgentGeneratesSh() {
        DetectedConfigFileDto jf = generator.generateJenkinsfile(baseDetection("LINUX", "BAT"), List.of());
        assertEquals("AI_GENERATED", jf.getSource());
        assertTrue(jf.getContent().contains("sh './mvnw dependency:resolve'"));
        assertTrue(jf.getContent().contains("sh './mvnw clean package -DskipTests'"));
        assertFalse(jf.getContent().contains("bat '"));
    }

    @Test
    void test3_powershellExecutionGeneratesPowershell() {
        DetectedConfigFileDto jf = generator.generateJenkinsfile(baseDetection("WINDOWS", "POWERSHELL"), List.of());
        assertTrue(jf.getContent().contains("powershell 'mvnw.cmd dependency:resolve'"));
        assertFalse(jf.getContent().contains("sh '"));
    }

    @Test
    void test4_unknownEnvironmentDoesNotSilentlyGenerateLinuxCommands() {
        DetectedConfigFileDto jf = generator.generateJenkinsfile(baseDetection("UNKNOWN", "BAT"), List.of());
        assertEquals("NEEDS_CONFIGURATION", jf.getSource());
        assertFalse(jf.getContent().contains("sh '"));
        assertThrows(IllegalStateException.class, () ->
                JenkinsCommandStrategy.toJenkinsStep("npm ci", JenkinsExecutionEnvironment.UNKNOWN, JenkinsCommandStrategy.WindowsShell.BAT, List.of()));
    }

    @Test
    void test5_mavenWrapperSelection() {
        String win = JenkinsCommandStrategy.adaptCommandForEnvironment(
                "./mvnw clean package", JenkinsExecutionEnvironment.WINDOWS, List.of("mvnw", "mvnw.cmd"));
        String lin = JenkinsCommandStrategy.adaptCommandForEnvironment(
                "mvnw.cmd clean package", JenkinsExecutionEnvironment.LINUX, List.of("mvnw", "mvnw.cmd"));
        assertEquals("mvnw.cmd clean package", win);
        assertEquals("./mvnw clean package", lin);
    }

    @Test
    void test6_gradleWrapperSelection() {
        String win = JenkinsCommandStrategy.adaptCommandForEnvironment(
                "./gradlew build -x test", JenkinsExecutionEnvironment.WINDOWS, List.of("gradlew", "gradlew.bat"));
        String lin = JenkinsCommandStrategy.adaptCommandForEnvironment(
                "gradlew.bat build -x test", JenkinsExecutionEnvironment.LINUX, List.of("gradlew", "gradlew.bat"));
        assertEquals("gradlew.bat build -x test", win);
        assertEquals("./gradlew build -x test", lin);
    }

    @Test
    void test7_nodeDependencyInstallation() {
        String winStep = JenkinsCommandStrategy.toJenkinsStep(
                "npm ci", JenkinsExecutionEnvironment.WINDOWS, JenkinsCommandStrategy.WindowsShell.BAT, List.of("package.json"));
        String linStep = JenkinsCommandStrategy.toJenkinsStep(
                "npm ci", JenkinsExecutionEnvironment.DOCKER_LINUX, JenkinsCommandStrategy.WindowsShell.BAT, List.of("package.json"));
        assertEquals("bat 'npm ci'", winStep);
        assertEquals("sh 'npm ci'", linStep);
    }

    @Test
    void test8_dockerCommandCompatibility() {
        DetectedConfigFileDto df = DetectedConfigFileDto.builder()
                .path("Dockerfile")
                .buildContext(".")
                .serviceName("root")
                .build();
        DetectedConfigFileDto winJf = generator.generateJenkinsfile(baseDetection("WINDOWS", "BAT"), List.of(df));
        DetectedConfigFileDto linJf = generator.generateJenkinsfile(baseDetection("LINUX", "BAT"), List.of(df));
        assertTrue(winJf.getContent().contains("bat 'docker build -f Dockerfile -t demo-app:latest .'"));
        assertTrue(linJf.getContent().contains("sh 'docker build -f Dockerfile -t demo-app:latest .'"));
    }

    @Test
    void test9_selectedBranchPreservation() {
        ProjectDetectionResponse det = baseDetection("WINDOWS", "BAT");
        det.setSelectedBranch("feature/win-fix");
        DetectedConfigFileDto jf = generator.generateJenkinsfile(det, List.of());
        assertTrue(jf.getContent().contains("git branch: 'feature/win-fix'"));
    }

    @Test
    void test10_existingJenkinsfilePreservation() {
        Repository repo = new Repository();
        repo.setFullName("kgopi122/demo-app");
        Pipeline pipeline = Pipeline.builder()
                .name("demo-ci")
                .branch("main")
                .repository(repo)
                .jenkinsfileSource("DETECTED")
                .jenkinsfilePath("ci/Jenkinsfile")
                .build();
        String xml = JenkinsPipelineXmlGenerator.generateConfiguredPipelineXml(
                pipeline, "https://github.com/kgopi122/demo-app.git",
                JenkinsExecutionEnvironment.WINDOWS, JenkinsCommandStrategy.WindowsShell.BAT);
        assertTrue(xml.contains("<scriptPath>ci/Jenkinsfile</scriptPath>"));
    }

    @Test
    void test11_approvedJenkinsfileMatchesExecutedAndRejectsShOnWindows() {
        User user = new User();
        user.setId(1L);
        Repository repo = new Repository();
        repo.setId(2L);
        repo.setUser(user);
        repo.setFullName("kgopi122/demo-app");

        String approvedWinScript = "pipeline {\n  agent any\n  stages {\n    stage('Build') {\n      steps {\n        bat 'npm ci'\n      }\n    }\n  }\n}";
        Pipeline winPipeline = Pipeline.builder()
                .name("win-pipe")
                .branch("main")
                .repository(repo)
                .jenkinsfileSource("AI_GENERATED")
                .jenkinsfileContent(approvedWinScript)
                .build();

        String xml = JenkinsPipelineXmlGenerator.generateConfiguredPipelineXml(
                winPipeline, "https://github.com/kgopi122/demo-app.git",
                JenkinsExecutionEnvironment.WINDOWS, JenkinsCommandStrategy.WindowsShell.BAT);
        assertTrue(xml.contains("bat &apos;npm ci&apos;") || xml.contains("bat 'npm ci'"));

        ConfigValidationResult invalidWin = validator.validate("JENKINSFILE", "pipeline {\n  stages {\n    stage('A') { steps { sh 'npm ci' } }\n  }\n}", "WINDOWS");
        assertFalse(invalidWin.isValid());

        JenkinsService service = new JenkinsService(
                jenkinsApiClient, buildRepository, jenkinsJobRepository, jenkinsRecoveryService, jenkinsBuildStateManager);
        when(jenkinsApiClient.detectExecutionEnvironment()).thenReturn(
                JenkinsNodeInfo.builder().environment(JenkinsExecutionEnvironment.WINDOWS).nodeName("Built-In Node").build());
        Pipeline badWinPipeline = Pipeline.builder()
                .name("bad-win")
                .branch("main")
                .repository(repo)
                .jenkinsfileContent("pipeline {\n  stages {\n    stage('A') {\n      steps {\n        sh 'npm ci'\n      }\n    }\n  }\n}")
                .build();
        assertThrows(IllegalStateException.class, () ->
                service.ensurePipelineJobProvisioned(1L, badWinPipeline, repo, "job-1"));
    }

    @Test
    void test12_buildKitRemainsDisabledAndOsClassifierWorks() {
        DetectedConfigFileDto df = DetectedConfigFileDto.builder().path("Dockerfile").buildContext(".").serviceName("root").build();
        DetectedConfigFileDto winJf = generator.generateJenkinsfile(baseDetection("WINDOWS", "BAT"), List.of(df));
        assertFalse(winJf.getContent().contains("DOCKER_BUILDKIT=1"));
        assertEquals(JenkinsExecutionEnvironment.WINDOWS, JenkinsApiClient.classifyOsArchitecture("Built-In Node", "Windows (amd64)"));
        assertEquals(JenkinsExecutionEnvironment.DOCKER_LINUX, JenkinsApiClient.classifyOsArchitecture("docker-agent-1", "Linux (amd64)"));
        assertEquals(JenkinsExecutionEnvironment.LINUX, JenkinsApiClient.classifyOsArchitecture("Built-In Node", "Linux (amd64)"));
        assertEquals(JenkinsExecutionEnvironment.UNKNOWN, JenkinsApiClient.classifyOsArchitecture("Built-In Node", null));
    }
}
