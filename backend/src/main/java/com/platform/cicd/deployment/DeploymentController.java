package com.platform.cicd.deployment;

import com.platform.cicd.security.CustomUserDetails;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/deployments")
@RequiredArgsConstructor
public class DeploymentController {

    private final DeploymentService deploymentService;
    private final DeploymentEventStreamService eventStreamService;

    @GetMapping("/preflight")
    public ResponseEntity<DeploymentPreflightResponse> preflight(
            @RequestParam("buildId") Long buildId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        return ResponseEntity.ok(deploymentService.preflightDeployment(principal.getId(), buildId));
    }

    @PostMapping("/transfer-image")
    public ResponseEntity<com.platform.cicd.docker.DockerImageTransferService.TransferResult> transferImage(
            @RequestParam("buildId") Long buildId,
            @RequestParam(value = "imageTag", required = false) String imageTag,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        return ResponseEntity.ok(deploymentService.transferBuildImage(principal.getId(), buildId, imageTag));
    }

    @PostMapping
    public ResponseEntity<DeploymentResponse> createDeployment(
            @Valid @RequestBody CreateDeploymentRequest request,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        DeploymentResponse response = deploymentService.triggerLocalDeploymentResponse(principal.getId(), request);
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(response);
    }

    @GetMapping
    public ResponseEntity<List<DeploymentResponse>> listDeployments(
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        return ResponseEntity.ok(deploymentService.getUserDeploymentResponses(principal.getId()));
    }

    @GetMapping("/{id}")
    public ResponseEntity<DeploymentResponse> getDeployment(
            @PathVariable("id") Long id,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        return ResponseEntity.ok(deploymentService.getDeploymentResponse(principal.getId(), id));
    }

    @PostMapping("/{id}/approve")
    public ResponseEntity<DeploymentResponse> approveDeployment(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, String> body,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        String comment = body != null ? body.get("comment") : null;
        return ResponseEntity.ok(deploymentService.approveDeploymentResponse(principal.getId(), id, comment));
    }

    @PostMapping("/{id}/reject")
    public ResponseEntity<DeploymentResponse> rejectDeployment(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, String> body,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        String comment = body != null ? body.get("comment") : null;
        return ResponseEntity.ok(deploymentService.rejectDeploymentResponse(principal.getId(), id, comment));
    }

    @PostMapping("/{id}/stop")
    public ResponseEntity<DeploymentResponse> stopDeployment(
            @PathVariable("id") Long id,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        return ResponseEntity.ok(deploymentService.stopDeploymentResponse(principal.getId(), id));
    }

    @PostMapping("/{id}/restart")
    public ResponseEntity<DeploymentResponse> restartDeployment(
            @PathVariable("id") Long id,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        return ResponseEntity.ok(deploymentService.restartDeploymentResponse(principal.getId(), id));
    }

    @PostMapping("/{id}/redeploy")
    public ResponseEntity<DeploymentResponse> redeploy(
            @PathVariable("id") Long id,
            @RequestBody(required = false) Map<String, Long> body,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        Long newBuildId = body != null ? body.get("buildId") : null;
        return ResponseEntity.status(HttpStatus.ACCEPTED)
                .body(deploymentService.redeployResponse(principal.getId(), id, newBuildId));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<DeploymentResponse> removeDeployment(
            @PathVariable("id") Long id,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        return ResponseEntity.ok(deploymentService.terminateDeploymentResponse(principal.getId(), id));
    }

    @GetMapping("/{id}/logs")
    public ResponseEntity<Map<String, Object>> getDeploymentLogs(
            @PathVariable("id") Long id,
            @RequestParam(name = "tail", defaultValue = "300") int tail,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        return ResponseEntity.ok(deploymentService.getDeploymentLogs(principal.getId(), id, tail));
    }

    @GetMapping("/{id}/preview-status")
    public ResponseEntity<PreviewStatusResponse> getPreviewStatus(
            @PathVariable("id") Long id,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        return ResponseEntity.ok(deploymentService.verifyPreviewStatus(principal.getId(), id));
    }

    @GetMapping(value = "/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamDeployment(
            @PathVariable("id") Long id,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        deploymentService.getDeployment(principal.getId(), id);
        return eventStreamService.subscribe(id);
    }

    private void requireAuthenticatedPrincipal(CustomUserDetails principal) {
        if (principal == null || principal.getId() == null) {
            throw new BadCredentialsException("Authentication required to access deployment resources");
        }
    }
}
