package com.platform.cicd.docker.builder;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.repository.Repository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.nio.file.Path;

/**
 * Service that validates and constructs secure DockerBuildRequest models.
 *
 * <p>Security Guarantees:
 * <ul>
 *   <li>Enforces tenant isolation: requests must be backed by an authentic platform Build owned by trustedUserId.</li>
 *   <li>Rejects frontend tampering of repository URLs, commit SHAs, or branches.</li>
 *   <li>Generates deterministic target image references preventing cross-tenant namespace overwrites.</li>
 *   <li>Validates that Dockerfile and context paths do not contain directory traversal sequences.</li>
 * </ul>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class DockerBuildValidationService {

    private final BuildRepository buildRepository;
    private final DockerImageNamingService namingService;
    private final DockerBuilderProperties builderProperties;
    private final DockerWorkspaceManager workspaceManager;

    /**
     * Constructs and fully validates a DockerBuildRequest from the trusted database Build record.
     *
     * @param trustedUserId Authenticated platform user ID
     * @param buildId Platform build ID
     * @param customDockerfilePath Optional relative Dockerfile path (defaults to "Dockerfile")
     * @param customBuildContextPath Optional relative build context path (defaults to ".")
     * @return Validated DockerBuildRequest
     * @throws ResourceNotFoundException if build does not exist or ownership check fails
     * @throws IllegalArgumentException if parameters are invalid or contain path traversal
     */
    public DockerBuildRequest createValidatedBuildRequest(
            Long trustedUserId,
            Long buildId,
            String customDockerfilePath,
            String customBuildContextPath) {

        if (trustedUserId == null || trustedUserId <= 0) {
            throw new IllegalArgumentException("Trusted user ID must be a positive non-null integer");
        }
        if (buildId == null || buildId <= 0) {
            throw new IllegalArgumentException("Build ID must be a positive non-null integer");
        }

        // 1. Verify build exists and enforce strict tenant ownership
        Build build = buildRepository.findByIdAndUserId(buildId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Build not found with id: " + buildId));

        if (!build.getUser().getId().equals(trustedUserId)) {
            throw new ResourceNotFoundException("Build not found with id: " + buildId);
        }

        Repository repo = build.getRepository();
        if (repo == null) {
            throw new IllegalStateException("Build ID [" + buildId + "] is missing associated repository record");
        }

        Long repoId = repo.getId();
        String repoUrl = repo.getCloneUrl();
        String branch = build.getBranch();
        String commitSha = build.getCommitHash();

        // 2. Derive deterministic target image name and tag
        String targetImageName = namingService.generateImageName(trustedUserId, repoId);
        String targetImageTag = namingService.generateImageTag(build.getBuildNumber(), commitSha);

        // 3. Resolve and sanitize Dockerfile path and context path
        String dockerfilePath = (customDockerfilePath != null && !customDockerfilePath.isBlank())
                ? customDockerfilePath.trim()
                : "Dockerfile";
        DockerBuildRequest.validateRelativePath("Dockerfile path", dockerfilePath);

        String buildContextPath = (customBuildContextPath != null && !customBuildContextPath.isBlank())
                ? customBuildContextPath.trim()
                : ".";
        DockerBuildRequest.validateRelativePath("Build context path", buildContextPath);

        // 4. Resolve resource limits from validated builder properties
        DockerResourceLimits resourceLimits = DockerResourceLimits.fromProperties(builderProperties);

        // 5. Resolve isolated workspace path
        Path workspace = workspaceManager.resolveWorkspacePath(trustedUserId, repoId, buildId);

        DockerBuildRequest request = DockerBuildRequest.builder()
                .buildId(buildId)
                .repositoryId(repoId)
                .userId(trustedUserId)
                .repositoryUrl(repoUrl)
                .branch(branch)
                .commitSha(commitSha)
                .dockerfilePath(dockerfilePath)
                .buildContextPath(buildContextPath)
                .targetImageName(targetImageName)
                .targetImageTag(targetImageTag)
                .resourceLimits(resourceLimits)
                .workspacePath(workspace.toString())
                .build();

        request.validate();
        log.info("Constructed and validated DockerBuildRequest for build ID {} (user ID {}, target: {})",
                buildId, trustedUserId, request.getFullImageRef());

        return request;
    }
}

