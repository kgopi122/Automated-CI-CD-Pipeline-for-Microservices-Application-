package com.platform.cicd.docker.builder;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DockerResourceLimitsTest {

    @Test
    @DisplayName("Should build valid resource limits from builder properties")
    void shouldBuildResourceLimitsFromProperties() {
        DockerBuilderProperties props = new DockerBuilderProperties();
        props.setCpuLimit(2.5);
        props.setMemoryLimitMb(4096);
        props.setMemorySwapLimitMb(4096);
        props.setPidsLimit(1024);
        props.setDiskLimitMb(20480);
        props.setTimeoutSeconds(600);
        props.setMaxConcurrentBuilds(5);
        props.setNetworkMode("bridge");

        DockerResourceLimits limits = DockerResourceLimits.fromProperties(props);

        assertThat(limits.getCpuLimit()).isEqualTo(2.5);
        assertThat(limits.getMemoryLimitBytes()).isEqualTo(4096L * 1024L * 1024L);
        assertThat(limits.getMemorySwapLimitBytes()).isEqualTo(4096L * 1024L * 1024L);
        assertThat(limits.getPidsLimit()).isEqualTo(1024);
        assertThat(limits.getDiskLimitBytes()).isEqualTo(20480L * 1024L * 1024L);
        assertThat(limits.getTimeout().toSeconds()).isEqualTo(600);
        assertThat(limits.getMaxConcurrentBuilds()).isEqualTo(5);
        assertThat(limits.getNetworkMode()).isEqualTo("bridge");
    }

    @Test
    @DisplayName("Should throw IllegalArgumentException when properties is null")
    void shouldThrowWhenPropertiesNull() {
        assertThatThrownBy(() -> DockerResourceLimits.fromProperties(null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("DockerBuilderProperties cannot be null");
    }

    @Test
    @DisplayName("Should correctly calculate effective swap and determine when swap is disabled")
    void shouldCalculateEffectiveSwapAndDisabledStatus() {
        DockerBuilderProperties props = new DockerBuilderProperties();
        props.setMemoryLimitMb(2048);
        props.setMemorySwapLimitMb(2048); // Equal to memory -> 0 extra swap

        DockerResourceLimits limitsEqual = DockerResourceLimits.fromProperties(props);
        assertThat(limitsEqual.getEffectiveSwapBytes()).isEqualTo(0L);
        assertThat(limitsEqual.isSwapDisabled()).isTrue();

        // When memorySwapLimitMb is higher (e.g. 3072 MB = 2048 MB memory + 1024 MB swap)
        props.setMemorySwapLimitMb(3072);
        DockerResourceLimits limitsExtra = DockerResourceLimits.fromProperties(props);
        assertThat(limitsExtra.getEffectiveSwapBytes()).isEqualTo(1024L * 1024L * 1024L);
        assertThat(limitsExtra.isSwapDisabled()).isFalse();

        // Unlimited swap (-1)
        props.setMemorySwapLimitMb(-1);
        DockerResourceLimits limitsUnlimited = DockerResourceLimits.fromProperties(props);
        assertThat(limitsUnlimited.getEffectiveSwapBytes()).isEqualTo(-1L);
        assertThat(limitsUnlimited.isSwapDisabled()).isFalse();
    }
}

