package com.platform.cicd.jenkins;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.pipeline.PipelineRepository;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class JenkinsJobProvisioningTest {

    @Mock private JenkinsApiClient jenkinsApiClient;
    @Mock private BuildRepository buildRepository;
    @Mock private JenkinsJobRepository jenkinsJobRepository;
    @Mock private JenkinsRecoveryService jenkinsRecoveryService;
    @Mock private JenkinsBuildStateManager jenkinsBuildStateManager;
    @Mock private PipelineRepository pipelineRepository;

    private JenkinsService jenkinsService;

    @BeforeEach
    void setUp() {
        jenkinsService = new JenkinsService(
                jenkinsApiClient,
                buildRepository,
                jenkinsJobRepository,
                jenkinsRecoveryService,
                jenkinsBuildStateManager
        );
        jenkinsService.setPipelineRepository(pipelineRepository);
    }

    private Repository sampleRepo() {
        User user = User.builder().id(70L).username("dev").email("dev@example.com").build();
        return Repository.builder()
                .id(113L)
                .user(user)
                .fullName("kgopi122/Ecommerce-Micro-Services-Application")
                .cloneUrl("https://github.com/kgopi122/Ecommerce-Micro-Services-Application.git")
                .defaultBranch("main")
                .build();
    }

    private Pipeline samplePipeline(Repository repo, String source, String path, String content) {
        return Pipeline.builder()
                .id(4L)
                .user(repo.getUser())
                .repository(repo)
                .name("ecom-ci")
                .branch("main")
                .jenkinsfileSource(source)
                .jenkinsfilePath(path)
                .jenkinsfileContent(content)
                .build();
    }

    @Test
    @DisplayName("Missing Jenkins job is automatically created and triggered without failing")
    void triggerProvisionsMissingJobAndTriggersBuild() {
        Repository repo = sampleRepo();
        Pipeline pipeline = samplePipeline(repo, "AI_GENERATED", "Jenkinsfile",
                "pipeline { agent any stages { stage('Build') { steps { echo 'ok' } } } }");
        Build claimed = Build.builder().id(501L).buildNumber(1).user(repo.getUser()).repository(repo).pipeline(pipeline).status(BuildStatus.TRIGGERING).build();
        Build queued = Build.builder().id(501L).buildNumber(1).user(repo.getUser()).repository(repo).pipeline(pipeline).status(BuildStatus.QUEUED).jenkinsQueueId(99L).jenkinsQueueUrl("http://localhost:8080/queue/item/99/").build();

        when(jenkinsBuildStateManager.claimBuildForTrigger(70L, 501L)).thenReturn(claimed);
        when(jenkinsJobRepository.findByRepositoryIdAndRepositoryUserIdAndJobType(113L, 70L, "DEFAULT"))
                .thenReturn(Optional.of(JenkinsJob.builder().id(1L).repository(repo).jobType("DEFAULT").jobName("cicd_u70_r113_pipeline4").build()));
        when(jenkinsApiClient.jobExists("cicd_u70_r113_pipeline4")).thenReturn(false);
        when(jenkinsApiClient.triggerBuildWithParameters(eq("cicd_u70_r113_pipeline4"), anyMap()))
                .thenReturn("http://localhost:8080/queue/item/99/");
        when(jenkinsApiClient.extractQueueId("http://localhost:8080/queue/item/99/")).thenReturn(99L);
        when(jenkinsBuildStateManager.recordTriggerSuccess(501L, "http://localhost:8080/queue/item/99/", 99L)).thenReturn(queued);

        Build result = jenkinsService.triggerPlatformBuild(70L, 501L, Map.of());
        assertEquals(BuildStatus.QUEUED, result.getStatus());
        verify(jenkinsApiClient).createJob(eq("cicd_u70_r113_pipeline4"), argThat(xml -> xml.contains("CpsFlowDefinition")));
        verify(jenkinsApiClient).triggerBuildWithParameters(eq("cicd_u70_r113_pipeline4"), anyMap());
    }

    @Test
    @DisplayName("Existing job for matching repository is verified and updated with approved Jenkinsfile")
    void existingMatchingJobVerifiedAndUpdated() {
        Repository repo = sampleRepo();
        Pipeline pipeline = samplePipeline(repo, "DETECTED", "services/Jenkinsfile", null);
        String existingXml = "<flow-definition><scm><userRemoteConfigs><hudson.plugins.git.UserRemoteConfig><url>https://github.com/kgopi122/Ecommerce-Micro-Services-Application.git</url></hudson.plugins.git.UserRemoteConfig></userRemoteConfigs></scm></flow-definition>";

        when(jenkinsApiClient.jobExists("cicd_u70_r113_pipeline4")).thenReturn(true);
        when(jenkinsApiClient.getJobConfigXml("cicd_u70_r113_pipeline4")).thenReturn(existingXml);

        jenkinsService.ensurePipelineJobProvisioned(70L, pipeline, repo, "cicd_u70_r113_pipeline4");
        verify(jenkinsApiClient, never()).createJob(anyString(), anyString());
        verify(jenkinsApiClient).updateJob(eq("cicd_u70_r113_pipeline4"), argThat(xml -> xml.contains("services/Jenkinsfile")));
    }

    @Test
    @DisplayName("Existing job belonging to an unrelated repository throws ResourceConflictException without overwriting")
    void existingUnrelatedJobThrowsConflictWithoutOverwriting() {
        Repository repo = sampleRepo();
        Pipeline pipeline = samplePipeline(repo, "DETECTED", "Jenkinsfile", null);
        String unrelatedXml = "<flow-definition><scm><userRemoteConfigs><hudson.plugins.git.UserRemoteConfig><url>https://github.com/other/unrelated-repo.git</url></hudson.plugins.git.UserRemoteConfig></userRemoteConfigs></scm></flow-definition>";

        when(jenkinsApiClient.jobExists("cicd_u70_r113_pipeline4")).thenReturn(true);
        when(jenkinsApiClient.getJobConfigXml("cicd_u70_r113_pipeline4")).thenReturn(unrelatedXml);

        assertThrows(ResourceConflictException.class,
                () -> jenkinsService.ensurePipelineJobProvisioned(70L, pipeline, repo, "cicd_u70_r113_pipeline4"));
        verify(jenkinsApiClient, never()).updateJob(anyString(), anyString());
    }

    @Test
    @DisplayName("Authentication or job creation failure records trigger failure and never triggers nonexistent job")
    void jobCreationFailureRecordsFailureAndDoesNotTrigger() {
        Repository repo = sampleRepo();
        Pipeline pipeline = samplePipeline(repo, "DETECTED", "Jenkinsfile", null);
        Build claimed = Build.builder().id(502L).buildNumber(2).user(repo.getUser()).repository(repo).pipeline(pipeline).status(BuildStatus.TRIGGERING).build();

        when(jenkinsBuildStateManager.claimBuildForTrigger(70L, 502L)).thenReturn(claimed);
        when(jenkinsJobRepository.findByRepositoryIdAndRepositoryUserIdAndJobType(113L, 70L, "DEFAULT")).thenReturn(Optional.empty());
        when(jenkinsJobRepository.findByRepositoryIdAndRepositoryUserIdAndJobType(113L, 70L, "PIPELINE")).thenReturn(Optional.empty());
        when(jenkinsApiClient.jobExists("cicd_u70_r113_pipeline")).thenThrow(
                new JenkinsAuthenticationException("Authentication failed for Jenkins controller at: http://localhost:8080"));

        assertThrows(JenkinsAuthenticationException.class,
                () -> jenkinsService.triggerPlatformBuild(70L, 502L, Map.of()));
        verify(jenkinsBuildStateManager).recordTriggerFailure(eq(502L), contains("http://localhost:8080"));
        verify(jenkinsApiClient, never()).triggerBuildWithParameters(anyString(), anyMap());
    }

    @Test
    @DisplayName("JenkinsConfiguration defaults to port 8080")
    void jenkinsConfigurationDefaultsTo8080() {
        JenkinsConfiguration config = new JenkinsConfiguration();
        assertEquals("http://localhost:8080", config.getCleanBaseUrl());
    }

    @Test
    @DisplayName("Inline Pipeline jobs replace checkout scm with explicit git checkout for public and private repos")
    void inlinePipelineUsesExplicitGitCheckoutAndNeverCheckoutScm() {
        Repository publicRepo = sampleRepo();
        publicRepo.setIsPrivate(false);
        Pipeline publicPipeline = samplePipeline(publicRepo, "AI_GENERATED", "Jenkinsfile",
                "pipeline { agent any stages { stage('Checkout') { steps { checkout scm } } } }");

        String publicXml = JenkinsPipelineXmlGenerator.generateConfiguredPipelineXml(
                publicPipeline, publicRepo.getCloneUrl());
        assertTrue(publicXml.contains("CpsFlowDefinition"));
        assertFalse(publicXml.contains("checkout scm"));
        assertTrue(publicXml.contains("git branch: &apos;main&apos;, url: &apos;https://github.com/kgopi122/Ecommerce-Micro-Services-Application.git&apos;"));

        Repository privateRepo = sampleRepo();
        privateRepo.setIsPrivate(true);
        Pipeline privatePipeline = samplePipeline(privateRepo, "CUSTOM", "Jenkinsfile",
                "pipeline { agent any stages { stage('Checkout') { steps { checkout scm } } } }");

        String privateXml = JenkinsPipelineXmlGenerator.generateConfiguredPipelineXml(
                privatePipeline, privateRepo.getCloneUrl());
        assertTrue(privateXml.contains("CpsFlowDefinition"));
        assertFalse(privateXml.contains("checkout scm"));
        assertTrue(privateXml.contains("credentialsId: &apos;github-credentials&apos;"));
    }

    @Test
    @DisplayName("Detected Jenkinsfile uses CpsScmFlowDefinition with GitSCM and scriptPath")
    void detectedJenkinsfileUsesCpsScmFlowDefinition() {
        Repository repo = sampleRepo();
        Pipeline detectedPipeline = samplePipeline(repo, "DETECTED", "services/Jenkinsfile", null);
        String xml = JenkinsPipelineXmlGenerator.generateConfiguredPipelineXml(detectedPipeline, repo.getCloneUrl());
        assertTrue(xml.contains("CpsScmFlowDefinition"));
        assertTrue(xml.contains("<scriptPath>services/Jenkinsfile</scriptPath>"));
        assertTrue(xml.contains("https://github.com/kgopi122/Ecommerce-Micro-Services-Application.git"));
    }
}
