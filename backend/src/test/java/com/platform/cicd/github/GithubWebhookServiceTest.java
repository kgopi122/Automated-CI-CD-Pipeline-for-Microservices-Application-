package com.platform.cicd.github;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildService;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.pipeline.PipelineRepository;
import com.platform.cicd.pipeline.PipelineTriggerType;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.repository.RepositoryConfiguration;
import com.platform.cicd.repository.RepositoryRepository;
import com.platform.cicd.user.User;
import com.platform.cicd.docker.resource.BuildAdmissionRejectedException;
import com.platform.cicd.docker.resource.BuildAdmissionState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.Spy;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.security.authentication.BadCredentialsException;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class GithubWebhookServiceTest {

    @Mock
    private WebhookDeliveryRepository webhookDeliveryRepository;

    @Mock
    private WebhookDeliveryService webhookDeliveryService;

    @Mock
    private WebhookPayloadService webhookPayloadService;

    @Mock
    private RepositoryRepository repositoryRepository;

    @Mock
    private PipelineRepository pipelineRepository;

    @Mock
    private BuildService buildService;

    @Mock
    private com.platform.cicd.build.BuildRepository buildRepository;

    @Mock
    private GithubWebhookSignatureService signatureService;

    @Spy
    private ObjectMapper objectMapper = new ObjectMapper();

    @InjectMocks
    private GithubWebhookService githubWebhookService;

    private User testUser;
    private Repository testRepo;
    private RepositoryConfiguration testConfig;
    private WebhookDelivery testDelivery;

    @BeforeEach
    void setUp() {
        testUser = User.builder()
                .id(1L)
                .username("testuser")
                .email("test@example.com")
                .build();

        testConfig = RepositoryConfiguration.builder()
                .id(10L)
                .autoDeployEnabled(true)
                .autoDeployBranch("main")
                .build();

        testRepo = Repository.builder()
                .id(100L)
                .githubRepoId(987654L)
                .repoName("my-app")
                .fullName("testuser/my-app")
                .defaultBranch("main")
                .user(testUser)
                .configuration(testConfig)
                .isActive(true)
                .build();

        testConfig.setRepository(testRepo);

        testDelivery = WebhookDelivery.builder()
                .id(500L)
                .deliveryId("delivery-123")
                .eventType("push")
                .senderUsername("octocat")
                .repository(testRepo)
                .signatureVerified(true)
                .processingStatus(WebhookProcessingStatus.PROCESSING)
                .attemptCount(1)
                .maxAttempts(3)
                .build();
    }

    @Test
    @DisplayName("Should process push event and create Build record with correct metadata when branch matches and PUSH pipeline is configured")
    void processWebhook_Push_Success_CreatesBuild() {
        String payloadJson = """
                {
                  "ref": "refs/heads/main",
                  "after": "b656eed8c50c8b00c00c7e163d76e4806a6b57fb",
                  "deleted": false,
                  "head_commit": {
                    "id": "b656eed8c50c8b00c00c7e163d76e4806a6b57fb",
                    "message": "Add CI pipeline configuration",
                    "author": {
                      "name": "Monalisa Octocat",
                      "username": "monalisa"
                    }
                  },
                  "repository": {
                    "id": 987654,
                    "name": "my-app",
                    "full_name": "testuser/my-app"
                  },
                  "sender": {
                    "login": "octocat"
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        when(webhookDeliveryRepository.existsByDeliveryId("delivery-123")).thenReturn(false);
        when(repositoryRepository.findByGithubRepoIdAndIsActiveTrue(987654L)).thenReturn(List.of(testRepo));
        when(webhookDeliveryService.registerDelivery(eq(100L), eq("delivery-123"), eq("push"), eq("octocat"), eq(true)))
                .thenReturn(testDelivery);

        Pipeline pushPipeline = Pipeline.builder()
                .id(200L)
                .triggerType(PipelineTriggerType.PUSH)
                .user(testUser)
                .repository(testRepo)
                .build();
        when(pipelineRepository.findByRepositoryIdAndUserId(100L, 1L)).thenReturn(List.of(pushPipeline));

        Build createdBuild = Build.builder()
                .id(888L)
                .buildNumber(1)
                .pipeline(pushPipeline)
                .user(testUser)
                .repository(testRepo)
                .commitHash("b656eed8c50c8b00c00c7e163d76e4806a6b57fb")
                .commitMessage("Add CI pipeline configuration")
                .commitAuthor("Monalisa Octocat")
                .branch("main")
                .status(BuildStatus.PENDING)
                .build();
        when(buildService.createBuild(eq(1L), eq(200L), eq("b656eed8c50c8b00c00c7e163d76e4806a6b57fb"),
                eq("Add CI pipeline configuration"), eq("Monalisa Octocat"), eq("main"), any()))
                .thenReturn(createdBuild);

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-123", "push", payloadBytes);

        assertNotNull(response);
        assertEquals("PROCESSED", response.getStatus());
        assertEquals("delivery-123", response.getDeliveryId());

        verify(webhookPayloadService).savePayload(eq(500L), anyString());
        verify(buildService).createBuild(
                eq(1L),
                eq(200L),
                eq("b656eed8c50c8b00c00c7e163d76e4806a6b57fb"),
                eq("Add CI pipeline configuration"),
                eq("Monalisa Octocat"),
                eq("main"),
                eq(testDelivery)
        );
        verify(webhookDeliveryService).updateProcessingStatus(eq(500L), eq(WebhookProcessingStatus.PROCESSED), any());
    }

    @Test
    @DisplayName("Should fallback to after SHA and sender when head_commit is null")
    void processWebhook_Push_FallbackToAfterSha_CreatesBuild() {
        String payloadJson = """
                {
                  "ref": "refs/heads/main",
                  "after": "aabbccddeeff00112233445566778899aabbccdd",
                  "deleted": false,
                  "repository": {
                    "id": 987654
                  },
                  "sender": {
                    "login": "octocat"
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        when(webhookDeliveryRepository.existsByDeliveryId("delivery-fallback")).thenReturn(false);
        when(repositoryRepository.findByGithubRepoIdAndIsActiveTrue(987654L)).thenReturn(List.of(testRepo));
        when(webhookDeliveryService.registerDelivery(eq(100L), eq("delivery-fallback"), eq("push"), eq("octocat"), eq(true)))
                .thenReturn(testDelivery);

        Pipeline pushPipeline = Pipeline.builder()
                .id(200L)
                .triggerType(PipelineTriggerType.PUSH)
                .user(testUser)
                .repository(testRepo)
                .build();
        when(pipelineRepository.findByRepositoryIdAndUserId(100L, 1L)).thenReturn(List.of(pushPipeline));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-fallback", "push", payloadBytes);

        assertEquals("PROCESSED", response.getStatus());
        verify(buildService).createBuild(
                eq(1L),
                eq(200L),
                eq("aabbccddeeff00112233445566778899aabbccdd"),
                eq("Push to main"),
                eq("octocat"),
                eq("main"),
                eq(testDelivery)
        );
    }

    @Test
    @DisplayName("Should create build for each matching PUSH pipeline in the repository")
    void processWebhook_Push_MultiplePipelines_CreatesBuildForEach() {
        String payloadJson = """
                {
                  "ref": "refs/heads/main",
                  "after": "1111222233334444555566667777888899990000",
                  "deleted": false,
                  "repository": {
                    "id": 987654
                  },
                  "sender": {
                    "login": "octocat"
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        when(webhookDeliveryRepository.existsByDeliveryId("delivery-multi")).thenReturn(false);
        when(repositoryRepository.findByGithubRepoIdAndIsActiveTrue(987654L)).thenReturn(List.of(testRepo));
        when(webhookDeliveryService.registerDelivery(eq(100L), eq("delivery-multi"), eq("push"), eq("octocat"), eq(true)))
                .thenReturn(testDelivery);

        Pipeline p1 = Pipeline.builder().id(201L).triggerType(PipelineTriggerType.PUSH).build();
        Pipeline p2 = Pipeline.builder().id(202L).triggerType(PipelineTriggerType.PUSH).build();
        when(pipelineRepository.findByRepositoryIdAndUserId(100L, 1L)).thenReturn(List.of(p1, p2));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-multi", "push", payloadBytes);

        assertEquals("PROCESSED", response.getStatus());
        verify(buildService, times(1)).createBuild(eq(1L), eq(201L), anyString(), anyString(), anyString(), eq("main"), eq(testDelivery));
        verify(buildService, times(1)).createBuild(eq(1L), eq(202L), anyString(), anyString(), anyString(), eq("main"), eq(testDelivery));
    }

    @Test
    @DisplayName("Should ignore push event and not create build when auto-deploy branch does not match")
    void processWebhook_Push_BranchMismatch_DoesNotCreateBuild() {
        String payloadJson = """
                {
                  "ref": "refs/heads/feature-xyz",
                  "after": "b656eed8c50c8b00c00c7e163d76e4806a6b57fb",
                  "deleted": false,
                  "repository": {
                    "id": 987654
                  },
                  "sender": {
                    "login": "octocat"
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        when(webhookDeliveryRepository.existsByDeliveryId("delivery-123")).thenReturn(false);
        when(repositoryRepository.findByGithubRepoIdAndIsActiveTrue(987654L)).thenReturn(List.of(testRepo));
        when(webhookDeliveryService.registerDelivery(eq(100L), eq("delivery-123"), eq("push"), eq("octocat"), eq(true)))
                .thenReturn(testDelivery);

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-123", "push", payloadBytes);

        assertEquals("IGNORED", response.getStatus());
        verify(buildService, never()).createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString(), any());
        verify(webhookDeliveryService).updateProcessingStatus(eq(500L), eq(WebhookProcessingStatus.IGNORED), anyString());
    }

    @Test
    @DisplayName("Should ignore push event and not create build when branch is deleted")
    void processWebhook_Push_BranchDeleted_DoesNotCreateBuild() {
        String payloadJson = """
                {
                  "ref": "refs/heads/temp-branch",
                  "deleted": true,
                  "repository": {
                    "id": 987654
                  },
                  "sender": {
                    "login": "octocat"
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        when(webhookDeliveryRepository.existsByDeliveryId("delivery-123")).thenReturn(false);
        when(repositoryRepository.findByGithubRepoIdAndIsActiveTrue(987654L)).thenReturn(List.of(testRepo));
        when(webhookDeliveryService.registerDelivery(eq(100L), eq("delivery-123"), eq("push"), eq("octocat"), eq(true)))
                .thenReturn(testDelivery);

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-123", "push", payloadBytes);

        assertEquals("IGNORED", response.getStatus());
        verify(buildService, never()).createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString(), any());
        verify(webhookDeliveryService).updateProcessingStatus(eq(500L), eq(WebhookProcessingStatus.IGNORED), eq("Branch deletion push event ignored"));
    }

    @Test
    @DisplayName("Should process pull_request event and create Build record when action is opened and PULL_REQUEST pipeline is configured")
    void processWebhook_PullRequest_Success_CreatesBuild() {
        String payloadJson = """
                {
                  "action": "opened",
                  "repository": {
                    "id": 987654
                  },
                  "sender": {
                    "login": "octocat"
                  },
                  "pull_request": {
                    "id": 1,
                    "number": 42,
                    "title": "Add OAuth2 linking",
                    "user": {
                      "login": "contributor"
                    },
                    "head": {
                      "ref": "feature/oauth",
                      "sha": "c0ffee1234567890abcdef1234567890abcdef12"
                    }
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        when(webhookDeliveryRepository.existsByDeliveryId("delivery-pr-1")).thenReturn(false);
        when(repositoryRepository.findByGithubRepoIdAndIsActiveTrue(987654L)).thenReturn(List.of(testRepo));
        when(webhookDeliveryService.registerDelivery(eq(100L), eq("delivery-pr-1"), eq("pull_request"), eq("octocat"), eq(true)))
                .thenReturn(testDelivery);

        Pipeline prPipeline = Pipeline.builder()
                .id(201L)
                .triggerType(PipelineTriggerType.PULL_REQUEST)
                .user(testUser)
                .repository(testRepo)
                .build();
        when(pipelineRepository.findByRepositoryIdAndUserId(100L, 1L)).thenReturn(List.of(prPipeline));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-pr-1", "pull_request", payloadBytes);

        assertEquals("PROCESSED", response.getStatus());
        verify(buildService).createBuild(
                eq(1L),
                eq(201L),
                eq("c0ffee1234567890abcdef1234567890abcdef12"),
                eq("Add OAuth2 linking"),
                eq("contributor"),
                eq("feature/oauth"),
                eq(testDelivery)
        );
        verify(webhookDeliveryService).updateProcessingStatus(eq(500L), eq(WebhookProcessingStatus.PROCESSED), any());
    }

    @Test
    @DisplayName("Should ignore pull_request event and not create build when PULL_REQUEST trigger is not configured")
    void processWebhook_PullRequest_NoTrigger_DoesNotCreateBuild() {
        String payloadJson = """
                {
                  "action": "opened",
                  "repository": {
                    "id": 987654
                  },
                  "sender": {
                    "login": "octocat"
                  },
                  "pull_request": {
                    "id": 1,
                    "title": "PR without trigger",
                    "head": {
                      "ref": "feature/abc",
                      "sha": "abcdef1234567890abcdef1234567890abcdef12"
                    }
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        when(webhookDeliveryRepository.existsByDeliveryId("delivery-pr-1")).thenReturn(false);
        when(repositoryRepository.findByGithubRepoIdAndIsActiveTrue(987654L)).thenReturn(List.of(testRepo));
        when(webhookDeliveryService.registerDelivery(eq(100L), eq("delivery-pr-1"), eq("pull_request"), eq("octocat"), eq(true)))
                .thenReturn(testDelivery);

        Pipeline manualPipeline = Pipeline.builder()
                .id(202L)
                .triggerType(PipelineTriggerType.MANUAL)
                .build();
        when(pipelineRepository.findByRepositoryIdAndUserId(100L, 1L)).thenReturn(List.of(manualPipeline));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-pr-1", "pull_request", payloadBytes);

        assertEquals("IGNORED", response.getStatus());
        verify(buildService, never()).createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
        verify(webhookDeliveryService).updateProcessingStatus(eq(500L), eq(WebhookProcessingStatus.IGNORED), eq("Pull request trigger not enabled for repository"));
    }

    @Test
    @DisplayName("Should ignore pull_request event and not create build for unsupported action like closed")
    void processWebhook_PullRequest_ClosedAction_DoesNotCreateBuild() {
        String payloadJson = """
                {
                  "action": "closed",
                  "repository": {
                    "id": 987654
                  },
                  "sender": {
                    "login": "octocat"
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        when(webhookDeliveryRepository.existsByDeliveryId("delivery-pr-1")).thenReturn(false);
        when(repositoryRepository.findByGithubRepoIdAndIsActiveTrue(987654L)).thenReturn(List.of(testRepo));
        when(webhookDeliveryService.registerDelivery(eq(100L), eq("delivery-pr-1"), eq("pull_request"), eq("octocat"), eq(true)))
                .thenReturn(testDelivery);

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-pr-1", "pull_request", payloadBytes);

        assertEquals("IGNORED", response.getStatus());
        verify(buildService, never()).createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
        verify(webhookDeliveryService).updateProcessingStatus(eq(500L), eq(WebhookProcessingStatus.IGNORED), eq("Unsupported pull request action: closed"));
    }

    @Test
    @DisplayName("Should return duplicate status for already received delivery ID without registering or creating builds")
    void processWebhook_DuplicateDeliveryId_DoesNotCreateBuild() {
        when(webhookDeliveryRepository.existsByDeliveryId("delivery-existing")).thenReturn(true);

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-existing", "push", "{}".getBytes(StandardCharsets.UTF_8));

        assertEquals("DUPLICATE", response.getStatus());
        verify(webhookDeliveryService, never()).registerDelivery(anyLong(), anyString(), anyString(), anyString(), anyBoolean());
        verify(buildService, never()).createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("Should ignore webhook and not create build when repository is unlinked or inactive")
    void processWebhook_UnlinkedRepository_DoesNotCreateBuild() {
        String payloadJson = """
                {
                  "repository": {
                    "id": 112233
                  },
                  "sender": {
                    "login": "octocat"
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        when(webhookDeliveryRepository.existsByDeliveryId("delivery-new")).thenReturn(false);
        when(repositoryRepository.findByGithubRepoIdAndIsActiveTrue(112233L)).thenReturn(List.of());

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-new", "push", payloadBytes);

        assertEquals("IGNORED", response.getStatus());
        verify(webhookDeliveryService, never()).registerDelivery(anyLong(), anyString(), anyString(), anyString(), anyBoolean());
        verify(buildService, never()).createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("Should process ping event successfully without creating a build")
    void processWebhook_Ping_Success_DoesNotCreateBuild() {
        String payloadJson = """
                {
                  "zen": "Non-blocking is better than blocking.",
                  "repository": {
                    "id": 987654
                  },
                  "sender": {
                    "login": "octocat"
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        when(webhookDeliveryRepository.existsByDeliveryId("delivery-ping")).thenReturn(false);
        when(repositoryRepository.findByGithubRepoIdAndIsActiveTrue(987654L)).thenReturn(List.of(testRepo));
        when(webhookDeliveryService.registerDelivery(eq(100L), eq("delivery-ping"), eq("ping"), eq("octocat"), eq(true)))
                .thenReturn(testDelivery);

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-ping", "ping", payloadBytes);

        assertEquals("PROCESSED", response.getStatus());
        verify(webhookDeliveryService).updateProcessingStatus(eq(500L), eq(WebhookProcessingStatus.PROCESSED), eq("Ping acknowledged"));
        verify(buildService, never()).createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("Should throw BadCredentialsException on invalid signature in overloaded method and never create builds")
    void processWebhook_InvalidSignature_ThrowsBadCredentialsException() {
        byte[] payload = "{}".getBytes(StandardCharsets.UTF_8);
        when(signatureService.verifySignature(payload, "sha256=invalid")).thenReturn(false);

        assertThrows(BadCredentialsException.class, () ->
                githubWebhookService.processWebhook("delivery-1", "push", "sha256=invalid", payload));

        verify(webhookDeliveryService, never()).registerDelivery(anyLong(), anyString(), anyString(), anyString(), anyBoolean());
        verify(buildService, never()).createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("Should handle concurrent duplicate delivery gracefully and never create builds")
    void processWebhook_ConcurrentDuplicate_Handled() {
        String payloadJson = """
                {
                  "ref": "refs/heads/main",
                  "repository": {
                    "id": 987654
                  },
                  "sender": {
                    "login": "octocat"
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        when(webhookDeliveryRepository.existsByDeliveryId("delivery-concurrent")).thenReturn(false);
        when(repositoryRepository.findByGithubRepoIdAndIsActiveTrue(987654L)).thenReturn(List.of(testRepo));
        when(webhookDeliveryService.registerDelivery(eq(100L), eq("delivery-concurrent"), eq("push"), eq("octocat"), eq(true)))
                .thenThrow(new ResourceConflictException("Duplicate webhook delivery ID received: delivery-concurrent"));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-concurrent", "push", payloadBytes);

        assertEquals("DUPLICATE", response.getStatus());
        verify(webhookPayloadService, never()).savePayload(anyLong(), anyString());
        verify(buildService, never()).createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("Should retain delivery and payload audit records and mark ADMISSION_BLOCKED when admission gate is locked on push event")
    void processWebhook_Push_AdmissionBlocked_RetainsAuditAndReturnsAdmissionBlocked() {
        String payloadJson = """
                {
                  "ref": "refs/heads/main",
                  "after": "b656eed8c50c8b00c00c7e163d76e4806a6b57fb",
                  "repository": {
                    "id": 987654
                  },
                  "sender": {
                    "login": "octocat"
                  },
                  "head_commit": {
                    "id": "b656eed8c50c8b00c00c7e163d76e4806a6b57fb",
                    "message": "fix: security patch",
                    "author": {
                      "name": "Octocat"
                    }
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        Pipeline pushPipeline = Pipeline.builder()
                .id(200L)
                .triggerType(PipelineTriggerType.PUSH)
                .build();

        when(webhookDeliveryRepository.existsByDeliveryId("delivery-blocked-push")).thenReturn(false);
        when(repositoryRepository.findByGithubRepoIdAndIsActiveTrue(987654L)).thenReturn(List.of(testRepo));
        when(webhookDeliveryService.registerDelivery(eq(100L), eq("delivery-blocked-push"), eq("push"), eq("octocat"), eq(true)))
                .thenReturn(testDelivery);
        when(pipelineRepository.findByRepositoryIdAndUserId(100L, 1L)).thenReturn(List.of(pushPipeline));
        when(buildService.createBuild(eq(1L), eq(200L), eq("b656eed8c50c8b00c00c7e163d76e4806a6b57fb"), eq("fix: security patch"), eq("Octocat"), eq("main"), any()))
                .thenThrow(new BuildAdmissionRejectedException("pipeline-200", BuildAdmissionState.LOCKED, "Security baseline: LOCKED"));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-blocked-push", "push", payloadBytes);

        assertNotNull(response);
        assertEquals("ADMISSION_BLOCKED", response.getStatus());
        assertEquals("delivery-blocked-push", response.getDeliveryId());
        assertTrue(response.getMessage().contains("Build admission blocked by security gate"));
        assertTrue(response.getMessage().contains("pipeline-200"));

        // Audit records must be retained: delivery registered and payload saved
        verify(webhookDeliveryService).registerDelivery(eq(100L), eq("delivery-blocked-push"), eq("push"), eq("octocat"), eq(true));
        verify(webhookPayloadService).savePayload(eq(500L), anyString());

        // Processing status must be updated to ADMISSION_BLOCKED with gate details, not FAILED or IGNORED
        verify(webhookDeliveryService).updateProcessingStatus(
                eq(500L),
                eq(WebhookProcessingStatus.ADMISSION_BLOCKED),
                argThat(msg -> msg.contains("Build admission blocked") && msg.contains("LOCKED"))
        );
    }

    @Test
    @DisplayName("Should retain delivery and payload audit records and mark ADMISSION_BLOCKED when admission gate is locked on pull_request event")
    void processWebhook_PullRequest_AdmissionBlocked_RetainsAuditAndReturnsAdmissionBlocked() {
        String payloadJson = """
                {
                  "action": "opened",
                  "repository": {
                    "id": 987654
                  },
                  "sender": {
                    "login": "octocat"
                  },
                  "pull_request": {
                    "title": "Add feature",
                    "head": {
                      "ref": "feature-branch",
                      "sha": "a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"
                    },
                    "user": {
                      "login": "contributor"
                    }
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        Pipeline prPipeline = Pipeline.builder()
                .id(300L)
                .triggerType(PipelineTriggerType.PULL_REQUEST)
                .build();

        when(webhookDeliveryRepository.existsByDeliveryId("delivery-blocked-pr")).thenReturn(false);
        when(repositoryRepository.findByGithubRepoIdAndIsActiveTrue(987654L)).thenReturn(List.of(testRepo));
        when(webhookDeliveryService.registerDelivery(eq(100L), eq("delivery-blocked-pr"), eq("pull_request"), eq("octocat"), eq(true)))
                .thenReturn(testDelivery);
        when(pipelineRepository.findByRepositoryIdAndUserId(100L, 1L)).thenReturn(List.of(prPipeline));
        when(buildService.createBuild(eq(1L), eq(300L), eq("a1b2c3d4e5f6a1b2c3d4e5f6a1b2c3d4e5f6a1b2"), eq("Add feature"), eq("contributor"), eq("feature-branch"), any()))
                .thenThrow(new BuildAdmissionRejectedException("pipeline-300", BuildAdmissionState.LOCKED, "Security baseline: LOCKED"));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-blocked-pr", "pull_request", payloadBytes);

        assertNotNull(response);
        assertEquals("ADMISSION_BLOCKED", response.getStatus());
        assertEquals("delivery-blocked-pr", response.getDeliveryId());
        assertTrue(response.getMessage().contains("Build admission blocked by security gate"));

        verify(webhookDeliveryService).registerDelivery(eq(100L), eq("delivery-blocked-pr"), eq("pull_request"), eq("octocat"), eq(true));
        verify(webhookPayloadService).savePayload(eq(500L), anyString());

        verify(webhookDeliveryService).updateProcessingStatus(
                eq(500L),
                eq(WebhookProcessingStatus.ADMISSION_BLOCKED),
                argThat(msg -> msg.contains("Build admission blocked") && msg.contains("LOCKED"))
        );
    }

    @Test
    @DisplayName("Should mark FAILED and not mislabel as ADMISSION_BLOCKED on unrelated IllegalStateException")
    void processWebhook_Push_UnrelatedIllegalStateException_MarksFailedAndDoesNotMislableAsAdmissionBlocked() {
        String payloadJson = """
                {
                  "ref": "refs/heads/main",
                  "after": "b656eed8c50c8b00c00c7e163d76e4806a6b57fb",
                  "repository": {
                    "id": 987654
                  },
                  "sender": {
                    "login": "octocat"
                  },
                  "head_commit": {
                    "id": "b656eed8c50c8b00c00c7e163d76e4806a6b57fb",
                    "message": "fix: bug",
                    "author": {
                      "name": "Octocat"
                    }
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        Pipeline pushPipeline = Pipeline.builder()
                .id(200L)
                .triggerType(PipelineTriggerType.PUSH)
                .build();

        when(webhookDeliveryRepository.existsByDeliveryId("delivery-unrelated-error")).thenReturn(false);
        when(repositoryRepository.findByGithubRepoIdAndIsActiveTrue(987654L)).thenReturn(List.of(testRepo));
        when(webhookDeliveryService.registerDelivery(eq(100L), eq("delivery-unrelated-error"), eq("push"), eq("octocat"), eq(true)))
                .thenReturn(testDelivery);
        when(pipelineRepository.findByRepositoryIdAndUserId(100L, 1L)).thenReturn(List.of(pushPipeline));
        when(buildService.createBuild(eq(1L), eq(200L), eq("b656eed8c50c8b00c00c7e163d76e4806a6b57fb"), eq("fix: bug"), eq("Octocat"), eq("main"), any()))
                .thenThrow(new IllegalStateException("Unrelated pipeline configuration invalid"));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-unrelated-error", "push", payloadBytes);

        assertNotNull(response);
        assertEquals("FAILED", response.getStatus());
        assertEquals("delivery-unrelated-error", response.getDeliveryId());
        assertTrue(response.getMessage().contains("Build creation failed"));
        assertTrue(response.getMessage().contains("Unrelated pipeline configuration invalid"));

        // Audit records must remain retained
        verify(webhookDeliveryService).registerDelivery(eq(100L), eq("delivery-unrelated-error"), eq("push"), eq("octocat"), eq(true));
        verify(webhookPayloadService).savePayload(eq(500L), anyString());

        // Processing status must be updated to FAILED, not ADMISSION_BLOCKED
        verify(webhookDeliveryService).updateProcessingStatus(
                eq(500L),
                eq(WebhookProcessingStatus.FAILED),
                argThat(msg -> msg.contains("Unrelated pipeline configuration invalid"))
        );
        verify(webhookDeliveryService, never()).updateProcessingStatus(
                eq(500L),
                eq(WebhookProcessingStatus.ADMISSION_BLOCKED),
                anyString()
        );
    }

    @Test
    @DisplayName("Should mark RETRY_PENDING and schedule retry on transient database failure during build creation")
    void processWebhook_Push_TransientDatabaseFailure_MarksRetryPendingAndSchedulesRetry() {
        String payloadJson = """
                {
                  "ref": "refs/heads/main",
                  "after": "b656eed8c50c8b00c00c7e163d76e4806a6b57fb",
                  "repository": {
                    "id": 987654
                  },
                  "sender": {
                    "login": "octocat"
                  },
                  "head_commit": {
                    "id": "b656eed8c50c8b00c00c7e163d76e4806a6b57fb",
                    "message": "fix: bug",
                    "author": {
                      "name": "Octocat"
                    }
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        Pipeline pushPipeline = Pipeline.builder()
                .id(200L)
                .triggerType(PipelineTriggerType.PUSH)
                .build();

        when(webhookDeliveryRepository.existsByDeliveryId("delivery-transient-error")).thenReturn(false);
        when(repositoryRepository.findByGithubRepoIdAndIsActiveTrue(987654L)).thenReturn(List.of(testRepo));
        when(webhookDeliveryService.registerDelivery(eq(100L), eq("delivery-transient-error"), eq("push"), eq("octocat"), eq(true)))
                .thenReturn(testDelivery);
        when(pipelineRepository.findByRepositoryIdAndUserId(100L, 1L)).thenReturn(List.of(pushPipeline));
        when(buildService.createBuild(eq(1L), eq(200L), eq("b656eed8c50c8b00c00c7e163d76e4806a6b57fb"), eq("fix: bug"), eq("Octocat"), eq("main"), any()))
                .thenThrow(new CannotAcquireLockException("Database lock acquisition timeout"));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-transient-error", "push", payloadBytes);

        assertNotNull(response);
        assertEquals("RETRY_PENDING", response.getStatus());
        assertEquals("delivery-transient-error", response.getDeliveryId());
        assertTrue(response.getMessage().contains("Transient failure during build creation; scheduled for retry"));

        // Audit records must remain retained
        verify(webhookDeliveryService).registerDelivery(eq(100L), eq("delivery-transient-error"), eq("push"), eq("octocat"), eq(true));
        verify(webhookPayloadService).savePayload(eq(500L), anyString());

        // Processing status must be updated to RETRY_PENDING with backoff, not FAILED or ADMISSION_BLOCKED
        verify(webhookDeliveryService).markForRetry(
                eq(500L),
                any(java.time.Instant.class),
                argThat(msg -> msg.contains("Database lock acquisition timeout"))
        );
        verify(webhookDeliveryService, never()).updateProcessingStatus(
                eq(500L),
                eq(WebhookProcessingStatus.ADMISSION_BLOCKED),
                anyString()
        );
    }

    @Test
    @DisplayName("Should mark FAILED when transient database failures exhaust max retry attempts")
    void processWebhook_Push_TransientFailure_MaxAttemptsExhausted_MarksFailedPermanently() {
        String payloadJson = """
                {
                  "ref": "refs/heads/main",
                  "after": "b656eed8c50c8b00c00c7e163d76e4806a6b57fb",
                  "repository": {
                    "id": 987654
                  },
                  "sender": {
                    "login": "octocat"
                  },
                  "head_commit": {
                    "id": "b656eed8c50c8b00c00c7e163d76e4806a6b57fb",
                    "message": "fix: bug",
                    "author": {
                      "name": "Octocat"
                    }
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        Pipeline pushPipeline = Pipeline.builder()
                .id(200L)
                .triggerType(PipelineTriggerType.PUSH)
                .build();

        WebhookDelivery exhaustedDelivery = WebhookDelivery.builder()
                .id(501L)
                .deliveryId("delivery-exhausted")
                .eventType("push")
                .senderUsername("octocat")
                .repository(testRepo)
                .signatureVerified(true)
                .processingStatus(WebhookProcessingStatus.PROCESSING)
                .attemptCount(3)
                .maxAttempts(3)
                .build();

        when(webhookDeliveryRepository.existsByDeliveryId("delivery-exhausted")).thenReturn(false);
        when(repositoryRepository.findByGithubRepoIdAndIsActiveTrue(987654L)).thenReturn(List.of(testRepo));
        when(webhookDeliveryService.registerDelivery(eq(100L), eq("delivery-exhausted"), eq("push"), eq("octocat"), eq(true)))
                .thenReturn(exhaustedDelivery);
        when(pipelineRepository.findByRepositoryIdAndUserId(100L, 1L)).thenReturn(List.of(pushPipeline));
        when(buildService.createBuild(eq(1L), eq(200L), eq("b656eed8c50c8b00c00c7e163d76e4806a6b57fb"), eq("fix: bug"), eq("Octocat"), eq("main"), any()))
                .thenThrow(new CannotAcquireLockException("Database lock acquisition timeout"));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-exhausted", "push", payloadBytes);

        assertNotNull(response);
        assertEquals("FAILED", response.getStatus());
        assertEquals("delivery-exhausted", response.getDeliveryId());
        assertTrue(response.getMessage().contains("Build creation failed after max retry attempts"));

        verify(webhookDeliveryService).updateProcessingStatus(
                eq(501L),
                eq(WebhookProcessingStatus.FAILED),
                argThat(msg -> msg.contains("Max retry attempts (3) exhausted"))
        );
    }

    @Test
    @DisplayName("Should successfully process retry of RETRY_PENDING delivery and create at most one build")
    void processWebhook_Retry_Success_CreatesAtMostOneBuild() {
        String payloadJson = """
                {
                  "ref": "refs/heads/main",
                  "after": "b656eed8c50c8b00c00c7e163d76e4806a6b57fb",
                  "repository": {
                    "id": 987654
                  },
                  "sender": {
                    "login": "octocat"
                  },
                  "head_commit": {
                    "id": "b656eed8c50c8b00c00c7e163d76e4806a6b57fb",
                    "message": "fix: bug",
                    "author": {
                      "name": "Octocat"
                    }
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        Pipeline pushPipeline = Pipeline.builder()
                .id(200L)
                .triggerType(PipelineTriggerType.PUSH)
                .build();

        WebhookDelivery pendingDelivery = WebhookDelivery.builder()
                .id(502L)
                .deliveryId("delivery-retry-success")
                .eventType("push")
                .senderUsername("octocat")
                .repository(testRepo)
                .signatureVerified(true)
                .processingStatus(WebhookProcessingStatus.RETRY_PENDING)
                .nextRetryAt(Instant.now().minus(java.time.Duration.ofSeconds(5)))
                .attemptCount(1)
                .maxAttempts(3)
                .build();

        when(webhookDeliveryRepository.findByDeliveryId("delivery-retry-success")).thenReturn(Optional.of(pendingDelivery));
        when(webhookDeliveryService.claimDeliveryForRetry(502L)).thenReturn(true);
        when(pipelineRepository.findByRepositoryIdAndUserId(100L, 1L)).thenReturn(List.of(pushPipeline));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-retry-success", "push", payloadBytes);

        assertNotNull(response);
        assertEquals("PROCESSED", response.getStatus());
        assertEquals("delivery-retry-success", response.getDeliveryId());

        // Verify exactly one build was created
        verify(buildService, times(1)).createBuild(
                eq(1L), eq(200L), eq("b656eed8c50c8b00c00c7e163d76e4806a6b57fb"), eq("fix: bug"), eq("Octocat"), eq("main"), any()
        );
        verify(webhookDeliveryService).updateProcessingStatus(eq(502L), eq(WebhookProcessingStatus.PROCESSED), any());
    }

    @Test
    @DisplayName("Should return IN_FLIGHT when concurrent worker is already processing retry")
    void processWebhook_Retry_ConcurrentAttempt_ReturnsInFlight() {
        byte[] payloadBytes = "{}".getBytes(StandardCharsets.UTF_8);

        WebhookDelivery pendingDelivery = WebhookDelivery.builder()
                .id(503L)
                .deliveryId("delivery-concurrent-retry")
                .eventType("push")
                .senderUsername("octocat")
                .repository(testRepo)
                .signatureVerified(true)
                .processingStatus(WebhookProcessingStatus.RETRY_PENDING)
                .nextRetryAt(Instant.now().minus(java.time.Duration.ofSeconds(5)))
                .attemptCount(1)
                .maxAttempts(3)
                .build();

        when(webhookDeliveryRepository.findByDeliveryId("delivery-concurrent-retry")).thenReturn(Optional.of(pendingDelivery));
        // Claim returns false because another worker already claimed it
        when(webhookDeliveryService.claimDeliveryForRetry(503L)).thenReturn(false);

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-concurrent-retry", "push", payloadBytes);

        assertNotNull(response);
        assertEquals("IN_FLIGHT", response.getStatus());
        assertEquals("delivery-concurrent-retry", response.getDeliveryId());
        assertEquals("Concurrent retry attempt in progress", response.getMessage());

        verify(buildService, never()).createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("Should return IN_FLIGHT when delivery is currently in PROCESSING state")
    void processWebhook_InFlightDelivery_ReturnsInFlight() {
        byte[] payloadBytes = "{}".getBytes(StandardCharsets.UTF_8);

        WebhookDelivery inFlightDelivery = WebhookDelivery.builder()
                .id(504L)
                .deliveryId("delivery-inflight")
                .eventType("push")
                .senderUsername("octocat")
                .repository(testRepo)
                .signatureVerified(true)
                .processingStatus(WebhookProcessingStatus.PROCESSING)
                .attemptCount(1)
                .maxAttempts(3)
                .build();

        when(webhookDeliveryRepository.findByDeliveryId("delivery-inflight")).thenReturn(Optional.of(inFlightDelivery));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-inflight", "push", payloadBytes);

        assertNotNull(response);
        assertEquals("IN_FLIGHT", response.getStatus());
        assertEquals("delivery-inflight", response.getDeliveryId());
        assertEquals("Webhook delivery is currently being processed under an active lease", response.getMessage());

        verify(buildService, never()).createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("Should return DUPLICATE when retrying an already ADMISSION_BLOCKED delivery")
    void processWebhook_AdmissionBlockedRetry_ReturnsDuplicateWithoutAttemptingBuild() {
        byte[] payloadBytes = "{}".getBytes(StandardCharsets.UTF_8);

        WebhookDelivery blockedDelivery = WebhookDelivery.builder()
                .id(505L)
                .deliveryId("delivery-blocked-duplicate")
                .eventType("push")
                .senderUsername("octocat")
                .repository(testRepo)
                .signatureVerified(true)
                .processingStatus(WebhookProcessingStatus.ADMISSION_BLOCKED)
                .build();

        when(webhookDeliveryRepository.findByDeliveryId("delivery-blocked-duplicate")).thenReturn(Optional.of(blockedDelivery));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-blocked-duplicate", "push", payloadBytes);

        assertNotNull(response);
        assertEquals("DUPLICATE", response.getStatus());
        assertEquals("delivery-blocked-duplicate", response.getDeliveryId());

        verify(webhookDeliveryService, never()).registerDelivery(anyLong(), anyString(), anyString(), anyString(), anyBoolean());
        verify(buildService, never()).createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("Should return DUPLICATE on webhook retry without re-attempting build creation or creating duplicate records")
    void processWebhook_BlockedDeliveryRetry_ReturnsDuplicateWithoutReattemptingBuild() {
        byte[] payload = "{}".getBytes(StandardCharsets.UTF_8);
        when(webhookDeliveryRepository.existsByDeliveryId("delivery-blocked-push")).thenReturn(true);

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-blocked-push", "push", payload);

        assertEquals("DUPLICATE", response.getStatus());
        assertEquals("delivery-blocked-push", response.getDeliveryId());
        assertEquals("Webhook delivery already received", response.getMessage());

        verify(webhookDeliveryService, never()).registerDelivery(anyLong(), anyString(), anyString(), anyString(), anyBoolean());
        verify(webhookPayloadService, never()).savePayload(anyLong(), anyString());
        verify(buildService, never()).createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("Crash recovery: Delivery left in PROCESSING with expired lease is recovered and creates at most one build")
    void processWebhook_CrashRecovery_ExpiredLeaseRecoveredSuccessfully() {
        String payloadJson = """
                {
                  "ref": "refs/heads/main",
                  "head_commit": {
                    "id": "c001beefc001beefc001beefc001beefc001beef",
                    "message": "feat: crash recovery test",
                    "author": { "name": "Octocat" }
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        Pipeline pushPipeline = Pipeline.builder()
                .id(201L)
                .triggerType(PipelineTriggerType.PUSH)
                .build();

        WebhookDelivery stuckDelivery = WebhookDelivery.builder()
                .id(601L)
                .deliveryId("delivery-stuck-crash")
                .eventType("push")
                .senderUsername("octocat")
                .repository(testRepo)
                .signatureVerified(true)
                .processingStatus(WebhookProcessingStatus.PROCESSING)
                .attemptCount(1)
                .maxAttempts(3)
                .processingStartedAt(Instant.now().minus(java.time.Duration.ofMinutes(10)))
                .build();

        when(webhookDeliveryRepository.findByDeliveryId("delivery-stuck-crash")).thenReturn(Optional.of(stuckDelivery));
        when(webhookDeliveryService.isLeaseExpired(stuckDelivery)).thenReturn(true);
        when(webhookDeliveryService.recoverExpiredProcessingLease(601L)).thenReturn(true);
        when(pipelineRepository.findByRepositoryIdAndUserId(100L, 1L)).thenReturn(List.of(pushPipeline));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-stuck-crash", "push", payloadBytes);

        assertNotNull(response);
        assertEquals("PROCESSED", response.getStatus());
        assertEquals("delivery-stuck-crash", response.getDeliveryId());

        // Verify exactly one build was created
        verify(buildService, times(1)).createBuild(
                eq(1L), eq(201L), eq("c001beefc001beefc001beefc001beefc001beef"), eq("feat: crash recovery test"), eq("Octocat"), eq("main"), any()
        );
        verify(webhookDeliveryService).updateProcessingStatus(eq(601L), eq(WebhookProcessingStatus.PROCESSED), any());
    }

    @Test
    @DisplayName("Lease race condition: Two workers recover expired lease; second worker receives IN_FLIGHT")
    void processWebhook_ExpiredLease_TwoWorkersRace_SecondWorkerYieldsInFlight() {
        byte[] payloadBytes = "{}".getBytes(StandardCharsets.UTF_8);

        WebhookDelivery stuckDelivery = WebhookDelivery.builder()
                .id(602L)
                .deliveryId("delivery-race")
                .eventType("push")
                .senderUsername("octocat")
                .repository(testRepo)
                .signatureVerified(true)
                .processingStatus(WebhookProcessingStatus.PROCESSING)
                .attemptCount(1)
                .maxAttempts(3)
                .processingStartedAt(Instant.now().minus(java.time.Duration.ofMinutes(10)))
                .build();

        when(webhookDeliveryRepository.findByDeliveryId("delivery-race")).thenReturn(Optional.of(stuckDelivery));
        when(webhookDeliveryService.isLeaseExpired(stuckDelivery)).thenReturn(true);
        // Recovery returns false because Worker 1 already updated the lease in the DB
        when(webhookDeliveryService.recoverExpiredProcessingLease(602L)).thenReturn(false);

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-race", "push", payloadBytes);

        assertNotNull(response);
        assertEquals("IN_FLIGHT", response.getStatus());
        assertEquals("delivery-race", response.getDeliveryId());
        assertEquals("Concurrent processing or recovery in progress", response.getMessage());

        verify(buildService, never()).createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("Retry before next_retry_at: Rejected with RETRY_PENDING without claiming or incrementing attempt")
    void processWebhook_RetryBeforeNextRetryAt_ReturnsRetryPendingWithoutClaim() {
        byte[] payloadBytes = "{}".getBytes(StandardCharsets.UTF_8);

        WebhookDelivery pendingDelivery = WebhookDelivery.builder()
                .id(603L)
                .deliveryId("delivery-premature-retry")
                .eventType("push")
                .senderUsername("octocat")
                .repository(testRepo)
                .signatureVerified(true)
                .processingStatus(WebhookProcessingStatus.RETRY_PENDING)
                .nextRetryAt(Instant.now().plus(java.time.Duration.ofMinutes(2)))
                .attemptCount(1)
                .maxAttempts(3)
                .build();

        when(webhookDeliveryRepository.findByDeliveryId("delivery-premature-retry")).thenReturn(Optional.of(pendingDelivery));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-premature-retry", "push", payloadBytes);

        assertNotNull(response);
        assertEquals("RETRY_PENDING", response.getStatus());
        assertEquals("delivery-premature-retry", response.getDeliveryId());
        assertEquals("Retry backoff interval pending", response.getMessage());

        verify(webhookDeliveryService, never()).claimDeliveryForRetry(anyLong());
        verify(buildService, never()).createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("Retry with NULL next_retry_at: Inconsistent record is recovered to FAILED without claiming or building")
    void processWebhook_Retry_NullRetryTimestamp_RecoversAndFailsWithoutClaim() {
        byte[] payloadBytes = "{}".getBytes(StandardCharsets.UTF_8);

        WebhookDelivery inconsistentDelivery = WebhookDelivery.builder()
                .id(608L)
                .deliveryId("delivery-null-retry-ts")
                .eventType("push")
                .senderUsername("octocat")
                .repository(testRepo)
                .signatureVerified(true)
                .processingStatus(WebhookProcessingStatus.RETRY_PENDING)
                .nextRetryAt(null)
                .attemptCount(1)
                .maxAttempts(3)
                .build();

        when(webhookDeliveryRepository.findByDeliveryId("delivery-null-retry-ts")).thenReturn(Optional.of(inconsistentDelivery));
        when(webhookDeliveryService.recoverInconsistentRetryDelivery(eq(608L), eq(true))).thenReturn(inconsistentDelivery);

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-null-retry-ts", "push", payloadBytes);

        assertNotNull(response);
        assertEquals("FAILED", response.getStatus());
        assertEquals("delivery-null-retry-ts", response.getDeliveryId());
        assertEquals("Inconsistent retry record terminated: missing next_retry_at", response.getMessage());

        verify(webhookDeliveryService).recoverInconsistentRetryDelivery(eq(608L), eq(true));
        verify(webhookDeliveryService, never()).claimDeliveryForRetry(anyLong());
        verify(buildService, never()).createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("Retry with timestamp exactly equal to now: Successfully claims and processes retry")
    void processWebhook_Retry_TimestampExactlyNow_ClaimsAndProcesses() {
        String payloadJson = """
                {
                  "ref": "refs/heads/main",
                  "head_commit": {
                    "id": "e003beefc001beefc001beefc001beefc001beef",
                    "message": "fix: retry exact now test",
                    "author": { "name": "Octocat" }
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        Pipeline pushPipeline = Pipeline.builder()
                .id(202L)
                .triggerType(PipelineTriggerType.PUSH)
                .build();

        WebhookDelivery exactNowDelivery = WebhookDelivery.builder()
                .id(609L)
                .deliveryId("delivery-exact-now-retry")
                .eventType("push")
                .senderUsername("octocat")
                .repository(testRepo)
                .signatureVerified(true)
                .processingStatus(WebhookProcessingStatus.RETRY_PENDING)
                .nextRetryAt(Instant.now())
                .attemptCount(1)
                .maxAttempts(3)
                .build();

        when(webhookDeliveryRepository.findByDeliveryId("delivery-exact-now-retry")).thenReturn(Optional.of(exactNowDelivery));
        when(webhookDeliveryService.claimDeliveryForRetry(609L)).thenReturn(true);
        when(pipelineRepository.findByRepositoryIdAndUserId(100L, 1L)).thenReturn(List.of(pushPipeline));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-exact-now-retry", "push", payloadBytes);

        assertNotNull(response);
        assertEquals("PROCESSED", response.getStatus());
        assertEquals("delivery-exact-now-retry", response.getDeliveryId());

        verify(webhookDeliveryService).claimDeliveryForRetry(609L);
        verify(buildService, times(1)).createBuild(
                eq(1L), eq(202L), eq("e003beefc001beefc001beefc001beefc001beef"), eq("fix: retry exact now test"), eq("Octocat"), eq("main"), any()
        );
        verify(webhookDeliveryService).updateProcessingStatus(eq(609L), eq(WebhookProcessingStatus.PROCESSED), any());
    }

    @Test
    @DisplayName("Retry at or after next_retry_at: Successfully claims and processes retry")
    void processWebhook_RetryAtOrAfterNextRetryAt_Succeeds() {
        String payloadJson = """
                {
                  "ref": "refs/heads/main",
                  "head_commit": {
                    "id": "e002beefc001beefc001beefc001beefc001beef",
                    "message": "fix: retry success test",
                    "author": { "name": "Octocat" }
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        Pipeline pushPipeline = Pipeline.builder()
                .id(202L)
                .triggerType(PipelineTriggerType.PUSH)
                .build();

        WebhookDelivery pendingDelivery = WebhookDelivery.builder()
                .id(604L)
                .deliveryId("delivery-mature-retry")
                .eventType("push")
                .senderUsername("octocat")
                .repository(testRepo)
                .signatureVerified(true)
                .processingStatus(WebhookProcessingStatus.RETRY_PENDING)
                .nextRetryAt(Instant.now().minus(java.time.Duration.ofSeconds(5)))
                .attemptCount(1)
                .maxAttempts(3)
                .build();

        when(webhookDeliveryRepository.findByDeliveryId("delivery-mature-retry")).thenReturn(Optional.of(pendingDelivery));
        when(webhookDeliveryService.claimDeliveryForRetry(604L)).thenReturn(true);
        when(pipelineRepository.findByRepositoryIdAndUserId(100L, 1L)).thenReturn(List.of(pushPipeline));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-mature-retry", "push", payloadBytes);

        assertNotNull(response);
        assertEquals("PROCESSED", response.getStatus());
        assertEquals("delivery-mature-retry", response.getDeliveryId());

        verify(buildService, times(1)).createBuild(
                eq(1L), eq(202L), eq("e002beefc001beefc001beefc001beefc001beef"), eq("fix: retry success test"), eq("Octocat"), eq("main"), any()
        );
        verify(webhookDeliveryService).updateProcessingStatus(eq(604L), eq(WebhookProcessingStatus.PROCESSED), any());
    }

    @Test
    @DisplayName("Retry after max_attempts reached: Terminal failure, marked FAILED and no build created")
    void processWebhook_RetryAfterMaxAttempts_MarksFailedAndDoesNotClaim() {
        byte[] payloadBytes = "{}".getBytes(StandardCharsets.UTF_8);

        WebhookDelivery exhaustedDelivery = WebhookDelivery.builder()
                .id(605L)
                .deliveryId("delivery-exhausted-max")
                .eventType("push")
                .senderUsername("octocat")
                .repository(testRepo)
                .signatureVerified(true)
                .processingStatus(WebhookProcessingStatus.RETRY_PENDING)
                .attemptCount(3)
                .maxAttempts(3)
                .build();

        when(webhookDeliveryRepository.findByDeliveryId("delivery-exhausted-max")).thenReturn(Optional.of(exhaustedDelivery));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-exhausted-max", "push", payloadBytes);

        assertNotNull(response);
        assertEquals("FAILED", response.getStatus());
        assertEquals("delivery-exhausted-max", response.getDeliveryId());
        assertEquals("Max retry attempts exhausted", response.getMessage());

        verify(webhookDeliveryService, never()).claimDeliveryForRetry(anyLong());
        verify(webhookDeliveryService).updateProcessingStatus(eq(605L), eq(WebhookProcessingStatus.FAILED), contains("Max retry attempts (3) exhausted"));
        verify(buildService, never()).createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("Expired lease recovery after max_attempts reached: Terminal failure, marked FAILED and no build created")
    void processWebhook_ExpiredLeaseAfterMaxAttempts_MarksFailedAndDoesNotClaim() {
        byte[] payloadBytes = "{}".getBytes(StandardCharsets.UTF_8);

        WebhookDelivery exhaustedDelivery = WebhookDelivery.builder()
                .id(606L)
                .deliveryId("delivery-stuck-exhausted")
                .eventType("push")
                .senderUsername("octocat")
                .repository(testRepo)
                .signatureVerified(true)
                .processingStatus(WebhookProcessingStatus.PROCESSING)
                .attemptCount(3)
                .maxAttempts(3)
                .processingStartedAt(Instant.now().minus(java.time.Duration.ofMinutes(10)))
                .build();

        when(webhookDeliveryRepository.findByDeliveryId("delivery-stuck-exhausted")).thenReturn(Optional.of(exhaustedDelivery));
        when(webhookDeliveryService.isLeaseExpired(exhaustedDelivery)).thenReturn(true);

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-stuck-exhausted", "push", payloadBytes);

        assertNotNull(response);
        assertEquals("FAILED", response.getStatus());
        assertEquals("delivery-stuck-exhausted", response.getDeliveryId());
        assertEquals("Max retry attempts exhausted", response.getMessage());

        verify(webhookDeliveryService, never()).recoverExpiredProcessingLease(anyLong());
        verify(webhookDeliveryService).updateProcessingStatus(eq(606L), eq(WebhookProcessingStatus.FAILED), contains("Max retry attempts (3) exhausted"));
        verify(buildService, never()).createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("BuildAdmissionGate rejection during recovered processing: Marks ADMISSION_BLOCKED and creates 0 builds")
    void processWebhook_RecoveredLease_AdmissionRejected_MarksAdmissionBlocked() {
        String payloadJson = """
                {
                  "ref": "refs/heads/main",
                  "head_commit": {
                    "id": "f003beefc001beefc001beefc001beefc001beef",
                    "message": "feat: gate blocked test",
                    "author": { "name": "Octocat" }
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        Pipeline pushPipeline = Pipeline.builder()
                .id(203L)
                .triggerType(PipelineTriggerType.PUSH)
                .build();

        WebhookDelivery stuckDelivery = WebhookDelivery.builder()
                .id(607L)
                .deliveryId("delivery-stuck-gate")
                .eventType("push")
                .senderUsername("octocat")
                .repository(testRepo)
                .signatureVerified(true)
                .processingStatus(WebhookProcessingStatus.PROCESSING)
                .attemptCount(1)
                .maxAttempts(3)
                .processingStartedAt(Instant.now().minus(java.time.Duration.ofMinutes(10)))
                .build();

        when(webhookDeliveryRepository.findByDeliveryId("delivery-stuck-gate")).thenReturn(Optional.of(stuckDelivery));
        when(webhookDeliveryService.isLeaseExpired(stuckDelivery)).thenReturn(true);
        when(webhookDeliveryService.recoverExpiredProcessingLease(607L)).thenReturn(true);
        when(pipelineRepository.findByRepositoryIdAndUserId(100L, 1L)).thenReturn(List.of(pushPipeline));
        when(buildService.createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString(), any()))
                .thenThrow(new BuildAdmissionRejectedException("pipeline-203", BuildAdmissionState.LOCKED, "Gate is in state LOCKED (Security baseline: LOCKED)"));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-stuck-gate", "push", payloadBytes);

        assertNotNull(response);
        assertEquals("ADMISSION_BLOCKED", response.getStatus());
        assertEquals("delivery-stuck-gate", response.getDeliveryId());
        assertTrue(response.getMessage().contains("Build admission blocked by security gate"));

        verify(webhookDeliveryService).updateProcessingStatus(eq(607L), eq(WebhookProcessingStatus.ADMISSION_BLOCKED), contains("Build admission blocked"));
    }

    @Test
    @DisplayName("Duplicate receipt for all terminal states: PROCESSED, IGNORED, ADMISSION_BLOCKED, FAILED")
    void processWebhook_TerminalDeliveries_ReturnDuplicateWithoutExecuting() {
        WebhookProcessingStatus[] terminalStatuses = {
                WebhookProcessingStatus.PROCESSED,
                WebhookProcessingStatus.IGNORED,
                WebhookProcessingStatus.ADMISSION_BLOCKED,
                WebhookProcessingStatus.FAILED
        };

        for (WebhookProcessingStatus terminalStatus : terminalStatuses) {
            String deliveryId = "delivery-term-" + terminalStatus.name();
            WebhookDelivery terminalDelivery = WebhookDelivery.builder()
                    .id(700L)
                    .deliveryId(deliveryId)
                    .eventType("push")
                    .senderUsername("octocat")
                    .repository(testRepo)
                    .signatureVerified(true)
                    .processingStatus(terminalStatus)
                    .build();

            when(webhookDeliveryRepository.findByDeliveryId(deliveryId)).thenReturn(Optional.of(terminalDelivery));

            GithubWebhookResponse response = githubWebhookService.processWebhook(deliveryId, "push", "{}".getBytes(StandardCharsets.UTF_8));

            assertNotNull(response);
            assertEquals("DUPLICATE", response.getStatus());
            assertEquals(deliveryId, response.getDeliveryId());
            assertTrue(response.getMessage().contains("finalized with status: " + terminalStatus));
        }

        verify(webhookDeliveryService, never()).registerDelivery(anyLong(), anyString(), anyString(), anyString(), anyBoolean());
        verify(buildService, never()).createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
    }

    @Test
    @DisplayName("Expired lease recovery with existing build: Reuses existing build without creating duplicate, marks PROCESSED")
    void processWebhook_ExpiredLeaseRecovery_ExistingBuildFound_DoesNotDuplicateBuildAndMarksProcessed() {
        String payloadJson = """
                {
                  "ref": "refs/heads/main",
                  "head_commit": {
                    "id": "1111222233334444555566667777888899990000",
                    "message": "feat: duplicate recovery check",
                    "author": { "name": "Octocat" }
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        Pipeline pushPipeline = Pipeline.builder()
                .id(205L)
                .triggerType(PipelineTriggerType.PUSH)
                .build();

        WebhookDelivery stuckDelivery = WebhookDelivery.builder()
                .id(801L)
                .deliveryId("delivery-stuck-existing-build")
                .eventType("push")
                .senderUsername("octocat")
                .repository(testRepo)
                .signatureVerified(true)
                .processingStatus(WebhookProcessingStatus.PROCESSING)
                .attemptCount(1)
                .maxAttempts(3)
                .createdAt(Instant.now().minus(java.time.Duration.ofMinutes(10)))
                .processingStartedAt(Instant.now().minus(java.time.Duration.ofMinutes(10)))
                .build();

        com.platform.cicd.build.Build existingBuild = com.platform.cicd.build.Build.builder()
                .id(999L)
                .buildNumber(1)
                .pipeline(pushPipeline)
                .commitHash("1111222233334444555566667777888899990000")
                .build();

        when(webhookDeliveryRepository.findByDeliveryId("delivery-stuck-existing-build")).thenReturn(Optional.of(stuckDelivery));
        when(webhookDeliveryService.isLeaseExpired(stuckDelivery)).thenReturn(true);
        when(webhookDeliveryService.recoverExpiredProcessingLease(801L)).thenReturn(true);
        when(pipelineRepository.findByRepositoryIdAndUserId(100L, 1L)).thenReturn(List.of(pushPipeline));
        // Mock finding existing build created during prior attempt
        when(buildRepository.findExistingBuildsForWebhook(eq(205L), eq("1111222233334444555566667777888899990000"), any(Instant.class)))
                .thenReturn(List.of(existingBuild));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-stuck-existing-build", "push", payloadBytes);

        assertNotNull(response);
        assertEquals("PROCESSED", response.getStatus());
        assertEquals("delivery-stuck-existing-build", response.getDeliveryId());

        // CRITICAL: createBuild MUST NOT be called because build was already created in prior attempt
        verify(buildService, never()).createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
        verify(webhookDeliveryService).updateProcessingStatus(eq(801L), eq(WebhookProcessingStatus.PROCESSED), any());
    }

    @Test
    @DisplayName("Failure between delivery registration and build creation: Schedules retry and does not create build")
    void processWebhook_FailureBetweenRegistrationAndBuildCreation_SchedulesRetry() {
        String payloadJson = """
                {
                  "ref": "refs/heads/main",
                  "repository": {
                    "id": 987654
                  },
                  "sender": {
                    "login": "octocat"
                  },
                  "head_commit": {
                    "id": "2222333344445555666677778888999900001111",
                    "message": "feat: transient db failure test",
                    "author": { "name": "Octocat" }
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        when(webhookDeliveryRepository.existsByDeliveryId("delivery-reg-fail")).thenReturn(false);
        when(repositoryRepository.findByGithubRepoIdAndIsActiveTrue(987654L)).thenReturn(List.of(testRepo));
        when(webhookDeliveryService.registerDelivery(eq(100L), eq("delivery-reg-fail"), eq("push"), eq("octocat"), eq(true)))
                .thenReturn(testDelivery);
        // Simulate DB deadlock/lock acquisition timeout during pipeline query
        when(pipelineRepository.findByRepositoryIdAndUserId(100L, 1L))
                .thenThrow(new CannotAcquireLockException("Lock wait timeout exceeded during pipeline lookup"));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-reg-fail", "push", payloadBytes);

        assertNotNull(response);
        assertEquals("RETRY_PENDING", response.getStatus());
        assertEquals("delivery-reg-fail", response.getDeliveryId());

        verify(buildService, never()).createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString(), any());
        verify(webhookDeliveryService).markForRetry(eq(500L), any(Instant.class), contains("Lock wait timeout exceeded"));
    }

    @Test
    @DisplayName("Admission rejection vs Transient failure: Admission rejection terminates with ADMISSION_BLOCKED, never retries")
    void processWebhook_AdmissionRejection_Versus_TransientFailure() {
        String payloadJson = """
                {
                  "ref": "refs/heads/main",
                  "repository": {
                    "id": 987654
                  },
                  "sender": {
                    "login": "octocat"
                  },
                  "head_commit": {
                    "id": "3333444455556666777788889999000011112222",
                    "message": "feat: admission vs transient test",
                    "author": { "name": "Octocat" }
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        Pipeline pushPipeline = Pipeline.builder()
                .id(206L)
                .triggerType(PipelineTriggerType.PUSH)
                .build();

        // 1. Admission rejection
        when(webhookDeliveryRepository.existsByDeliveryId("delivery-adm-1")).thenReturn(false);
        when(repositoryRepository.findByGithubRepoIdAndIsActiveTrue(987654L)).thenReturn(List.of(testRepo));
        when(webhookDeliveryService.registerDelivery(eq(100L), eq("delivery-adm-1"), eq("push"), eq("octocat"), eq(true)))
                .thenReturn(testDelivery);
        when(pipelineRepository.findByRepositoryIdAndUserId(100L, 1L)).thenReturn(List.of(pushPipeline));
        when(buildService.createBuild(anyLong(), eq(206L), anyString(), anyString(), anyString(), anyString(), any()))
                .thenThrow(new BuildAdmissionRejectedException("pipeline-206", BuildAdmissionState.LOCKED, "Security baseline locked"));

        GithubWebhookResponse admResponse = githubWebhookService.processWebhook("delivery-adm-1", "push", payloadBytes);

        assertEquals("ADMISSION_BLOCKED", admResponse.getStatus());
        verify(webhookDeliveryService).updateProcessingStatus(eq(500L), eq(WebhookProcessingStatus.ADMISSION_BLOCKED), contains("Security baseline locked"));
        verify(webhookDeliveryService, never()).markForRetry(eq(500L), any(), any());
    }

    @Test
    @DisplayName("Step 10.7.1.4.11.10: One webhook delivery creating builds for multiple pipelines passes exact originating delivery")
    void processWebhook_OneDeliveryMultiplePipelines_PassesOriginatingDeliveryToBothBuilds() {
        String payloadJson = """
                {
                  "ref": "refs/heads/main",
                  "after": "aaaabbbbccccdddd111122223333444455556666",
                  "deleted": false,
                  "repository": {
                    "id": 987654
                  },
                  "sender": {
                    "login": "octocat"
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        when(webhookDeliveryRepository.existsByDeliveryId("delivery-v6-multi")).thenReturn(false);
        when(repositoryRepository.findByGithubRepoIdAndIsActiveTrue(987654L)).thenReturn(List.of(testRepo));
        when(webhookDeliveryService.registerDelivery(eq(100L), eq("delivery-v6-multi"), eq("push"), eq("octocat"), eq(true)))
                .thenReturn(testDelivery);

        Pipeline p1 = Pipeline.builder().id(201L).triggerType(PipelineTriggerType.PUSH).build();
        Pipeline p2 = Pipeline.builder().id(202L).triggerType(PipelineTriggerType.PUSH).build();
        when(pipelineRepository.findByRepositoryIdAndUserId(100L, 1L)).thenReturn(List.of(p1, p2));

        when(buildRepository.findByPipelineIdAndWebhookDeliveryId(eq(201L), eq(500L))).thenReturn(Optional.empty());
        when(buildRepository.findByPipelineIdAndWebhookDeliveryId(eq(202L), eq(500L))).thenReturn(Optional.empty());

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-v6-multi", "push", payloadBytes);

        assertEquals("PROCESSED", response.getStatus());
        verify(buildService, times(1)).createBuild(eq(1L), eq(201L), anyString(), anyString(), anyString(), eq("main"), eq(testDelivery));
        verify(buildService, times(1)).createBuild(eq(1L), eq(202L), anyString(), anyString(), anyString(), eq("main"), eq(testDelivery));
    }

    @Test
    @DisplayName("Step 10.7.1.4.11.10: Concurrent duplicate build race is handled as an idempotent existing-build outcome, not a transient retry")
    void processWebhook_ConcurrentDuplicateBuildRace_HandledAsIdempotentExistingBuild() {
        String payloadJson = """
                {
                  "ref": "refs/heads/main",
                  "after": "aaaabbbbccccdddd111122223333444455556666",
                  "deleted": false,
                  "repository": {
                    "id": 987654
                  },
                  "sender": {
                    "login": "octocat"
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        when(webhookDeliveryRepository.existsByDeliveryId("delivery-v6-race")).thenReturn(false);
        when(repositoryRepository.findByGithubRepoIdAndIsActiveTrue(987654L)).thenReturn(List.of(testRepo));
        when(webhookDeliveryService.registerDelivery(eq(100L), eq("delivery-v6-race"), eq("push"), eq("octocat"), eq(true)))
                .thenReturn(testDelivery);

        Pipeline p1 = Pipeline.builder().id(201L).triggerType(PipelineTriggerType.PUSH).build();
        when(pipelineRepository.findByRepositoryIdAndUserId(100L, 1L)).thenReturn(List.of(p1));

        // Initial check returns empty (neither thread has committed yet)
        when(buildRepository.findByPipelineIdAndWebhookDeliveryId(eq(201L), eq(500L)))
                .thenReturn(Optional.empty()) // First check before createBuild
                .thenReturn(Optional.of(Build.builder().id(999L).build())); // Second check inside catch block after race

        // Simulate concurrent transaction winning the race and inserting the build first
        when(buildService.createBuild(eq(1L), eq(201L), anyString(), anyString(), anyString(), eq("main"), eq(testDelivery)))
                .thenThrow(new DataIntegrityViolationException("Duplicate entry '201-500' for key 'uq_build_pipeline_webhook_delivery'"));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-v6-race", "push", payloadBytes);

        assertNotNull(response);
        assertEquals("PROCESSED", response.getStatus());
        assertEquals("delivery-v6-race", response.getDeliveryId());

        // Verifies it does NOT schedule retry or mark FAILED
        verify(webhookDeliveryService, never()).markForRetry(anyLong(), any(), any());
        verify(webhookDeliveryService).updateProcessingStatus(eq(500L), eq(WebhookProcessingStatus.PROCESSED), any());
    }

    @Test
    @DisplayName("Step 10.7.1.4.11.10: Expired lease recovery finds exact originating build via delivery ID and skips createBuild")
    void processWebhook_ExpiredLeaseRecovery_FindsExactOriginatingBuildViaDeliveryId() {
        String payloadJson = """
                {
                  "ref": "refs/heads/main",
                  "head_commit": {
                    "id": "1111222233334444555566667777888899990000",
                    "message": "feat: recovery test",
                    "author": { "name": "Octocat" }
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        Pipeline pushPipeline = Pipeline.builder()
                .id(205L)
                .triggerType(PipelineTriggerType.PUSH)
                .build();

        WebhookDelivery stuckDelivery = WebhookDelivery.builder()
                .id(705L)
                .deliveryId("delivery-stuck-exact-build")
                .eventType("push")
                .senderUsername("octocat")
                .repository(testRepo)
                .signatureVerified(true)
                .processingStatus(WebhookProcessingStatus.PROCESSING)
                .attemptCount(1)
                .maxAttempts(3)
                .processingStartedAt(Instant.now().minus(java.time.Duration.ofMinutes(10)))
                .build();

        Build existingBuild = Build.builder()
                .id(888L)
                .pipeline(pushPipeline)
                .webhookDelivery(stuckDelivery)
                .commitHash("1111222233334444555566667777888899990000")
                .build();

        when(webhookDeliveryRepository.findByDeliveryId("delivery-stuck-exact-build")).thenReturn(Optional.of(stuckDelivery));
        when(webhookDeliveryService.isLeaseExpired(stuckDelivery)).thenReturn(true);
        when(webhookDeliveryService.recoverExpiredProcessingLease(705L)).thenReturn(true);
        when(pipelineRepository.findByRepositoryIdAndUserId(100L, 1L)).thenReturn(List.of(pushPipeline));

        // Exact webhook delivery correlation finds the already created build
        when(buildRepository.findByPipelineIdAndWebhookDeliveryId(205L, 705L)).thenReturn(Optional.of(existingBuild));

        GithubWebhookResponse response = githubWebhookService.processWebhook("delivery-stuck-exact-build", "push", payloadBytes);

        assertNotNull(response);
        assertEquals("PROCESSED", response.getStatus());
        assertEquals("delivery-stuck-exact-build", response.getDeliveryId());

        // createBuild must never be invoked
        verify(buildService, never()).createBuild(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString(), any());
        verify(webhookDeliveryService).updateProcessingStatus(eq(705L), eq(WebhookProcessingStatus.PROCESSED), any());
    }

    @Test
    @DisplayName("Step 10.7.1.4.11.10: Two distinct deliveries referencing the same commit create distinct builds")
    void processWebhook_TwoDistinctDeliveries_SameCommit_CreatesDistinctBuilds() {
        String payloadJson = """
                {
                  "ref": "refs/heads/main",
                  "after": "commit-shared-sha-1234567890123456789012",
                  "deleted": false,
                  "repository": {
                    "id": 987654
                  },
                  "sender": {
                    "login": "octocat"
                  }
                }
                """;
        byte[] payloadBytes = payloadJson.getBytes(StandardCharsets.UTF_8);

        WebhookDelivery deliveryA = WebhookDelivery.builder().id(801L).deliveryId("delivery-A").eventType("push").senderUsername("octocat").repository(testRepo).signatureVerified(true).processingStatus(WebhookProcessingStatus.PROCESSING).build();
        WebhookDelivery deliveryB = WebhookDelivery.builder().id(802L).deliveryId("delivery-B").eventType("push").senderUsername("octocat").repository(testRepo).signatureVerified(true).processingStatus(WebhookProcessingStatus.PROCESSING).build();

        Pipeline pushPipeline = Pipeline.builder().id(201L).triggerType(PipelineTriggerType.PUSH).build();

        when(webhookDeliveryRepository.existsByDeliveryId("delivery-A")).thenReturn(false);
        when(webhookDeliveryRepository.existsByDeliveryId("delivery-B")).thenReturn(false);
        when(repositoryRepository.findByGithubRepoIdAndIsActiveTrue(987654L)).thenReturn(List.of(testRepo));
        when(pipelineRepository.findByRepositoryIdAndUserId(100L, 1L)).thenReturn(List.of(pushPipeline));

        when(webhookDeliveryService.registerDelivery(eq(100L), eq("delivery-A"), eq("push"), eq("octocat"), eq(true))).thenReturn(deliveryA);
        when(webhookDeliveryService.registerDelivery(eq(100L), eq("delivery-B"), eq("push"), eq("octocat"), eq(true))).thenReturn(deliveryB);

        // Neither delivery has a build yet
        when(buildRepository.findByPipelineIdAndWebhookDeliveryId(201L, 801L)).thenReturn(Optional.empty());
        when(buildRepository.findByPipelineIdAndWebhookDeliveryId(201L, 802L)).thenReturn(Optional.empty());

        // Process delivery A
        GithubWebhookResponse responseA = githubWebhookService.processWebhook("delivery-A", "push", payloadBytes);
        assertEquals("PROCESSED", responseA.getStatus());

        // Process delivery B
        GithubWebhookResponse responseB = githubWebhookService.processWebhook("delivery-B", "push", payloadBytes);
        assertEquals("PROCESSED", responseB.getStatus());

        // Both deliveries trigger createBuild with their respective delivery entities
        verify(buildService, times(1)).createBuild(eq(1L), eq(201L), anyString(), anyString(), anyString(), eq("main"), eq(deliveryA));
        verify(buildService, times(1)).createBuild(eq(1L), eq(201L), anyString(), anyString(), anyString(), eq("main"), eq(deliveryB));
    }
}
