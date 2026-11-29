package com.platform.cicd.pipeline;

import com.platform.cicd.jenkins.JenkinsNodeInfo;
import com.platform.cicd.jenkins.JenkinsService;
import com.platform.cicd.security.CustomUserDetails;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.authentication.BadCredentialsException;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.stream.Collectors;

@RestController
@RequestMapping("/api/pipelines")
@RequiredArgsConstructor
public class PipelineController {

    private final PipelineService pipelineService;
    private final JenkinsService jenkinsService;

    @GetMapping
    public ResponseEntity<List<PipelineResponse>> getUserPipelines(
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        List<PipelineResponse> pipelines = pipelineService.getUserPipelines(principal.getId())
                .stream()
                .map(PipelineResponse::fromEntity)
                .collect(Collectors.toList());
        return ResponseEntity.ok(pipelines);
    }

    @PostMapping
    public ResponseEntity<PipelineResponse> createPipeline(
            @Valid @RequestBody CreatePipelineRequest request,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        Pipeline pipeline = request.hasExtendedConfiguration()
                ? pipelineService.createConfiguredPipeline(principal.getId(), request)
                : pipelineService.createPipeline(
                        principal.getId(),
                        request.getRepositoryId(),
                        request.getName(),
                        request.getTriggerType()
                );
        return ResponseEntity.status(HttpStatus.CREATED).body(PipelineResponse.fromEntity(pipeline));
    }

    @GetMapping("/{id}")
    public ResponseEntity<PipelineResponse> getPipeline(
            @PathVariable("id") Long id,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        Pipeline pipeline = pipelineService.getPipeline(principal.getId(), id);
        return ResponseEntity.ok(PipelineResponse.fromEntity(pipeline));
    }

    @GetMapping("/repository/{repoId}")
    public ResponseEntity<List<PipelineResponse>> getPipelinesByRepository(
            @PathVariable("repoId") Long repoId,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        List<PipelineResponse> pipelines = pipelineService.getPipelinesByRepository(principal.getId(), repoId)
                .stream()
                .map(PipelineResponse::fromEntity)
                .collect(Collectors.toList());
        return ResponseEntity.ok(pipelines);
    }

    @PutMapping("/{id}")
    public ResponseEntity<PipelineResponse> updatePipeline(
            @PathVariable("id") Long id,
            @Valid @RequestBody UpdatePipelineRequest request,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        Pipeline pipeline = pipelineService.updatePipeline(
                principal.getId(),
                id,
                request.getName(),
                request.getTriggerType()
        );
        return ResponseEntity.ok(PipelineResponse.fromEntity(pipeline));
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Void> deletePipeline(
            @PathVariable("id") Long id,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        pipelineService.deletePipeline(principal.getId(), id);
        return ResponseEntity.noContent().build();
    }

    @GetMapping("/jenkins/environment")
    public ResponseEntity<JenkinsNodeInfo> getJenkinsEnvironment(
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        return ResponseEntity.ok(jenkinsService.getExecutionEnvironment());
    }

    @PostMapping("/configs/validate")
    public ResponseEntity<ConfigValidationResult> validateConfig(
            @RequestBody java.util.Map<String, String> body,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        String fileType = body != null ? body.get("fileType") : null;
        String content = body != null ? body.get("content") : null;
        String executionEnvironment = body != null ? body.get("executionEnvironment") : null;
        return ResponseEntity.ok(pipelineService.validateConfig(fileType, content, executionEnvironment));
    }

    @PostMapping("/configs/generate")
    public ResponseEntity<DetectedConfigFileDto> generateConfig(
            @RequestBody GenerateConfigRequest body,
            @AuthenticationPrincipal CustomUserDetails principal) {
        requireAuthenticatedPrincipal(principal);
        if (body == null || body.getDetection() == null) {
            throw new IllegalArgumentException("Detection context is required to generate configuration");
        }
        return ResponseEntity.ok(pipelineService.generateConfig(
                body.getFileType(), body.getDetection(), body.getDockerfiles()
        ));
    }

    @lombok.Getter
    @lombok.Setter
    public static class GenerateConfigRequest {
        private String fileType;
        private ProjectDetectionResponse detection;
        private List<DetectedConfigFileDto> dockerfiles;
    }

    private void requireAuthenticatedPrincipal(CustomUserDetails principal) {
        if (principal == null || principal.getId() == null) {
            throw new BadCredentialsException("Authentication required to access pipeline resources");
        }
    }
}
