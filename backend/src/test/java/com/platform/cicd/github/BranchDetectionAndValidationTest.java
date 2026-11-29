package com.platform.cicd.github;

import com.platform.cicd.auth.GithubAccountService;
import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.jenkins.JenkinsApiClient;
import com.platform.cicd.jenkins.JenkinsBuildStateManager;
import com.platform.cicd.jenkins.JenkinsJob;
import com.platform.cicd.jenkins.JenkinsJobRepository;
import com.platform.cicd.jenkins.JenkinsRecoveryService;
import com.platform.cicd.jenkins.JenkinsService;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.pipeline.PipelineRepository;
import com.platform.cicd.pipeline.ProjectDetectionResponse;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.repository.RepositoryRepository;
import com.platform.cicd.repository.RepositoryService;
import com.platform.cicd.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.BadCredentialsException;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class BranchDetectionAndValidationTest {

    @Mock private GithubApiClient githubApiClient;
    @Mock private RepositoryService repositoryService;
    @Mock private RepositoryRepository repositoryRepository;
    @Mock private GithubAppService githubAppService;
    @Mock private GithubAccountService githubAccountService;

    @Mock private JenkinsApiClient jenkinsApiClient;
    @Mock private BuildRepository buildRepository;
    @Mock private JenkinsJobRepository jenkinsJobRepository;
    @Mock private JenkinsRecoveryService jenkinsRecoveryService;
    @Mock private JenkinsBuildStateManager jenkinsBuildStateManager;
    @Mock private PipelineRepository pipelineRepository;

    private GithubRepositoryService githubRepositoryService;
    private JenkinsService jenkinsService;

    @BeforeEach
    void setUp() {
        githubRepositoryService = new GithubRepositoryService(
                githubApiClient,
                repositoryService,
                repositoryRepository,
                githubAppService,
                githubAccountService
        );
        jenkinsService = new JenkinsService(
                jenkinsApiClient,
                buildRepository,
                jenkinsJobRepository,
                jenkinsRecoveryService,
                jenkinsBuildStateManager
        );
        jenkinsService.setPipelineRepository(pipelineRepository);
        jenkinsService.setGithubRepositoryService(githubRepositoryService);
    }

    private GithubRepoDto repoDto(long id, String owner, String name, String defaultBranch, boolean isPrivate) {
        return GithubRepoDto.builder()
                .id(id)
                .ownerName(owner)
                .name(name)
                .fullName(owner + "/" + name)
                .defaultBranch(defaultBranch)
                .isPrivate(isPrivate)
                .cloneUrl("https://github.com/" + owner + "/" + name + ".git")
                .build();
    }

    private void stubOAuth(long repoId, GithubRepoDto repo, List<String> branches) {
        when(githubAccountService.hasConnectedAccount(1L)).thenReturn(true);
        when(githubAccountService.getDecryptedAccessToken(1L)).thenReturn("gho_valid");
        when(githubApiClient.hasRepositoryAccess("gho_valid", repoId)).thenReturn(true);
        when(githubApiClient.getRepositoryById("gho_valid", repoId)).thenReturn(repo);
        when(githubApiClient.getRepositoryBranches("gho_valid", repo.getOwnerName(), repo.getName())).thenReturn(branches);
    }

    @Test
    @DisplayName("Repository with main branch selects main")
    void repoWithMainBranch() {
        GithubRepoDto repo = repoDto(201L, "kgopi122", "app", "main", false);
        stubOAuth(201L, repo, List.of("main", "feature/ui"));
        when(githubApiClient.getRepositoryTreePaths("gho_valid", "kgopi122", "app", "main")).thenReturn(List.of("pom.xml"));

        ProjectDetectionResponse res = githubRepositoryService.detectProjectStack(1L, 201L, null);
        assertEquals("main", res.getSelectedBranch());
        assertEquals(List.of("main", "feature/ui"), res.getBranches());
        assertTrue(res.getBranchesLive());
        assertNull(res.getBranchValidationMessage());
    }

    @Test
    @DisplayName("Repository with master branch and stale cached main metadata selects master")
    void repoWithMasterAndStaleCachedMain() {
        GithubRepoDto repo = repoDto(202L, "kgopi122", "legacy", "master", false);
        stubOAuth(202L, repo, List.of("master", "hotfix"));
        when(githubApiClient.getRepositoryTreePaths("gho_valid", "kgopi122", "legacy", "master")).thenReturn(List.of("pom.xml"));

        ProjectDetectionResponse res = githubRepositoryService.detectProjectStack(1L, 202L, "main");
        assertEquals("master", res.getSelectedBranch());
        assertNotNull(res.getBranchValidationMessage());
        assertTrue(res.getBranchValidationMessage().contains("master"));
    }

    @Test
    @DisplayName("Repository with custom default branch (develop) selects develop")
    void repoWithCustomDefaultBranch() {
        GithubRepoDto repo = repoDto(203L, "kgopi122", "svc", "develop", false);
        stubOAuth(203L, repo, List.of("develop", "release/v1"));
        when(githubApiClient.getRepositoryTreePaths("gho_valid", "kgopi122", "svc", "develop")).thenReturn(List.of("package.json"));

        ProjectDetectionResponse res = githubRepositoryService.detectProjectStack(1L, 203L, null);
        assertEquals("develop", res.getSelectedBranch());
        assertEquals("develop", res.getDefaultBranch());
    }

    @Test
    @DisplayName("Empty repository with 0 branches does not fabricate main")
    void emptyRepoDoesNotFabricateMain() {
        GithubRepoDto repo = repoDto(204L, "kgopi122", "Ecommerce-Micro-Services-Application", "main", false);
        stubOAuth(204L, repo, List.of());

        ProjectDetectionResponse res = githubRepositoryService.detectProjectStack(1L, 204L, "main");
        assertTrue(res.getBranches().isEmpty());
        assertEquals("", res.getSelectedBranch());
        assertTrue(res.getBranchesLive());
        assertEquals("EMPTY_REPOSITORY", res.getBranchStatus());
        assertTrue(res.getBranchValidationMessage().contains("no branches or commits"));
    }

    @Test
    @DisplayName("Missing branch aborts Jenkins trigger before triggering and lists available branches")
    void missingBranchBlocksJenkinsTrigger() {
        User user = User.builder().id(1L).username("dev").email("dev@example.com").build();
        Repository linked = Repository.builder()
                .id(113L).githubRepoId(205L).user(user).ownerName("kgopi122").repoName("app")
                .fullName("kgopi122/app").cloneUrl("https://github.com/kgopi122/app.git").defaultBranch("master").isPrivate(false).build();
        Pipeline pipeline = Pipeline.builder()
                .id(4L).user(user).repository(linked).name("p1").branch("main")
                .jenkinsfileSource("AI_GENERATED")
                .jenkinsfileContent("pipeline { agent any stages { stage('Build') { steps { echo 'ok' } } } }")
                .build();
        Build claimed = Build.builder().id(601L).buildNumber(1).user(user).repository(linked).pipeline(pipeline).status(BuildStatus.TRIGGERING).build();

        GithubRepoDto repo = repoDto(205L, "kgopi122", "app", "master", false);
        stubOAuth(205L, repo, List.of("master", "develop"));
        when(jenkinsBuildStateManager.claimBuildForTrigger(1L, 601L)).thenReturn(claimed);
        when(jenkinsJobRepository.findByRepositoryIdAndRepositoryUserIdAndJobType(113L, 1L, "DEFAULT"))
                .thenReturn(Optional.of(JenkinsJob.builder().id(1L).repository(linked).jobType("DEFAULT").jobName("cicd_u1_r113_pipeline").build()));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> jenkinsService.triggerPlatformBuild(1L, 601L, Map.of()));
        assertTrue(ex.getMessage().contains("Available branches: master, develop"));
        verify(jenkinsApiClient, never()).triggerBuildWithParameters(anyString(), anyMap());
        verify(jenkinsBuildStateManager).recordTriggerFailure(eq(601L), contains("Available branches: master, develop"));
    }

    @Test
    @DisplayName("Expired OAuth token on private repo throws BadCredentialsException instead of branch-not-found")
    void expiredOAuthOnPrivateRepoThrowsAuthError() {
        User user = User.builder().id(1L).username("dev").email("dev@example.com").build();
        Repository linked = Repository.builder()
                .id(114L).githubRepoId(206L).user(user).ownerName("kgopi122").repoName("priv")
                .fullName("kgopi122/priv").cloneUrl("https://github.com/kgopi122/priv.git").defaultBranch("main").isPrivate(true).build();
        Pipeline pipeline = Pipeline.builder().id(5L).user(user).repository(linked).name("p2").branch("main").build();
        Build claimed = Build.builder().id(602L).buildNumber(1).user(user).repository(linked).pipeline(pipeline).status(BuildStatus.TRIGGERING).build();

        when(repositoryRepository.findByUserIdAndGithubRepoId(1L, 206L)).thenReturn(Optional.of(linked));
        when(githubAccountService.hasConnectedAccount(1L)).thenReturn(true);
        when(githubAccountService.getDecryptedAccessToken(1L)).thenReturn("gho_expired");
        when(githubApiClient.hasRepositoryAccess("gho_expired", 206L)).thenReturn(false);
        when(githubApiClient.getRepositoryById("gho_expired", 206L)).thenThrow(new BadCredentialsException("401"));

        when(jenkinsBuildStateManager.claimBuildForTrigger(1L, 602L)).thenReturn(claimed);
        when(jenkinsJobRepository.findByRepositoryIdAndRepositoryUserIdAndJobType(114L, 1L, "DEFAULT")).thenReturn(Optional.empty());
        when(jenkinsJobRepository.findByRepositoryIdAndRepositoryUserIdAndJobType(114L, 1L, "PIPELINE")).thenReturn(Optional.empty());

        assertThrows(BadCredentialsException.class, () -> jenkinsService.triggerPlatformBuild(1L, 602L, Map.of()));
        verify(jenkinsApiClient, never()).triggerBuildWithParameters(anyString(), anyMap());
    }

    @Test
    @DisplayName("Valid non-main branch (develop) is passed into Jenkins XML and triggered")
    void validCustomBranchPassedToJenkins() {
        User user = User.builder().id(1L).username("dev").email("dev@example.com").build();
        Repository linked = Repository.builder()
                .id(115L).githubRepoId(207L).user(user).ownerName("kgopi122").repoName("app")
                .fullName("kgopi122/app").cloneUrl("https://github.com/kgopi122/app.git").defaultBranch("develop").isPrivate(false).build();
        Pipeline pipeline = Pipeline.builder()
                .id(6L).user(user).repository(linked).name("p3").branch("develop")
                .jenkinsfileSource("AI_GENERATED")
                .jenkinsfileContent("pipeline { agent any stages { stage('Checkout') { steps { checkout scm } } } }")
                .build();
        Build claimed = Build.builder().id(603L).buildNumber(1).user(user).repository(linked).pipeline(pipeline).status(BuildStatus.TRIGGERING).build();
        Build queued = Build.builder().id(603L).buildNumber(1).user(user).repository(linked).pipeline(pipeline).status(BuildStatus.QUEUED).jenkinsQueueId(77L).jenkinsQueueUrl("http://localhost:8080/queue/item/77/").build();

        GithubRepoDto repo = repoDto(207L, "kgopi122", "app", "develop", false);
        stubOAuth(207L, repo, List.of("main", "develop"));
        when(jenkinsBuildStateManager.claimBuildForTrigger(1L, 603L)).thenReturn(claimed);
        when(jenkinsJobRepository.findByRepositoryIdAndRepositoryUserIdAndJobType(115L, 1L, "DEFAULT")).thenReturn(Optional.empty());
        when(jenkinsJobRepository.findByRepositoryIdAndRepositoryUserIdAndJobType(115L, 1L, "PIPELINE")).thenReturn(Optional.empty());
        when(jenkinsApiClient.jobExists("cicd_u1_r115_pipeline")).thenReturn(false);
        when(jenkinsApiClient.triggerBuildWithParameters(eq("cicd_u1_r115_pipeline"), anyMap()))
                .thenReturn("http://localhost:8080/queue/item/77/");
        when(jenkinsApiClient.extractQueueId("http://localhost:8080/queue/item/77/")).thenReturn(77L);
        when(jenkinsBuildStateManager.recordTriggerSuccess(603L, "http://localhost:8080/queue/item/77/", 77L)).thenReturn(queued);

        Build result = jenkinsService.triggerPlatformBuild(1L, 603L, Map.of());
        assertEquals(BuildStatus.QUEUED, result.getStatus());
        verify(jenkinsApiClient).createJob(eq("cicd_u1_r115_pipeline"), argThat(xml ->
                xml.contains("git branch: &apos;develop&apos;") && !xml.contains("checkout scm")));
    }

    @Test
    @DisplayName("GitHub API rate limit or network failure is reported as RATE_LIMITED/API_UNAVAILABLE, not EMPTY_REPOSITORY")
    void githubApiFailureNotMisrepresentedAsEmptyRepo() {
        GithubRepoDto repo = repoDto(208L, "kgopi122", "app", "main", false);
        when(githubAccountService.hasConnectedAccount(1L)).thenReturn(true);
        when(githubAccountService.getDecryptedAccessToken(1L)).thenReturn("gho_valid");
        when(githubApiClient.hasRepositoryAccess("gho_valid", 208L)).thenReturn(true);
        when(githubApiClient.getRepositoryById("gho_valid", 208L)).thenReturn(repo);
        when(githubApiClient.getRepositoryBranches("gho_valid", "kgopi122", "app"))
                .thenThrow(new IllegalArgumentException("GitHub API rate limit exceeded. Please try again later."));

        ProjectDetectionResponse res = githubRepositoryService.detectProjectStack(1L, 208L, null);
        assertFalse(res.getBranchesLive());
        assertEquals("RATE_LIMITED", res.getBranchStatus());
        assertEquals("RATE_LIMITED", res.getAnalysisState());
        assertTrue(res.getBranchValidationMessage().contains("rate limit"));
    }

    @Test
    @DisplayName("Branch name with slash (feature/auth-v2), tree truncation, and 403/5xx/timeout classification")
    void branchWithSlashTreeTruncationAndErrorClassification() {
        GithubRepoDto repo = repoDto(209L, "kgopi122", "mono", "main", false);
        stubOAuth(209L, repo, List.of("main", "feature/auth-v2"));
        when(githubApiClient.getRepositoryTreeResult("gho_valid", "kgopi122", "mono", "feature/auth-v2"))
                .thenReturn(new GithubApiClient.TreeFetchResult(List.of("api/pom.xml"), true));
        when(githubApiClient.getLatestCommit("gho_valid", "kgopi122", "mono", "feature/auth-v2"))
                .thenReturn(Optional.of(new GithubApiClient.CommitSummary("abc1234567", "feat: auth")));

        ProjectDetectionResponse res = githubRepositoryService.detectProjectStack(1L, 209L, "feature/auth-v2");
        assertEquals("feature/auth-v2", res.getSelectedBranch());
        assertTrue(res.getTreeTruncated());
        assertEquals("PARTIAL_SUCCESS", res.getAnalysisState());
        assertEquals("abc1234567", res.getLatestCommitSha());

        // 403 Permission Denied
        when(githubApiClient.getRepositoryBranches("gho_valid", "kgopi122", "mono"))
                .thenThrow(new IllegalArgumentException("Access to GitHub resource is forbidden: Forbidden"));
        ProjectDetectionResponse denied = githubRepositoryService.detectProjectStack(1L, 209L, null);
        assertEquals("PERMISSION_DENIED", denied.getAnalysisState());

        // 5xx / Network timeout
        doThrow(new IllegalArgumentException("GitHub API unavailable while retrieving branches: Read timed out"))
                .when(githubApiClient).getRepositoryBranches("gho_valid", "kgopi122", "mono");
        ProjectDetectionResponse timeout = githubRepositoryService.detectProjectStack(1L, 209L, null);
        assertEquals("API_UNAVAILABLE", timeout.getAnalysisState());
    }
}
