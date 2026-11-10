package com.platform.cicd.docker.workspace;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.docker.builder.DockerWorkspaceManager;
import com.platform.cicd.jenkins.*;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Collections;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class WorkspaceStartupCleanupListenerTest {

    @Mock
    private DockerWorkspaceManager workspaceManager;

    @Mock
    private BuildRepository buildRepository;

    @Mock
    private JenkinsApiClient jenkinsApiClient;

    @Mock
    private JenkinsRecoveryService jenkinsRecoveryService;

    private User testUser;
    private Repository testRepo;

    @BeforeEach
    void setUp() {
        testUser = User.builder().id(10L).email("user10@example.com").build();
        testRepo = Repository.builder().id(20L).user(testUser).ownerName("owner").repoName("repo").build();
    }

    @Test
    @DisplayName("Startup cleanup: Preserves PENDING, TRIGGERING, QUEUED, and BUILDING workspaces")
    void shouldPreserveAllActiveBuildStatuses(@TempDir Path tempBaseDir) throws IOException {
        BuildStatus[] activeStatuses = {
                BuildStatus.PENDING,
                BuildStatus.TRIGGERING,
                BuildStatus.QUEUED,
                BuildStatus.BUILDING
        };

        long buildId = 100L;
        for (BuildStatus status : activeStatuses) {
            Path buildDir = tempBaseDir.resolve("users/10/repos/20/builds/" + buildId);
            Files.createDirectories(buildDir);

            Build build = Build.builder().id(buildId).user(testUser).repository(testRepo).status(status).build();
            when(buildRepository.findById(buildId)).thenReturn(Optional.of(build));

            WorkspaceStartupCleanupListener listener = new WorkspaceStartupCleanupListener(
                    workspaceManager, buildRepository, jenkinsApiClient, jenkinsRecoveryService);

            assertTrue(listener.shouldPreserveWorkspace(buildId, buildDir), "Status " + status + " must be preserved");
            buildId++;
        }

        verify(workspaceManager, never()).cleanWorkspace(anyLong(), anyLong(), anyLong());
    }

    @Test
    @DisplayName("Startup cleanup: Purges SUCCESS and FAILED build workspaces")
    void shouldPurgeTerminalSuccessAndFailedWorkspaces(@TempDir Path tempBaseDir) throws IOException {
        when(workspaceManager.getCanonicalBasePath()).thenReturn(tempBaseDir);

        Path successDir = tempBaseDir.resolve("users/10/repos/20/builds/201");
        Path failedDir = tempBaseDir.resolve("users/10/repos/20/builds/202");
        Files.createDirectories(successDir);
        Files.createDirectories(failedDir);

        Build successBuild = Build.builder().id(201L).user(testUser).repository(testRepo).status(BuildStatus.SUCCESS).build();
        Build failedBuild = Build.builder().id(202L).user(testUser).repository(testRepo).status(BuildStatus.FAILED).build();

        when(buildRepository.findById(201L)).thenReturn(Optional.of(successBuild));
        when(buildRepository.findById(202L)).thenReturn(Optional.of(failedBuild));

        WorkspaceStartupCleanupListener listener = new WorkspaceStartupCleanupListener(
                workspaceManager, buildRepository, jenkinsApiClient, jenkinsRecoveryService);

        listener.onApplicationReady();

        verify(workspaceManager).cleanWorkspace(10L, 20L, 201L);
        verify(workspaceManager).cleanWorkspace(10L, 20L, 202L);
    }

    @Test
    @DisplayName("Startup cleanup: Preserves ABORTED build when Jenkins is still running or cannot be determined")
    void shouldPreserveAbortedBuildWhenStillRunningOrUnreachable(@TempDir Path tempBaseDir) throws IOException {
        Path buildDir = tempBaseDir.resolve("users/10/repos/20/builds/301");
        Files.createDirectories(buildDir);

        Build abortedBuild = Build.builder()
                .id(301L)
                .user(testUser)
                .repository(testRepo)
                .status(BuildStatus.ABORTED)
                .jenkinsBuildNumber(7)
                .build();
        when(buildRepository.findById(301L)).thenReturn(Optional.of(abortedBuild));
        when(jenkinsRecoveryService.resolveJobNameForRepository(10L, 20L)).thenReturn("cicd_u10_r20_pipeline");

        // Case 1: Jenkins reports build is still building (tear down in progress)
        JenkinsBuildDetails details = mock(JenkinsBuildDetails.class);
        when(details.getBuilding()).thenReturn(true);
        when(jenkinsApiClient.getBuildDetails("cicd_u10_r20_pipeline", 7)).thenReturn(details);

        WorkspaceStartupCleanupListener listener = new WorkspaceStartupCleanupListener(
                workspaceManager, buildRepository, jenkinsApiClient, jenkinsRecoveryService);

        assertTrue(listener.shouldPreserveWorkspace(301L, buildDir), "ABORTED build still building must be preserved");

        // Case 2: Jenkins is unreachable / throws exception -> status cannot be determined -> preserve
        when(jenkinsApiClient.getBuildDetails("cicd_u10_r20_pipeline", 7)).thenThrow(new RuntimeException("Connection timeout"));
        assertTrue(listener.shouldPreserveWorkspace(301L, buildDir), "ABORTED build with unreachable Jenkins must be preserved");

        // Case 3: JenkinsApiClient is null -> preserve
        WorkspaceStartupCleanupListener listenerNoJenkins = new WorkspaceStartupCleanupListener(
                workspaceManager, buildRepository, null, null);
        assertTrue(listenerNoJenkins.shouldPreserveWorkspace(301L, buildDir), "ABORTED build without Jenkins service must be preserved");
    }

    @Test
    @DisplayName("Startup cleanup: Purges ABORTED build workspace when Jenkins confirmed execution has actually stopped")
    void shouldPurgeAbortedBuildWhenConfirmedStopped(@TempDir Path tempBaseDir) throws IOException {
        Path buildDir = tempBaseDir.resolve("users/10/repos/20/builds/302");
        Files.createDirectories(buildDir);

        Build abortedBuild = Build.builder()
                .id(302L)
                .user(testUser)
                .repository(testRepo)
                .status(BuildStatus.ABORTED)
                .jenkinsBuildNumber(8)
                .build();
        when(buildRepository.findById(302L)).thenReturn(Optional.of(abortedBuild));
        when(jenkinsRecoveryService.resolveJobNameForRepository(10L, 20L)).thenReturn("cicd_u10_r20_pipeline");

        JenkinsBuildDetails details = mock(JenkinsBuildDetails.class);
        when(details.getBuilding()).thenReturn(false);
        when(details.getResult()).thenReturn("ABORTED");
        when(jenkinsApiClient.getBuildDetails("cicd_u10_r20_pipeline", 8)).thenReturn(details);

        WorkspaceStartupCleanupListener listener = new WorkspaceStartupCleanupListener(
                workspaceManager, buildRepository, jenkinsApiClient, jenkinsRecoveryService);

        assertFalse(listener.shouldPreserveWorkspace(302L, buildDir), "ABORTED build confirmed stopped must be safe to clean");
    }

    @Test
    @DisplayName("Startup cleanup: Preserves UNCERTAIN build when execution cannot be established as inactive")
    void shouldPreserveUncertainBuildWhenActiveOrIndeterminate(@TempDir Path tempBaseDir) throws IOException {
        Path buildDir = tempBaseDir.resolve("users/10/repos/20/builds/401");
        Files.createDirectories(buildDir);

        Build uncertainBuild = Build.builder()
                .id(401L)
                .user(testUser)
                .repository(testRepo)
                .status(BuildStatus.UNCERTAIN)
                .build();
        when(buildRepository.findById(401L)).thenReturn(Optional.of(uncertainBuild));
        when(jenkinsRecoveryService.resolveJobNameForRepository(10L, 20L)).thenReturn("cicd_u10_r20_pipeline");

        // Case 1: Active queue item matches correlation ID
        JenkinsQueueInfo queueInfo = mock(JenkinsQueueInfo.class);
        JenkinsQueueItem queueItem = mock(JenkinsQueueItem.class);
        JenkinsNamedObject task = mock(JenkinsNamedObject.class);
        when(task.getName()).thenReturn("cicd_u10_r20_pipeline");
        when(queueItem.getTask()).thenReturn(task);
        when(queueItem.getParameter(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME)).thenReturn("401");
        when(queueInfo.getItems()).thenReturn(List.of(queueItem));
        when(jenkinsApiClient.getQueue()).thenReturn(queueInfo);

        WorkspaceStartupCleanupListener listener = new WorkspaceStartupCleanupListener(
                workspaceManager, buildRepository, jenkinsApiClient, jenkinsRecoveryService);

        assertTrue(listener.shouldPreserveWorkspace(401L, buildDir), "UNCERTAIN build with active queue item must be preserved");

        // Case 2: Jenkins throws exception -> status cannot be determined -> preserve
        when(jenkinsApiClient.getQueue()).thenThrow(new RuntimeException("Jenkins network error"));
        assertTrue(listener.shouldPreserveWorkspace(401L, buildDir), "UNCERTAIN build with indeterminate Jenkins status must be preserved");

        // Case 3: JenkinsApiClient is null -> preserve
        WorkspaceStartupCleanupListener listenerNoJenkins = new WorkspaceStartupCleanupListener(
                workspaceManager, buildRepository, null, null);
        assertTrue(listenerNoJenkins.shouldPreserveWorkspace(401L, buildDir), "UNCERTAIN build without Jenkins service must be preserved");
    }

    @Test
    @DisplayName("Startup cleanup: Purges UNCERTAIN build workspace when positively established that Jenkins is no longer active")
    void shouldPurgeUncertainBuildWhenPositivelyConfirmedInactive(@TempDir Path tempBaseDir) throws IOException {
        Path buildDir = tempBaseDir.resolve("users/10/repos/20/builds/402");
        Files.createDirectories(buildDir);

        Build uncertainBuild = Build.builder()
                .id(402L)
                .user(testUser)
                .repository(testRepo)
                .status(BuildStatus.UNCERTAIN)
                .build();
        when(buildRepository.findById(402L)).thenReturn(Optional.of(uncertainBuild));
        when(jenkinsRecoveryService.resolveJobNameForRepository(10L, 20L)).thenReturn("cicd_u10_r20_pipeline");

        // 1. Queue is empty
        JenkinsQueueInfo emptyQueue = mock(JenkinsQueueInfo.class);
        when(emptyQueue.getItems()).thenReturn(Collections.emptyList());
        when(jenkinsApiClient.getQueue()).thenReturn(emptyQueue);

        // 2. Job history has no running build with this correlation ID
        JenkinsJobDetails jobDetails = mock(JenkinsJobDetails.class);
        when(jobDetails.getBuilds()).thenReturn(Collections.emptyList());
        when(jenkinsApiClient.getJobDetails("cicd_u10_r20_pipeline")).thenReturn(jobDetails);

        WorkspaceStartupCleanupListener listener = new WorkspaceStartupCleanupListener(
                workspaceManager, buildRepository, jenkinsApiClient, jenkinsRecoveryService);

        assertFalse(listener.shouldPreserveWorkspace(402L, buildDir),
                "UNCERTAIN build positively confirmed to have no active queue items or builds must be safe to clean");
    }

    @Test
    @DisplayName("Startup cleanup: Idempotency and safe repeated runs across restarts")
    void shouldBeIdempotentAcrossMultipleRuns(@TempDir Path tempBaseDir) throws IOException {
        when(workspaceManager.getCanonicalBasePath()).thenReturn(tempBaseDir);

        Path buildDir = tempBaseDir.resolve("users/10/repos/20/builds/501");
        Files.createDirectories(buildDir);

        Build successBuild = Build.builder().id(501L).user(testUser).repository(testRepo).status(BuildStatus.SUCCESS).build();
        when(buildRepository.findById(501L)).thenReturn(Optional.of(successBuild));

        WorkspaceStartupCleanupListener listener = new WorkspaceStartupCleanupListener(
                workspaceManager, buildRepository, jenkinsApiClient, jenkinsRecoveryService);

        // Run 1: cleans workspace
        listener.onApplicationReady();
        verify(workspaceManager, times(1)).cleanWorkspace(10L, 20L, 501L);

        // Run 2: idempotent repeated invocation without error
        listener.onApplicationReady();
        verify(workspaceManager, times(2)).cleanWorkspace(10L, 20L, 501L);
    }

    @Test
    @DisplayName("Startup cleanup: Preserves recent orphan within grace period, purges stale orphan")
    void shouldHandleOrphanGracePeriodCorrectly(@TempDir Path tempBaseDir) throws IOException {
        Path recentDir = tempBaseDir.resolve("users/10/repos/20/builds/601");
        Path staleDir = tempBaseDir.resolve("users/10/repos/20/builds/602");
        Files.createDirectories(recentDir);
        Files.createDirectories(staleDir);

        // Recent dir: modified 10 minutes ago
        Files.setLastModifiedTime(recentDir, FileTime.from(Instant.now().minus(10, ChronoUnit.MINUTES)));
        // Stale dir: modified 4 hours ago
        Files.setLastModifiedTime(staleDir, FileTime.from(Instant.now().minus(4, ChronoUnit.HOURS)));

        when(buildRepository.findById(601L)).thenReturn(Optional.empty());
        when(buildRepository.findById(602L)).thenReturn(Optional.empty());

        WorkspaceStartupCleanupListener listener = new WorkspaceStartupCleanupListener(
                workspaceManager, buildRepository, jenkinsApiClient, jenkinsRecoveryService);

        assertTrue(listener.shouldPreserveWorkspace(601L, recentDir), "Recent orphan within 2h grace period must be preserved");
        assertFalse(listener.shouldPreserveWorkspace(602L, staleDir), "Stale orphan older than 2h grace period must be purged");
    }

    @Test
    @DisplayName("Startup cleanup: Preserves workspace when Jenkins active queue item has missing correlation identifier (ambiguous)")
    void shouldPreserveWhenJenkinsResponseIsAmbiguousOrMissingCorrelationIdentifier(@TempDir Path tempBaseDir) throws IOException {
        Path buildDir = tempBaseDir.resolve("users/10/repos/20/builds/701");
        Files.createDirectories(buildDir);

        Build uncertainBuild = Build.builder()
                .id(701L)
                .user(testUser)
                .repository(testRepo)
                .status(BuildStatus.UNCERTAIN)
                .build();
        when(buildRepository.findById(701L)).thenReturn(Optional.of(uncertainBuild));
        when(jenkinsRecoveryService.resolveJobNameForRepository(10L, 20L)).thenReturn("cicd_u10_r20_pipeline");

        // Queue item exists for this job, but its correlation parameter is null (missing parameter)
        JenkinsQueueInfo queueInfo = mock(JenkinsQueueInfo.class);
        JenkinsQueueItem queueItem = mock(JenkinsQueueItem.class);
        JenkinsNamedObject task = mock(JenkinsNamedObject.class);
        when(task.getName()).thenReturn("cicd_u10_r20_pipeline");
        when(queueItem.getTask()).thenReturn(task);
        when(queueItem.getParameter(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME)).thenReturn(null);
        when(queueInfo.getItems()).thenReturn(List.of(queueItem));
        when(jenkinsApiClient.getQueue()).thenReturn(queueInfo);

        WorkspaceStartupCleanupListener listener = new WorkspaceStartupCleanupListener(
                workspaceManager, buildRepository, jenkinsApiClient, jenkinsRecoveryService);

        assertTrue(listener.shouldPreserveWorkspace(701L, buildDir),
                "Missing correlation identifier on an active queue item must be treated as ambiguous and preserved");
    }

    @Test
    @DisplayName("Startup cleanup: Preserves workspace when Jenkins build details are incomplete or mismatched")
    void shouldPreserveWhenJenkinsBuildDetailsAreIncompleteOrMismatched(@TempDir Path tempBaseDir) throws IOException {
        Path buildDir = tempBaseDir.resolve("users/10/repos/20/builds/801");
        Files.createDirectories(buildDir);

        Build abortedBuild = Build.builder()
                .id(801L)
                .user(testUser)
                .repository(testRepo)
                .status(BuildStatus.ABORTED)
                .jenkinsBuildNumber(15)
                .build();
        when(buildRepository.findById(801L)).thenReturn(Optional.of(abortedBuild));
        when(jenkinsRecoveryService.resolveJobNameForRepository(10L, 20L)).thenReturn("cicd_u10_r20_pipeline");

        // Incomplete details: result is null (e.g. Jenkins returned partial response)
        JenkinsBuildDetails details = mock(JenkinsBuildDetails.class);
        when(details.getBuilding()).thenReturn(false);
        when(details.getResult()).thenReturn(null); // Missing result status!
        when(jenkinsApiClient.getBuildDetails("cicd_u10_r20_pipeline", 15)).thenReturn(details);

        WorkspaceStartupCleanupListener listener = new WorkspaceStartupCleanupListener(
                workspaceManager, buildRepository, jenkinsApiClient, jenkinsRecoveryService);

        assertTrue(listener.shouldPreserveWorkspace(801L, buildDir),
                "Incomplete build details without a confirmed result must be preserved");
    }
}