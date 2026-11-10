package com.platform.cicd.docker.builder;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DockerBuildValidationServiceTest {

    @Mock
    private BuildRepository buildRepository;

    @Mock
    private DockerWorkspaceManager workspaceManager;

    private DockerImageNamingService namingService;
    private DockerBuilderProperties builderProperties;
    private DockerBuildValidationService validationService;

    private User testUser;
    private Repository testRepo;
    private Build testBuild;

    @BeforeEach
    void setUp() {
        namingService = new DockerImageNamingService();
        builderProperties = new DockerBuilderProperties();
        builderProperties.setEnabled(true);
        builderProperties.setMaxConcurrentBuilds(3);
        builderProperties.setCpuLimit(2.0);
        builderProperties.setMemoryLimitMb(2048);
        builderProperties.setDiskLimitMb(10240);
        builderProperties.setTimeoutSeconds(900);
        builderProperties.setNetworkMode("bridge");

        validationService = new DockerBuildValidationService(
                buildRepository,
                namingService,
                builderProperties,
                workspaceManager
        );

        testUser = User.builder().id(10L).email("user@example.com").build();
        testRepo = Repository.builder()
                .id(20L)
                .user(testUser)
                .repoName("backend-repo")
                .ownerName("test-org")
                .cloneUrl("https://github.com/test-org/backend-repo.git")
                .build();

        testBuild = Build.builder()
                .id(100L)
                .buildNumber(7)
                .user(testUser)
                .repository(testRepo)
                .branch("main")
                .commitHash("0123456789abcdef0123456789abcdef01234567")
                .build();
    }

    @Test
    @DisplayName("Should successfully construct and validate DockerBuildRequest from database Build")
    void shouldCreateValidBuildRequest() {
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));
        when(workspaceManager.resolveWorkspacePath(10L, 20L, 100L))
                .thenReturn(Paths.get("target/workspaces/builds/users/10/repos/20/builds/100"));

        DockerBuildRequest request = validationService.createValidatedBuildRequest(
                10L,
                100L,
                "Dockerfile",
                "."
        );

        assertThat(request).isNotNull();
        assertThat(request.getBuildId()).isEqualTo(100L);
        assertThat(request.getRepositoryId()).isEqualTo(20L);
        assertThat(request.getUserId()).isEqualTo(10L);
        assertThat(request.getTargetImageName()).isEqualTo("cicd-u10-r20");
        assertThat(request.getTargetImageTag()).isEqualTo("b7-0123456");
        assertThat(request.getFullImageRef()).isEqualTo("cicd-u10-r20:b7-0123456");
        assertThat(request.getDockerfilePath()).isEqualTo("Dockerfile");
        assertThat(request.getBuildContextPath()).isEqualTo(".");
        assertThat(request.getResourceLimits().getCpuLimit()).isEqualTo(2.0);
    }

    @Test
    @DisplayName("Should use default Dockerfile and context path when null or blank")
    void shouldUseDefaultPathsWhenOmitted() {
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));
        when(workspaceManager.resolveWorkspacePath(10L, 20L, 100L))
                .thenReturn(Paths.get("target/workspaces/builds/users/10/repos/20/builds/100"));

        DockerBuildRequest request = validationService.createValidatedBuildRequest(
                10L,
                100L,
                null,
                "  "
        );

        assertThat(request.getDockerfilePath()).isEqualTo("Dockerfile");
        assertThat(request.getBuildContextPath()).isEqualTo(".");
    }

    @Test
    @DisplayName("Should throw ResourceNotFoundException when build is not found")
    void shouldThrowWhenBuildNotFound() {
        when(buildRepository.findByIdAndUserId(999L, 10L)).thenReturn(Optional.empty());

        assertThatThrownBy(() -> validationService.createValidatedBuildRequest(10L, 999L, null, null))
                .isInstanceOf(ResourceNotFoundException.class)
                .hasMessageContaining("Build not found with id: 999");
    }

    @Test
    @DisplayName("Should reject request when user ID is null or invalid")
    void shouldRejectInvalidUserId() {
        assertThatThrownBy(() -> validationService.createValidatedBuildRequest(null, 100L, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Trusted user ID");

        assertThatThrownBy(() -> validationService.createValidatedBuildRequest(-1L, 100L, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Should reject request when build ID is null or invalid")
    void shouldRejectInvalidBuildId() {
        assertThatThrownBy(() -> validationService.createValidatedBuildRequest(10L, null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Build ID");

        assertThatThrownBy(() -> validationService.createValidatedBuildRequest(10L, 0L, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Should throw IllegalStateException when build has no associated repository")
    void shouldThrowWhenRepositoryMissing() {
        Build buildWithoutRepo = Build.builder()
                .id(101L)
                .buildNumber(1)
                .user(testUser)
                .repository(null)
                .branch("main")
                .commitHash("0123456789abcdef0123456789abcdef01234567")
                .build();

        when(buildRepository.findByIdAndUserId(101L, 10L)).thenReturn(Optional.of(buildWithoutRepo));

        assertThatThrownBy(() -> validationService.createValidatedBuildRequest(10L, 101L, null, null))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("missing associated repository");
    }

    @Test
    @DisplayName("Should reject build request if Dockerfile path contains path traversal")
    void shouldRejectUnsafeDockerfilePath() {
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));

        assertThatThrownBy(() -> validationService.createValidatedBuildRequest(10L, 100L, "../Dockerfile", "."))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("directory traversal");
    }

    @Test
    @DisplayName("Should reject build request if build context path contains absolute path")
    void shouldRejectUnsafeBuildContextPath() {
        when(buildRepository.findByIdAndUserId(100L, 10L)).thenReturn(Optional.of(testBuild));

        assertThatThrownBy(() -> validationService.createValidatedBuildRequest(10L, 100L, "Dockerfile", "/etc"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("absolute paths");
    }
}

