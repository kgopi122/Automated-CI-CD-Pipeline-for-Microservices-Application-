package com.platform.cicd.docker.builder;

import org.springframework.stereotype.Service;

import java.util.regex.Pattern;

/**
 * Enforces deterministic, multi-tenant image naming and strict namespace isolation.
 *
 * <p>Security Invariants:
 * <ul>
 *   <li>Image repository names are strictly derived from the authenticated platform user ID and repository ID.</li>
 *   <li>Tenants cannot specify or override the target image repository to overwrite another tenant's image namespace.</li>
 *   <li>Tags are deterministically anchored to the platform build number and immutable commit SHA.</li>
 * </ul>
 */
@Service
public class DockerImageNamingService {

    private static final Pattern IMAGE_NAME_PATTERN = Pattern.compile("^[a-z0-9][a-z0-9_.-]{0,127}$");
    private static final Pattern IMAGE_TAG_PATTERN = Pattern.compile("^[a-zA-Z0-9_.-]{1,128}$");
    private static final Pattern COMMIT_SHA_PATTERN = Pattern.compile("^[0-9a-fA-F]{40}$");
    private static final Pattern TENANT_IMAGE_PATTERN = Pattern.compile("^cicd-u(\\d+)-r(\\d+)$");

    /**
     * Generates a deterministic image repository name scoped strictly to the platform user and repository.
     * Format: cicd-u{userId}-r{repositoryId}
     *
     * @param userId Trusted platform user ID
     * @param repositoryId Repository identifier
     * @return Lowercase, compliant Docker image repository name
     */
    public String generateImageName(Long userId, Long repositoryId) {
        if (userId == null || userId <= 0) {
            throw new IllegalArgumentException("User ID must be a positive non-null integer");
        }
        if (repositoryId == null || repositoryId <= 0) {
            throw new IllegalArgumentException("Repository ID must be a positive non-null integer");
        }
        String imageName = String.format("cicd-u%d-r%d", userId, repositoryId);
        validateImageName(imageName);
        return imageName;
    }

    /**
     * Generates a deterministic image tag anchored to the platform build number and commit SHA.
     * Format: b{buildNumber}-{shortCommitSha} (e.g. b5-abc1234)
     *
     * @param buildNumber Platform build number
     * @param commitSha 40-character commit SHA
     * @return Validated Docker tag
     */
    public String generateImageTag(Integer buildNumber, String commitSha) {
        if (buildNumber == null || buildNumber <= 0) {
            throw new IllegalArgumentException("Build number must be a positive non-null integer");
        }
        if (commitSha == null || !COMMIT_SHA_PATTERN.matcher(commitSha.trim()).matches()) {
            throw new IllegalArgumentException("Commit SHA must be a valid 40-character hexadecimal string");
        }
        String shortSha = commitSha.trim().substring(0, 7).toLowerCase();
        String tag = String.format("b%d-%s", buildNumber, shortSha);
        validateImageTag(tag);
        return tag;
    }

    /**
     * Generates the full canonical Docker image reference (name:tag).
     */
    public String generateFullImageRef(Long userId, Long repositoryId, Integer buildNumber, String commitSha) {
        return generateImageName(userId, repositoryId) + ":" + generateImageTag(buildNumber, commitSha);
    }

    /**
     * Verifies that the provided image name belongs strictly to the authenticated platform user.
     * Prevents any attempt to manipulate or overwrite another user's image namespace.
     *
     * @param trustedUserId Authenticated platform user ID
     * @param imageName Docker image repository name
     * @throws SecurityException if the image name does not belong to the user's namespace
     */
    public void validateImageOwnership(Long trustedUserId, String imageName) {
        if (trustedUserId == null || trustedUserId <= 0) {
            throw new IllegalArgumentException("Trusted user ID must be a positive non-null integer");
        }
        validateImageName(imageName);
        String expectedPrefix = String.format("cicd-u%d-r", trustedUserId);
        if (!imageName.trim().startsWith(expectedPrefix)) {
            throw new SecurityException(
                    "Tenant namespace violation: User [" + trustedUserId +
                    "] is not authorized to target or overwrite image namespace [" + imageName + "]"
            );
        }
    }

    public void validateImageName(String imageName) {
        if (imageName == null || imageName.isBlank()) {
            throw new IllegalArgumentException("Image name cannot be null or blank");
        }
        String trimmed = imageName.trim();
        if (!IMAGE_NAME_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "Invalid Docker image repository name: must be 1-128 lowercase alphanumeric characters, dots, underscores, or hyphens. Provided: " + trimmed
            );
        }
    }

    public void validateImageTag(String tag) {
        if (tag == null || tag.isBlank()) {
            throw new IllegalArgumentException("Image tag cannot be null or blank");
        }
        String trimmed = tag.trim();
        if (!IMAGE_TAG_PATTERN.matcher(trimmed).matches()) {
            throw new IllegalArgumentException(
                    "Invalid Docker image tag: must be 1-128 alphanumeric characters, dots, underscores, or hyphens. Provided: " + trimmed
            );
        }
    }

    /**
     * Extracts the platform user ID from a standard tenant image name.
     */
    public Long extractUserId(String imageName) {
        if (imageName == null || imageName.isBlank()) {
            throw new IllegalArgumentException("Image name cannot be null or blank");
        }
        var matcher = TENANT_IMAGE_PATTERN.matcher(imageName.trim());
        if (!matcher.matches()) {
            throw new IllegalArgumentException("Image name does not match expected tenant naming convention: " + imageName);
        }
        return Long.parseLong(matcher.group(1));
    }

    /**
     * Extracts the repository ID from a standard tenant image name.
     */
    public Long extractRepositoryId(String imageName) {
        if (imageName == null || imageName.isBlank()) {
            throw new IllegalArgumentException("Image name cannot be null or blank");
        }
        var matcher = TENANT_IMAGE_PATTERN.matcher(imageName.trim());
        if (!matcher.matches()) {
            throw new IllegalArgumentException("Image name does not match expected tenant naming convention: " + imageName);
        }
        return Long.parseLong(matcher.group(2));
    }
}
