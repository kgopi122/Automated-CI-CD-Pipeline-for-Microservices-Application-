package com.platform.cicd.jenkins;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.build.orchestration.BuildEngineType;
import com.platform.cicd.build.orchestration.BuildExecutionAdapterRegistry;
import com.platform.cicd.build.orchestration.BuildExecutionContext;
import com.platform.cicd.build.orchestration.BuildExecutionResult;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.docker.resource.BuildAdmissionGate;
import com.platform.cicd.docker.resource.BuildAdmissionRejectedException;
import com.platform.cicd.docker.resource.BuildAdmissionState;
import com.platform.cicd.user.User;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class JenkinsBuildExecutionAdapterTest {

    @Mock
    private JenkinsService jenkinsService;

    @Mock
    private BuildRepository buildRepository;

    @Mock
    private BuildAdmissionGate admissionGate;

    private JenkinsBuildExecutionAdapter adapter;
    private BuildExecutionContext validContext;

    @BeforeEach
    void setUp() {
        adapter = new JenkinsBuildExecutionAdapter(jenkinsService, buildRepository, admissionGate);
        validContext = BuildExecutionContext.builder()
                .buildId(100L)
                .buildNumber(1)
                .tenantUserId(1L)
                .repositoryId(10L)
                .repositoryName("user/repo")
                .pipelineId(20L)
                .pipelineName("default-pipe")
                .commitHash("0123456789abcdef0123456789abcdef01234567")
                .branch("main")
                .executionToken("token-100-abc")
                .build();
    }

    @Test
    @DisplayName("1. Adapter reports engine type JENKINS")
    void testGetEngineType() {
        assertThat(adapter.getEngineType()).isEqualTo(BuildEngineType.JENKINS);
    }

    @Test
    @DisplayName("2. Adapter registers in BuildExecutionAdapterRegistry")
    void testAdapterRegistryIntegration() {
        BuildExecutionAdapterRegistry registry = new BuildExecutionAdapterRegistry(List.of(adapter));
        assertThat(registry.getAdapter(BuildEngineType.JENKINS)).isPresent();
        assertThat(registry.getAdapter(BuildEngineType.JENKINS).get()).isSameAs(adapter);
    }

    @Test
    @DisplayName("3. isAvailable reflects Jenkins connectivity")
    void testIsAvailable() {
        when(jenkinsService.isConnected()).thenReturn(true);
        assertThat(adapter.isAvailable()).isTrue();

        when(jenkinsService.isConnected()).thenReturn(false);
        assertThat(adapter.isAvailable()).isFalse();

        when(jenkinsService.isConnected()).thenThrow(new RuntimeException("Connection error"));
        assertThat(adapter.isAvailable()).isFalse();
    }

    @Test
    @DisplayName("4. Successful trigger returns nonterminal QUEUED result immediately without waiting")
    void testExecute_SuccessfulTrigger_ReturnsQueued() {
        when(admissionGate.isAdmittingBuilds()).thenReturn(true);

        Build queuedBuild = Build.builder()
                .id(100L)
                .buildNumber(1)
                .status(BuildStatus.QUEUED)
                .jenkinsQueueId(42L)
                .jenkinsQueueUrl("http://jenkins:8080/queue/item/42/")
                .build();
        when(jenkinsService.triggerPlatformBuild(eq(1L), eq(100L), anyMap())).thenReturn(queuedBuild);

        BuildExecutionResult result = adapter.execute(validContext);

        assertThat(result).isNotNull();
        assertThat(result.getBuildId()).isEqualTo(100L);
        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.QUEUED);
        assertThat(result.getEngineType()).isEqualTo(BuildEngineType.JENKINS);
        assertThat(result.isTerminal()).isFalse();
        assertThat(result.isQueued()).isTrue();
        assertThat(result.getCompletedAt()).isNull();

        // Verify queue coordinates and correlation parameter in metadata
        assertThat(result.getExecutionMetadata())
                .containsEntry("jenkinsQueueId", "42")
                .containsEntry("jenkinsQueueUrl", "http://jenkins:8080/queue/item/42/")
                .containsEntry(JenkinsPipelineXmlGenerator.CORRELATION_PARAM_NAME, "100")
                .containsEntry("executionToken", "token-100-abc");

        verify(jenkinsService).triggerPlatformBuild(eq(1L), eq(100L), anyMap());
    }

    @Test
    @DisplayName("5. Locked admission gate prevents adapter execution and returns blocked result")
    void testExecute_AdmissionGateLocked_ReturnsBlockedResult() {
        when(admissionGate.isAdmittingBuilds()).thenReturn(false);
        when(admissionGate.getLockReason()).thenReturn("Manual security maintenance lock");

        BuildExecutionResult result = adapter.execute(validContext);

        assertThat(result).isNotNull();
        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.FAILED);
        assertThat(result.isAdmissionBlocked()).isTrue();
        assertThat(result.getErrorMessage()).contains("Manual security maintenance lock");
        verifyNoInteractions(jenkinsService);
    }

    @Test
    @DisplayName("6. Admission gate throws BuildAdmissionRejectedException maps to blocked result")
    void testExecute_AdmissionGateException_ReturnsBlockedResult() {
        when(admissionGate.isAdmittingBuilds()).thenReturn(true);
        when(jenkinsService.triggerPlatformBuild(anyLong(), anyLong(), anyMap()))
                .thenThrow(new BuildAdmissionRejectedException("build-100", BuildAdmissionState.LOCKED, "Startup baseline lock"));

        BuildExecutionResult result = adapter.execute(validContext);

        assertThat(result).isNotNull();
        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.FAILED);
        assertThat(result.isAdmissionBlocked()).isTrue();
        assertThat(result.getErrorMessage()).contains("Startup baseline lock");
    }

    @Test
    @DisplayName("7. Ambiguous Jenkins trigger timeout maps to UNCERTAIN without auto-retry")
    void testExecute_JenkinsTimeout_ReturnsUncertain() {
        when(admissionGate.isAdmittingBuilds()).thenReturn(true);
        when(jenkinsService.triggerPlatformBuild(eq(1L), eq(100L), anyMap()))
                .thenThrow(new JenkinsTimeoutException("Read timed out waiting for Jenkins header", "trigger-100", null));

        BuildExecutionResult result = adapter.execute(validContext);

        assertThat(result).isNotNull();
        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.UNCERTAIN);
        assertThat(result.isTerminal()).isTrue();
        assertThat(result.getErrorMessage()).contains("Read timed out waiting for Jenkins header");
        assertThat(result.getExecutionMetadata()).containsKey("uncertainReason");
    }

    @Test
    @DisplayName("8. In-flight cancellation conflict maps to ABORTED")
    void testExecute_CancellationConflict_ReturnsAborted() {
        when(admissionGate.isAdmittingBuilds()).thenReturn(true);
        when(jenkinsService.triggerPlatformBuild(eq(1L), eq(100L), anyMap()))
                .thenThrow(new ResourceConflictException("Build #1 was cancelled before trigger was submitted to Jenkins"));

        BuildExecutionResult result = adapter.execute(validContext);

        assertThat(result).isNotNull();
        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.ABORTED);
        assertThat(result.isTerminal()).isTrue();
        assertThat(result.getErrorMessage()).contains("cancelled before trigger was submitted");
    }

    @Test
    @DisplayName("9. General trigger failure maps to FAILED")
    void testExecute_GeneralFailure_ReturnsFailed() {
        when(admissionGate.isAdmittingBuilds()).thenReturn(true);
        when(jenkinsService.triggerPlatformBuild(eq(1L), eq(100L), anyMap()))
                .thenThrow(new JenkinsServerException("Jenkins controller returned HTTP 500"));

        BuildExecutionResult result = adapter.execute(validContext);

        assertThat(result).isNotNull();
        assertThat(result.getFinalStatus()).isEqualTo(BuildStatus.FAILED);
        assertThat(result.isTerminal()).isTrue();
        assertThat(result.getErrorMessage()).contains("HTTP 500");
    }

    @Test
    @DisplayName("10. Cancel with registered executionToken delegates to jenkinsService.cancelBuild")
    void testCancel_WithRegisteredToken_DelegatesToService() {
        when(admissionGate.isAdmittingBuilds()).thenReturn(true);

        Build queuedBuild = Build.builder()
                .id(100L)
                .status(BuildStatus.QUEUED)
                .jenkinsQueueId(42L)
                .build();
        when(jenkinsService.triggerPlatformBuild(eq(1L), eq(100L), anyMap())).thenReturn(queuedBuild);

        // Execute to register token
        adapter.execute(validContext);

        Build abortedBuild = Build.builder().id(100L).status(BuildStatus.ABORTED).build();
        when(jenkinsService.cancelBuild(1L, 100L)).thenReturn(abortedBuild);

        boolean cancelled = adapter.cancel("token-100-abc");

        assertThat(cancelled).isTrue();
        verify(jenkinsService).cancelBuild(1L, 100L);
    }

    @Test
    @DisplayName("11. Cancel with fallback numeric build ID delegates to jenkinsService.cancelBuild")
    void testCancel_WithNumericBuildIdFallback_DelegatesToService() {
        User user = User.builder().id(5L).build();
        Build build = Build.builder().id(200L).user(user).status(BuildStatus.QUEUED).build();
        when(buildRepository.findById(200L)).thenReturn(Optional.of(build));

        Build abortedBuild = Build.builder().id(200L).status(BuildStatus.ABORTED).build();
        when(jenkinsService.cancelBuild(5L, 200L)).thenReturn(abortedBuild);

        boolean cancelled = adapter.cancel("200");

        assertThat(cancelled).isTrue();
        verify(jenkinsService).cancelBuild(5L, 200L);
    }

    @Test
    @DisplayName("12. Null or invalid execution context throws IllegalArgumentException")
    void testExecute_InvalidContext_ThrowsException() {
        assertThatThrownBy(() -> adapter.execute(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("BuildExecutionContext cannot be null");

        BuildExecutionContext invalidContext = mock(BuildExecutionContext.class);
        when(invalidContext.getBuildId()).thenReturn(100L);
        when(invalidContext.getTenantUserId()).thenReturn(-1L);

        assertThatThrownBy(() -> adapter.execute(invalidContext))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Invalid build ID");
    }
}

