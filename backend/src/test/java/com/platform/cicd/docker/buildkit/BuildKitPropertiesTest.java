package com.platform.cicd.docker.buildkit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BuildKitPropertiesTest {

    private BuildKitProperties properties;

    @BeforeEach
    void setUp() {
        properties = new BuildKitProperties();
        properties.setEnabled(true);
        properties.setRootless(true);
        properties.setImage("moby/buildkit:v0.18.2-rootless");
        properties.setImageDigest("sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593");
        properties.setContainerName("cicd-buildkit-rootless");
        properties.setNetwork("cicd-build-net");
        properties.setSeccompProfile("default");
        properties.setApparmorProfile("default");
        properties.setAllowUnconfinedSecurity(false);
        properties.setEnableInterContainerCommunication(false);
        properties.setMaxConcurrentBuilds(3);
        properties.setCpuLimit(2.0);
        properties.setMemoryLimitMb(2048);
        properties.setDiskLimitMb(10240);
        properties.setTimeoutSeconds(900);
        properties.setPrivileged(false);
        properties.setHostNetworking(false);
        properties.setMountHostSocket(false);
    }

    @Test
    @DisplayName("Should validate successfully with default secure rootless properties")
    void shouldValidateDefaultProperties() {
        assertThatCode(properties::validate).doesNotThrowAnyException();
        assertThat(properties.getMemoryLimitBytes()).isEqualTo(2048L * 1024L * 1024L);
        assertThat(properties.getDiskLimitBytes()).isEqualTo(10240L * 1024L * 1024L);
        assertThat(properties.getTimeout().toSeconds()).isEqualTo(900);
        assertThat(properties.getPinnedFullImage()).contains("@sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593");
    }

    @Test
    @DisplayName("Should strictly reject privileged mode with SecurityException")
    void shouldRejectPrivilegedMode() {
        properties.setPrivileged(true);
        assertThatThrownBy(properties::validate)
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Privileged mode is strictly prohibited");
    }

    @Test
    @DisplayName("Should strictly reject host networking with SecurityException")
    void shouldRejectHostNetworking() {
        properties.setHostNetworking(true);
        assertThatThrownBy(properties::validate)
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Host networking mode is strictly prohibited");

        properties.setHostNetworking(false);
        properties.setNetwork("host");
        assertThatThrownBy(properties::validate)
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Host network is strictly prohibited");
    }

    @Test
    @DisplayName("Should strictly reject host socket mounting with SecurityException")
    void shouldRejectMountHostSocket() {
        properties.setMountHostSocket(true);
        assertThatThrownBy(properties::validate)
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Mounting host Docker socket into BuildKit container is strictly prohibited");
    }

    @Test
    @DisplayName("Should strictly reject seccomp=unconfined unless allowUnconfinedSecurity is true")
    void shouldRejectUnconfinedSeccomp() {
        properties.setSeccompProfile("unconfined");
        properties.setAllowUnconfinedSecurity(false);

        assertThatThrownBy(properties::validate)
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("seccomp=unconfined is strictly rejected");

        // Allowed only with explicit opt-in
        properties.setAllowUnconfinedSecurity(true);
        assertThatCode(properties::validate).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Should strictly reject apparmor=unconfined unless allowUnconfinedSecurity is true")
    void shouldRejectUnconfinedAppArmor() {
        properties.setApparmorProfile("unconfined");
        properties.setAllowUnconfinedSecurity(false);

        assertThatThrownBy(properties::validate)
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("apparmor=unconfined is strictly rejected");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "moby/buildkit:latest",
            "moby/buildkit:v0.18.2",                 // missing -rootless
            "moby/buildkit:master-rootless",          // unpinned tag
            "docker.io/library/alpine:latest",
            "evil-repo/buildkit:v0.18.2-rootless"     // unapproved repository
    })
    @DisplayName("Should strictly reject unapproved or non-rootless BuildKit images")
    void shouldRejectUnapprovedImages(String unapprovedImage) {
        properties.setImage(unapprovedImage);
        assertThatThrownBy(properties::validate)
                .isInstanceOf(SecurityException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "moby/buildkit:v0.19.0-rootless",
            "moby/buildkit:v0.18.2-rootless",
            "moby/buildkit:v0.17.2-rootless",
            "moby/buildkit:v0.16.0-rootless",
            "moby/buildkit:v0.15.2-rootless"
    })
    @DisplayName("Should accept approved pinned rootless BuildKit images with matching digest")
    void shouldAcceptApprovedRootlessImages(String approvedImage) {
        properties.setImage(approvedImage);
        properties.setImageDigest(BuildKitProperties.APPROVED_IMAGE_DIGESTS.get(approvedImage));
        assertThatCode(properties::validate).doesNotThrowAnyException();
    }

    @Test
    @DisplayName("Should accept approved platform child digests for multi-arch image")
    void shouldAcceptApprovedPlatformChildDigests() {
        properties.setImage("moby/buildkit:v0.18.2-rootless");
        // linux/amd64 digest
        properties.setImageDigest("sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a");
        assertThatCode(properties::validate).doesNotThrowAnyException();
        assertThat(properties.isDigestApproved("moby/buildkit:v0.18.2-rootless",
                "sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a")).isTrue();

        // linux/arm64 digest
        properties.setImageDigest("sha256:db7af72d1236f8b995cad4d0e5089327bbe349cccf42bb5de0b2f1e3a30106ff");
        assertThatCode(properties::validate).doesNotThrowAnyException();
        assertThat(properties.isDigestApproved("moby/buildkit:v0.18.2-rootless",
                "sha256:db7af72d1236f8b995cad4d0e5089327bbe349cccf42bb5de0b2f1e3a30106ff")).isTrue();
    }

    @Test
    @DisplayName("Should reject mismatched image digest with SecurityException")
    void shouldRejectMismatchedImageDigest() {
        properties.setImage("moby/buildkit:v0.18.2-rootless");
        properties.setImageDigest("sha256:0000000000000000000000000000000000000000000000000000000000000000");

        assertThatThrownBy(properties::validate)
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Image digest mismatch");
    }

    @Test
    @DisplayName("Should reject invalid digest format")
    void shouldRejectInvalidDigestFormat() {
        properties.setImageDigest("not-a-sha256-digest");
        assertThatThrownBy(properties::validate)
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Invalid image digest format");
    }

    @Test
    @DisplayName("Should reject rootless = false")
    void shouldRejectNonRootlessMode() {
        properties.setRootless(false);
        assertThatThrownBy(properties::validate)
                .isInstanceOf(SecurityException.class)
                .hasMessageContaining("Rootless mode must be enabled");
    }

    @Test
    @DisplayName("Should reject blank image or container name")
    void shouldRejectBlankRequiredFields() {
        properties.setImage("   ");
        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalArgumentException.class);

        properties.setImage("moby/buildkit:v0.18.2-rootless");
        properties.setContainerName("");
        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(doubles = {-1.0, 0.0, 32.5})
    @DisplayName("Should reject invalid CPU limits")
    void shouldRejectInvalidCpu(double cpu) {
        properties.setCpuLimit(cpu);
        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(longs = {100, 70000})
    @DisplayName("Should reject invalid memory limits")
    void shouldRejectInvalidMemory(long memory) {
        properties.setMemoryLimitMb(memory);
        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalArgumentException.class);
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, 10, 31, 32769})
    @DisplayName("Should reject invalid pids limits")
    void shouldRejectInvalidPids(long pids) {
        properties.setPidsLimit(pids);
        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("pids limit");
    }

    @Test
    @DisplayName("Should reject memory swap limit smaller than memory limit")
    void shouldRejectInvalidMemorySwap() {
        properties.setMemoryLimitMb(2048);
        properties.setMemorySwapLimitMb(1024);
        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("memorySwapLimitMb must be >= memoryLimitMb");
    }
}
