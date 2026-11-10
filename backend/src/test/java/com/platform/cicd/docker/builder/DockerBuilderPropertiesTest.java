package com.platform.cicd.docker.builder;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DockerBuilderPropertiesTest {

    private DockerBuilderProperties properties;

    @BeforeEach
    void setUp() {
        properties = new DockerBuilderProperties();
        properties.setEnabled(true);
        properties.setRootless(true);
        properties.setWorkspaceBaseDir("target/workspaces/builds");
        properties.setMaxConcurrentBuilds(3);
        properties.setCpuLimit(2.0);
        properties.setMemoryLimitMb(2048);
        properties.setDiskLimitMb(10240);
        properties.setTimeoutSeconds(900);
        properties.setNetworkMode("bridge");
    }

    @Test
    @DisplayName("Should validate successfully with valid default configuration")
    void shouldValidateDefaultProperties() {
        assertThatCode(properties::validate).doesNotThrowAnyException();
        assertThat(properties.getMemoryLimitBytes()).isEqualTo(2048L * 1024L * 1024L);
        assertThat(properties.getDiskLimitBytes()).isEqualTo(10240L * 1024L * 1024L);
        assertThat(properties.getTimeout().toSeconds()).isEqualTo(900);
    }

    @ParameterizedTest
    @ValueSource(doubles = {-1.0, 0.0, 32.5, 100.0})
    @DisplayName("Should reject invalid CPU limits")
    void shouldRejectInvalidCpuLimits(double invalidCpu) {
        properties.setCpuLimit(invalidCpu);
        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("CPU limit");
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, 100, 255, 65537, 100000})
    @DisplayName("Should reject invalid memory limits")
    void shouldRejectInvalidMemoryLimits(long invalidMemory) {
        properties.setMemoryLimitMb(invalidMemory);
        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("memory limit");
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, 500, 1048577})
    @DisplayName("Should reject invalid disk limits")
    void shouldRejectInvalidDiskLimits(long invalidDisk) {
        properties.setDiskLimitMb(invalidDisk);
        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("disk limit");
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, 10, 29, 7201, 100000})
    @DisplayName("Should reject invalid timeout seconds")
    void shouldRejectInvalidTimeoutSeconds(long invalidTimeout) {
        properties.setTimeoutSeconds(invalidTimeout);
        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("timeout");
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 51, 100})
    @DisplayName("Should reject invalid max concurrent builds")
    void shouldRejectInvalidMaxConcurrentBuilds(int invalidMax) {
        properties.setMaxConcurrentBuilds(invalidMax);
        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("concurrent builds");
    }

    @ParameterizedTest
    @ValueSource(strings = {"host", "HOST", "Host"})
    @DisplayName("Should strictly reject host network mode for security isolation")
    void shouldRejectHostNetworkMode(String hostMode) {
        properties.setNetworkMode(hostMode);
        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Host network mode is strictly prohibited");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "   "})
    @DisplayName("Should reject blank network mode")
    void shouldRejectBlankNetworkMode(String blankMode) {
        properties.setNetworkMode(blankMode);
        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("network mode");
    }

    @ParameterizedTest
    @ValueSource(longs = {-1, 0, 10, 31, 32769, 100000})
    @DisplayName("Should reject invalid PIDs limit")
    void shouldRejectInvalidPidsLimit(long invalidPids) {
        properties.setPidsLimit(invalidPids);
        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("pids limit");
    }

    @Test
    @DisplayName("Should reject memory swap limit smaller than memory limit")
    void shouldRejectMemorySwapSmallerThanMemory() {
        properties.setMemoryLimitMb(2048);
        properties.setMemorySwapLimitMb(1024);
        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("memorySwapLimitMb must be >= memoryLimitMb");
    }
}

