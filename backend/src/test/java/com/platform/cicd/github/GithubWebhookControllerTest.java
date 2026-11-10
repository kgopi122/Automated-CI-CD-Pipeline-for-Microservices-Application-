package com.platform.cicd.github;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.platform.cicd.common.GlobalExceptionHandler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class GithubWebhookControllerTest {

    private MockMvc mockMvc;

    @Mock
    private GithubWebhookService webhookService;

    @Mock
    private GithubWebhookSignatureService signatureService;

    @InjectMocks
    private GithubWebhookController webhookController;

    private final ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(webhookController)
                .setControllerAdvice(new GlobalExceptionHandler())
                .build();
    }

    @Test
    @DisplayName("Should return 200 OK when webhook has valid signature and headers")
    void handleGithubWebhook_ValidSignature_Success() throws Exception {
        byte[] payload = "{\"ref\":\"refs/heads/main\"}".getBytes();
        String signature = "sha256=1234567890abcdef1234567890abcdef1234567890abcdef1234567890abcdef";

        when(signatureService.verifySignature(any(byte[].class), eq(signature))).thenReturn(true);
        when(webhookService.processWebhook(eq("delivery-abc"), eq("push"), any(byte[].class)))
                .thenReturn(GithubWebhookResponse.builder()
                        .status("PROCESSED")
                        .deliveryId("delivery-abc")
                        .message("Push event processed successfully")
                        .build());

        mockMvc.perform(post("/api/webhooks/github")
                        .header("X-GitHub-Event", "push")
                        .header("X-GitHub-Delivery", "delivery-abc")
                        .header("X-Hub-Signature-256", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PROCESSED"))
                .andExpect(jsonPath("$.deliveryId").value("delivery-abc"))
                .andExpect(jsonPath("$.message").value("Push event processed successfully"));

        verify(webhookService).processWebhook(eq("delivery-abc"), eq("push"), any(byte[].class));
    }

    @Test
    @DisplayName("Should return 401 UNAUTHORIZED when signature verification fails")
    void handleGithubWebhook_InvalidSignature_Unauthorized() throws Exception {
        byte[] payload = "{\"ref\":\"refs/heads/main\"}".getBytes();
        String invalidSignature = "sha256=invalid-signature";

        when(signatureService.verifySignature(any(byte[].class), eq(invalidSignature))).thenReturn(false);

        mockMvc.perform(post("/api/webhooks/github")
                        .header("X-GitHub-Event", "push")
                        .header("X-GitHub-Delivery", "delivery-abc")
                        .header("X-Hub-Signature-256", invalidSignature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("Unauthorized"))
                .andExpect(jsonPath("$.message").value("Invalid webhook signature"));

        verify(webhookService, never()).processWebhook(any(), any(), any());
    }

    @Test
    @DisplayName("Should return 401 UNAUTHORIZED when X-Hub-Signature-256 is missing")
    void handleGithubWebhook_MissingSignature_Unauthorized() throws Exception {
        byte[] payload = "{\"ref\":\"refs/heads/main\"}".getBytes();

        mockMvc.perform(post("/api/webhooks/github")
                        .header("X-GitHub-Event", "push")
                        .header("X-GitHub-Delivery", "delivery-abc")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("Unauthorized"));

        verify(webhookService, never()).processWebhook(any(), any(), any());
    }

    @Test
    @DisplayName("Should return 400 BAD_REQUEST when X-GitHub-Event header is missing")
    void handleGithubWebhook_MissingEventHeader_BadRequest() throws Exception {
        byte[] payload = "{}".getBytes();
        String signature = "sha256=valid";

        when(signatureService.verifySignature(any(byte[].class), eq(signature))).thenReturn(true);

        mockMvc.perform(post("/api/webhooks/github")
                        .header("X-GitHub-Delivery", "delivery-abc")
                        .header("X-Hub-Signature-256", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Bad Request"));

        verify(webhookService, never()).processWebhook(any(), any(), any());
    }

    @Test
    @DisplayName("Should return 400 BAD_REQUEST when X-GitHub-Delivery header is missing")
    void handleGithubWebhook_MissingDeliveryHeader_BadRequest() throws Exception {
        byte[] payload = "{}".getBytes();
        String signature = "sha256=valid";

        when(signatureService.verifySignature(any(byte[].class), eq(signature))).thenReturn(true);

        mockMvc.perform(post("/api/webhooks/github")
                        .header("X-GitHub-Event", "push")
                        .header("X-Hub-Signature-256", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Bad Request"));

        verify(webhookService, never()).processWebhook(any(), any(), any());
    }

    @Test
    @DisplayName("Should return 503 SERVICE_UNAVAILABLE when webhook processing encounters transient failure and schedules retry")
    void handleGithubWebhook_RetryPending_Returns503ServiceUnavailable() throws Exception {
        byte[] payload = "{\"ref\":\"refs/heads/main\"}".getBytes();
        String signature = "sha256=valid";

        when(signatureService.verifySignature(any(byte[].class), eq(signature))).thenReturn(true);
        when(webhookService.processWebhook(eq("delivery-retry"), eq("push"), any(byte[].class)))
                .thenReturn(GithubWebhookResponse.builder()
                        .status("RETRY_PENDING")
                        .deliveryId("delivery-retry")
                        .message("Transient failure during build creation; scheduled for retry")
                        .build());

        mockMvc.perform(post("/api/webhooks/github")
                        .header("X-GitHub-Event", "push")
                        .header("X-GitHub-Delivery", "delivery-retry")
                        .header("X-Hub-Signature-256", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value("RETRY_PENDING"))
                .andExpect(jsonPath("$.deliveryId").value("delivery-retry"));
    }

    @Test
    @DisplayName("Should return 409 CONFLICT when concurrent worker is actively processing delivery")
    void handleGithubWebhook_InFlight_Returns409Conflict() throws Exception {
        byte[] payload = "{\"ref\":\"refs/heads/main\"}".getBytes();
        String signature = "sha256=valid";

        when(signatureService.verifySignature(any(byte[].class), eq(signature))).thenReturn(true);
        when(webhookService.processWebhook(eq("delivery-inflight"), eq("push"), any(byte[].class)))
                .thenReturn(GithubWebhookResponse.builder()
                        .status("IN_FLIGHT")
                        .deliveryId("delivery-inflight")
                        .message("Webhook delivery is currently being processed")
                        .build());

        mockMvc.perform(post("/api/webhooks/github")
                        .header("X-GitHub-Event", "push")
                        .header("X-GitHub-Delivery", "delivery-inflight")
                        .header("X-Hub-Signature-256", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.status").value("IN_FLIGHT"))
                .andExpect(jsonPath("$.deliveryId").value("delivery-inflight"));
    }

    @Test
    @DisplayName("Should return 200 OK for terminal status ADMISSION_BLOCKED")
    void handleGithubWebhook_AdmissionBlocked_Returns200Ok() throws Exception {
        byte[] payload = "{\"ref\":\"refs/heads/main\"}".getBytes();
        String signature = "sha256=valid";

        when(signatureService.verifySignature(any(byte[].class), eq(signature))).thenReturn(true);
        when(webhookService.processWebhook(eq("delivery-blocked"), eq("push"), any(byte[].class)))
                .thenReturn(GithubWebhookResponse.builder()
                        .status("ADMISSION_BLOCKED")
                        .deliveryId("delivery-blocked")
                        .message("Build admission blocked by security gate")
                        .build());

        mockMvc.perform(post("/api/webhooks/github")
                        .header("X-GitHub-Event", "push")
                        .header("X-GitHub-Delivery", "delivery-blocked")
                        .header("X-Hub-Signature-256", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("ADMISSION_BLOCKED"))
                .andExpect(jsonPath("$.deliveryId").value("delivery-blocked"));
    }

    @Test
    @DisplayName("Should return 200 OK for terminal status DUPLICATE")
    void handleGithubWebhook_Duplicate_Returns200Ok() throws Exception {
        byte[] payload = "{\"ref\":\"refs/heads/main\"}".getBytes();
        String signature = "sha256=valid";

        when(signatureService.verifySignature(any(byte[].class), eq(signature))).thenReturn(true);
        when(webhookService.processWebhook(eq("delivery-dup"), eq("push"), any(byte[].class)))
                .thenReturn(GithubWebhookResponse.builder()
                        .status("DUPLICATE")
                        .deliveryId("delivery-dup")
                        .message("Webhook delivery already received")
                        .build());

        mockMvc.perform(post("/api/webhooks/github")
                        .header("X-GitHub-Event", "push")
                        .header("X-GitHub-Delivery", "delivery-dup")
                        .header("X-Hub-Signature-256", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DUPLICATE"))
                .andExpect(jsonPath("$.deliveryId").value("delivery-dup"));
    }

    @Test
    @DisplayName("Should return 200 OK for terminal status FAILED")
    void handleGithubWebhook_Failed_Returns200Ok() throws Exception {
        byte[] payload = "{\"ref\":\"refs/heads/main\"}".getBytes();
        String signature = "sha256=valid";

        when(signatureService.verifySignature(any(byte[].class), eq(signature))).thenReturn(true);
        when(webhookService.processWebhook(eq("delivery-failed"), eq("push"), any(byte[].class)))
                .thenReturn(GithubWebhookResponse.builder()
                        .status("FAILED")
                        .deliveryId("delivery-failed")
                        .message("Max retry attempts exhausted")
                        .build());

        mockMvc.perform(post("/api/webhooks/github")
                        .header("X-GitHub-Event", "push")
                        .header("X-GitHub-Delivery", "delivery-failed")
                        .header("X-Hub-Signature-256", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("FAILED"))
                .andExpect(jsonPath("$.deliveryId").value("delivery-failed"));
    }

    @Test
    @DisplayName("Should return 200 OK for terminal status IGNORED")
    void handleGithubWebhook_Ignored_Returns200Ok() throws Exception {
        byte[] payload = "{\"ref\":\"refs/heads/main\"}".getBytes();
        String signature = "sha256=valid";

        when(signatureService.verifySignature(any(byte[].class), eq(signature))).thenReturn(true);
        when(webhookService.processWebhook(eq("delivery-ignored"), eq("push"), any(byte[].class)))
                .thenReturn(GithubWebhookResponse.builder()
                        .status("IGNORED")
                        .deliveryId("delivery-ignored")
                        .message("Branch deletion event ignored")
                        .build());

        mockMvc.perform(post("/api/webhooks/github")
                        .header("X-GitHub-Event", "push")
                        .header("X-GitHub-Delivery", "delivery-ignored")
                        .header("X-Hub-Signature-256", signature)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("IGNORED"))
                .andExpect(jsonPath("$.deliveryId").value("delivery-ignored"));
    }
}

