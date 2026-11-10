package com.platform.cicd.build.orchestration;

import com.platform.cicd.build.BuildStatus;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BuildOrchestrationContractsTest {

    private static final String VALID_SHA = "a1b2c3d4e5f6a7b8c9d0e1f2a3b4c5d6e7f8a9b0";

    @Test
    @DisplayName("BuildExecutionContext must construct and normalize valid inputs")
    void shouldConstructValidBuildExecutionContext() {
        BuildExecutionContext context = BuildExecutionContext.builder()
                .buildId(101L)
                .buildNumber(1)
                .tenantUserId(10L)
                .repositoryId(20L)
                .repositoryName("owner/my-repo")
                .pipelineId(30L)
                .pipelineName("main-ci")
                .commitHash(VALID_SHA.toUpperCase()) // test case normalization
                .commitMessage("feat: test build")
                .commitAuthor("octocat")
                .branch("refs/heads/main")
                .webhookDeliveryId(500L)
                .executionToken("exec-token-123")
                .workspaceDirectory(Path.of("/tmp/workspace-101"))
                .targetImageTag("ghcr.io/owner/my-repo:build-1")
                .environmentVariables(Map.of("CI", "true"))
                .build();

        assertThat(context.getBuildId()).isEqualTo(101L);
        assertThat(context.getBuildNumber()).isEqualTo(1);
        assertThat(context.getTenantUserId()).isEqualTo(10L);
        assertThat(context.getRepositoryId()).isEqualTo(20L);
        assertThat(context.getRepositoryName()).isEqualTo("owner/my-repo");
        assertThat(context.getPipelineId()).isEqualTo(30L);
        assertThat(context.getPipelineName()).isEqualTo("main-ci");
        assertThat(context.getCommitHash()).isEqualTo(VALID_SHA.toLowerCase());
        assertThat(context.getBranch()).isEqualTo("refs/heads/main");
        assertThat(context.getWebhookDeliveryId()).isEqualTo(500L);
        assertThat(context.getExecutionToken()).isEqualTo("exec-token-123");
        assertThat(context.getWorkspaceDirectory()).isEqualTo(Path.of("/tmp/workspace-101"));
        assertThat(context.getTargetImageTag()).isEqualTo("ghcr.io/owner/my-repo:build-1");
        assertThat(context.getEnvironmentVariables()).containsEntry("CI", "true");
    }

    @Test
    @DisplayName("BuildExecutionContext must reject invalid IDs and commit hash formats")
    void shouldRejectInvalidContextCoordinates() {
        // Null or invalid buildId
        assertThatThrownBy(() -> BuildExecutionContext.builder()
                .buildId(null)
                .buildNumber(1)
                .tenantUserId(10L)
                .repositoryId(20L)
                .repositoryName("repo")
                .pipelineId(30L)
                .pipelineName("pipe")
                .commitHash(VALID_SHA)
                .branch("main")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("buildId");

        assertThatThrownBy(() -> BuildExecutionContext.builder()
                .buildId(-5L)
                .buildNumber(1)
                .tenantUserId(10L)
                .repositoryId(20L)
                .repositoryName("repo")
                .pipelineId(30L)
                .pipelineName("pipe")
                .commitHash(VALID_SHA)
                .branch("main")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("buildId");

        // Invalid commit hash
        assertThatThrownBy(() -> BuildExecutionContext.builder()
                .buildId(1L)
                .buildNumber(1)
                .tenantUserId(10L)
                .repositoryId(20L)
                .repositoryName("repo")
                .pipelineId(30L)
                .pipelineName("pipe")
                .commitHash("invalid-short-hash")
                .branch("main")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid commit hash format");

        // Blank repository or pipeline name
        assertThatThrownBy(() -> BuildExecutionContext.builder()
                .buildId(1L)
                .buildNumber(1)
                .tenantUserId(10L)
                .repositoryId(20L)
                .repositoryName("   ")
                .pipelineId(30L)
                .pipelineName("pipe")
                .commitHash(VALID_SHA)
                .branch("main")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Repository name");

        // Blank branch
        assertThatThrownBy(() -> BuildExecutionContext.builder()
                .buildId(1L)
                .buildNumber(1)
                .tenantUserId(10L)
                .repositoryId(20L)
                .repositoryName("repo")
                .pipelineId(30L)
                .pipelineName("pipe")
                .commitHash(VALID_SHA)
                .branch("")
                .build())
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Branch");
    }

    @Test
    @DisplayName("BuildExecutionResult factory methods must accurately represent outcomes")
    void shouldCreateConsistentExecutionResults() {
        Instant t0 = Instant.now().minus(Duration.ofSeconds(45));
        Instant t1 = Instant.now();

        // 1. Success outcome
        BuildExecutionResult success = BuildExecutionResult.success(
                100L,
                BuildEngineType.BUILDKIT,
                t0,
                t1,
                "app:v1.0.0",
                "s3://logs/100.log",
                Map.of("cachedLayers", "5")
        );
        assertThat(success.getBuildId()).isEqualTo(100L);
        assertThat(success.getFinalStatus()).isEqualTo(BuildStatus.SUCCESS);
        assertThat(success.getEngineType()).isEqualTo(BuildEngineType.BUILDKIT);
        assertThat(success.getImageTag()).isEqualTo("app:v1.0.0");
        assertThat(success.getLogStorageUri()).isEqualTo("s3://logs/100.log");
        assertThat(success.isAdmissionBlocked()).isFalse();
        assertThat(success.getDuration().toSeconds()).isGreaterThanOrEqualTo(45);

        // 2. Failure outcome
        BuildExecutionResult failure = BuildExecutionResult.failure(
                101L,
                BuildEngineType.BUILDKIT,
                t0,
                t1,
                "Compilation failed at line 42",
                "s3://logs/101.log",
                Map.of("exitCode", "1")
        );
        assertThat(failure.getFinalStatus()).isEqualTo(BuildStatus.FAILED);
        assertThat(failure.getErrorMessage()).isEqualTo("Compilation failed at line 42");
        assertThat(failure.isAdmissionBlocked()).isFalse();

        // 3. Admission blocked outcome
        BuildExecutionResult blocked = BuildExecutionResult.blocked(
                102L,
                BuildEngineType.DRY_RUN,
                "Gate is in state LOCKED"
        );
        assertThat(blocked.getFinalStatus()).isEqualTo(BuildStatus.FAILED);
        assertThat(blocked.isAdmissionBlocked()).isTrue();
        assertThat(blocked.getErrorMessage()).contains("Gate is in state LOCKED");

        // 4. Aborted outcome
        BuildExecutionResult aborted = BuildExecutionResult.aborted(
                103L,
                BuildEngineType.JENKINS,
                t0,
                "Cancelled by tenant user"
        );
        assertThat(aborted.getFinalStatus()).isEqualTo(BuildStatus.ABORTED);
        assertThat(aborted.getErrorMessage()).isEqualTo("Cancelled by tenant user");

        // 5. Uncertain outcome
        BuildExecutionResult uncertain = BuildExecutionResult.uncertain(
                104L,
                BuildEngineType.JENKINS,
                t0,
                "Jenkins trigger timed out"
        );
        assertThat(uncertain.getFinalStatus()).isEqualTo(BuildStatus.UNCERTAIN);
        assertThat(uncertain.getErrorMessage()).isEqualTo("Jenkins trigger timed out");
    }

    @Test
    @DisplayName("BuildExecutionAdapter mock contract verifies interface behaviors without external invocation")
    void shouldVerifyAdapterInterfaceContract() {
        BuildExecutionAdapter adapter = new BuildExecutionAdapter() {
            @Override
            public BuildEngineType getEngineType() {
                return BuildEngineType.DRY_RUN;
            }

            @Override
            public boolean isAvailable() {
                return true;
            }

            @Override
            public BuildExecutionResult execute(BuildExecutionContext context) {
                return BuildExecutionResult.blocked(
                        context.getBuildId(),
                        getEngineType(),
                        "Execution is disabled pending Phase 11 adapter integration"
                );
            }

            @Override
            public boolean cancel(String executionToken) {
                return true;
            }
        };

        assertThat(adapter.getEngineType()).isEqualTo(BuildEngineType.DRY_RUN);
        assertThat(adapter.isAvailable()).isTrue();

        BuildExecutionContext context = BuildExecutionContext.builder()
                .buildId(200L)
                .buildNumber(1)
                .tenantUserId(1L)
                .repositoryId(5L)
                .repositoryName("test-repo")
                .pipelineId(10L)
                .pipelineName("test-pipe")
                .commitHash(VALID_SHA)
                .branch("main")
                .build();

        BuildExecutionResult result = adapter.execute(context);
        assertThat(result.getBuildId()).isEqualTo(200L);
        assertThat(result.isAdmissionBlocked()).isTrue();
        assertThat(adapter.cancel("token-xyz")).isTrue();
    }
}

