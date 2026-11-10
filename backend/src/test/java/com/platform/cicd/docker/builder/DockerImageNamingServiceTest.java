package com.platform.cicd.docker.builder;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DockerImageNamingServiceTest {

    private DockerImageNamingService namingService;

    @BeforeEach
    void setUp() {
        namingService = new DockerImageNamingService();
    }

    @Test
    @DisplayName("Should generate deterministic image repository name with tenant namespace")
    void shouldGenerateDeterministicImageName() {
        String imageName = namingService.generateImageName(101L, 202L);
        assertThat(imageName).isEqualTo("cicd-u101-r202");
    }

    @Test
    @DisplayName("Should reject invalid user ID or repository ID during name generation")
    void shouldRejectInvalidIdsForImageName() {
        assertThatThrownBy(() -> namingService.generateImageName(null, 1L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("User ID");

        assertThatThrownBy(() -> namingService.generateImageName(-1L, 1L))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> namingService.generateImageName(1L, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Repository ID");

        assertThatThrownBy(() -> namingService.generateImageName(1L, 0L))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Should generate image tag with 7-character short commit SHA")
    void shouldGenerateImageTag() {
        String fullSha = "a1b2c3d4e5f6789012345678901234567890abcd";
        String tag = namingService.generateImageTag(42, fullSha);

        assertThat(tag).isEqualTo("b42-a1b2c3d");
    }

    @Test
    @DisplayName("Should reject invalid or short commit SHA in tag generation")
    void shouldRejectShortOrNullCommitShaInTag() {
        assertThatThrownBy(() -> namingService.generateImageTag(1, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> namingService.generateImageTag(2, ""))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> namingService.generateImageTag(3, "abc"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Should generate full canonical image reference")
    void shouldGenerateFullImageRef() {
        String fullRef = namingService.generateFullImageRef(10L, 20L, 5, "0123456789abcdef0123456789abcdef01234567");
        assertThat(fullRef).isEqualTo("cicd-u10-r20:b5-0123456");
    }

    @Test
    @DisplayName("Should validate image ownership successfully for matching tenant")
    void shouldValidateOwnershipSuccessfully() {
        namingService.validateImageOwnership(101L, "cicd-u101-r202");
    }

    @Test
    @DisplayName("Should reject image ownership when user ID does not match image prefix")
    void shouldRejectMismatchedUserOwnership() {
        assertThatThrownBy(() -> namingService.validateImageOwnership(999L, "cicd-u101-r202"))
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Tenant namespace violation");
    }

    @Test
    @DisplayName("Should reject invalid image name format during ownership check")
    void shouldRejectInvalidFormatForOwnership() {
        assertThatThrownBy(() -> namingService.validateImageOwnership(101L, "INVALID_UPPERCASE_NAME"))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> namingService.validateImageOwnership(101L, ""))
                .isInstanceOf(IllegalArgumentException.class);

        assertThatThrownBy(() -> namingService.validateImageOwnership(null, "cicd-u101-r202"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Should extract userId and repositoryId from valid image name")
    void shouldExtractIdsFromImageName() {
        assertThat(namingService.extractUserId("cicd-u45-r88")).isEqualTo(45L);
        assertThat(namingService.extractRepositoryId("cicd-u45-r88")).isEqualTo(88L);
    }
}

