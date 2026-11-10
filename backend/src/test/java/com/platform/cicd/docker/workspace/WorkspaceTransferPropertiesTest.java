package com.platform.cicd.docker.workspace;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class WorkspaceTransferPropertiesTest {

    @Test
    @DisplayName("Default properties: Valid by default")
    void shouldBeValidByDefault() {
        WorkspaceTransferProperties properties = new WorkspaceTransferProperties();
        properties.validate();

        assertThat(properties.isEnabled()).isTrue();
        assertThat(properties.getMaxWorkspaceSizeBytes()).isEqualTo(500L * 1024 * 1024);
        assertThat(properties.getMaxFileCount()).isEqualTo(10_000);
        assertThat(properties.getMaxIndividualFileSizeBytes()).isEqualTo(100L * 1024 * 1024);
        assertThat(properties.getTransferTimeoutSeconds()).isEqualTo(60L);
        assertThat(properties.getContainerWorkspaceBaseDir()).isEqualTo("/home/user/workspaces");
        assertThat(properties.isRejectSymlinks()).isTrue();
        assertThat(properties.isRejectSpecialFiles()).isTrue();
        assertThat(properties.getSecretExclusionPatterns()).contains(".env", "id_rsa");
    }

    @Test
    @DisplayName("Validation: Reject invalid container workspace base dir")
    void shouldRejectInvalidContainerWorkspaceBaseDir() {
        WorkspaceTransferProperties properties = new WorkspaceTransferProperties();
        properties.setContainerWorkspaceBaseDir("/var/run/invalid");

        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("must reside under /home/user/ or /tmp/");
    }

    @Test
    @DisplayName("Validation: Reject zero or negative size limits")
    void shouldRejectInvalidSizeLimits() {
        WorkspaceTransferProperties properties = new WorkspaceTransferProperties();
        properties.setMaxWorkspaceSizeBytes(-1);

        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Max workspace size must be between");
    }

    @Test
    @DisplayName("Validation: Reject individual file limit larger than workspace total")
    void shouldRejectIndividualLimitLargerThanWorkspaceTotal() {
        WorkspaceTransferProperties properties = new WorkspaceTransferProperties();
        properties.setMaxWorkspaceSizeBytes(1000);
        properties.setMaxIndividualFileSizeBytes(2000);

        assertThatThrownBy(properties::validate)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("Max individual file size must be between");
    }
}

