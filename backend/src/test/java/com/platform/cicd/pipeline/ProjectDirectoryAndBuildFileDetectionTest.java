package com.platform.cicd.pipeline;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class ProjectDirectoryAndBuildFileDetectionTest {

    private final ProjectDetectionService detectionService = new ProjectDetectionService();
    private final CiCdConfigGeneratorService configGenerator = new CiCdConfigGeneratorService();

    @Test
    void detectsRootLevelMavenProjectWithoutDirWrapper() {
        ProjectDetectionResponse res = detectionService.detect(
                List.of("pom.xml", "mvnw", "mvnw.cmd", "src/main/java/App.java"),
                Map.of("pom.xml", "<project><dependencies><dependency>spring-boot</dependency></dependencies></project>"),
                "kgopi122/root-app",
                "main"
        );
        res.setSelectedBranch("main");
        res.setBranchesLive(true);
        res.setBranchStatus("SUCCESS");
        res.setExecutionEnvironment("WINDOWS");
        res.setWindowsShell("BAT");

        assertEquals("Maven", res.getBuildSystem());
        assertEquals("pom.xml", res.getBuildFilePath());
        assertEquals(".", res.getProjectRootDirectory());
        assertEquals("SINGLE_MODULE", res.getProjectStructure());
        assertTrue(Boolean.TRUE.equals(res.getWrapperDetected()));

        DetectedConfigFileDto jf = configGenerator.generateJenkinsfile(res, List.of());
        assertTrue(jf.getContent().contains("bat 'mvnw.cmd dependency:resolve'"));
        assertFalse(jf.getContent().contains("dir('.')"));
    }

    @Test
    void detectsNestedMavenProjectAndWrapsStepsInDir() {
        ProjectDetectionResponse res = detectionService.detect(
                List.of("README.md", "backend/pom.xml", "backend/mvnw.cmd", "backend/src/main/java/App.java"),
                Map.of("backend/pom.xml", "<project><artifactId>api</artifactId></project>"),
                "kgopi122/nested-app",
                "main"
        );
        res.setSelectedBranch("main");
        res.setBranchesLive(true);
        res.setBranchStatus("SUCCESS");
        res.setExecutionEnvironment("WINDOWS");
        res.setWindowsShell("BAT");

        assertEquals("Maven", res.getBuildSystem());
        assertEquals("backend/pom.xml", res.getBuildFilePath());
        assertEquals("backend", res.getProjectRootDirectory());
        assertTrue(Boolean.TRUE.equals(res.getWrapperDetected()));

        DetectedConfigFileDto jf = configGenerator.generateJenkinsfile(res, List.of());
        assertTrue(jf.getContent().contains("dir('backend')"));
        assertTrue(jf.getContent().contains("bat 'mvnw.cmd dependency:resolve'"));
    }

    @Test
    void prefersMultiModuleParentPomAndIgnoresExamples() {
        ProjectDetectionResponse res = detectionService.detect(
                List.of(
                        "examples/sample-pom/pom.xml",
                        "platform/pom.xml",
                        "platform/service-a/pom.xml",
                        "platform/service-b/pom.xml"
                ),
                Map.of(
                        "examples/sample-pom/pom.xml", "<project/>",
                        "platform/pom.xml", "<project><modules><module>service-a</module><module>service-b</module></modules></project>",
                        "platform/service-a/pom.xml", "<project/>"
                ),
                "kgopi122/multi-module",
                "main"
        );

        assertEquals("platform/pom.xml", res.getBuildFilePath());
        assertEquals("platform", res.getProjectRootDirectory());
        assertEquals("MULTI_MODULE", res.getProjectStructure());
        assertTrue(res.getSelectionReason().contains("multi-module parent POM"));
    }

    @Test
    void detectsMonorepoMicroservicesAndNestedNodeProject() {
        ProjectDetectionResponse res = detectionService.detect(
                List.of(
                        "services/auth/package.json",
                        "services/orders/package.json"
                ),
                Map.of(
                        "services/auth/package.json", "{\"scripts\":{\"build\":\"tsc\"}}",
                        "services/orders/package.json", "{\"scripts\":{\"build\":\"tsc\"}}"
                ),
                "kgopi122/monorepo",
                "main"
        );
        res.setSelectedBranch("main");
        res.setBranchesLive(true);
        res.setBranchStatus("SUCCESS");
        res.setExecutionEnvironment("LINUX");

        assertEquals("Node.js (npm)", res.getBuildSystem());
        assertEquals("services/auth/package.json", res.getBuildFilePath());
        assertEquals("services/auth", res.getProjectRootDirectory());
        assertEquals("MONOREPO", res.getProjectStructure());

        DetectedConfigFileDto jf = configGenerator.generateJenkinsfile(res, List.of());
        assertTrue(jf.getContent().contains("dir('services/auth')"));
        assertTrue(jf.getContent().contains("sh 'npm ci'"));
    }

    @Test
    void detectsDotnetSolutionInNestedDirectory() {
        ProjectDetectionResponse res = detectionService.detect(
                List.of("src/App.sln", "src/Api/Api.csproj"),
                Map.of(),
                "kgopi122/dotnet-app",
                "main"
        );

        assertEquals("DOTNET", res.getDetectedTechnology());
        assertEquals(".NET SDK", res.getBuildSystem());
        assertEquals("src/App.sln", res.getBuildFilePath());
        assertEquals("src", res.getProjectRootDirectory());
        assertEquals("dotnet restore", res.getSuggestedInstallCommand());
    }

    @Test
    void reportsSearchedBuildFilesWhenNoBuildConfigurationExists() {
        ProjectDetectionResponse res = detectionService.detect(
                List.of("README.md", "docs/architecture.md"),
                Map.of(),
                "kgopi122/docs-only",
                "main"
        );
        res.setSelectedBranch("main");
        res.setBranchesLive(true);
        res.setBranchStatus("SUCCESS");
        res.setExecutionEnvironment("WINDOWS");

        assertEquals("None", res.getBuildSystem());
        assertNull(res.getBuildFilePath());
        assertEquals("NONE", res.getProjectStructure());
        assertNotNull(res.getSearchedBuildFiles());
        assertTrue(res.getSearchedBuildFiles().contains("pom.xml"));

        DetectedConfigFileDto jf = configGenerator.generateJenkinsfile(res, List.of());
        assertEquals("NEEDS_CONFIGURATION", jf.getSource());
        assertTrue(jf.getContent().contains("No supported build configuration found"));
        assertTrue(jf.getContent().contains("pom.xml"));
    }
}
