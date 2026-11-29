package com.platform.cicd.deployment;

import com.platform.cicd.build.Build;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.user.User;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.Index;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;
import lombok.ToString;
import org.hibernate.annotations.CreationTimestamp;
import org.hibernate.annotations.UpdateTimestamp;

import java.time.Instant;
import java.util.Objects;

@Entity
@Table(
    name = "deployments",
    indexes = {
        @Index(name = "idx_deployments_build_scope", columnList = "build_id, user_id, repository_id"),
        @Index(name = "idx_deployments_status", columnList = "status"),
        @Index(name = "idx_deployments_expires_at", columnList = "expires_at")
    }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@ToString(exclude = {"build", "user", "repository", "envVariablesEncrypted"})
public class Deployment {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "build_id", referencedColumnName = "id", nullable = false)
    private Build build;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", referencedColumnName = "id", nullable = false)
    private User user;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "repository_id", referencedColumnName = "id", nullable = false)
    private Repository repository;

    @Column(name = "pipeline_id")
    private Long pipelineId;

    @Column(name = "environment_name", length = 64, nullable = false)
    private String environmentName;

    @Column(name = "deployment_mode", length = 32, nullable = false)
    @Builder.Default
    private String deploymentMode = "CONTAINER";

    @Column(name = "restart_policy", length = 32, nullable = false)
    @Builder.Default
    private String restartPolicy = "unless-stopped";

    @Column(name = "container_id", length = 128)
    private String containerId;

    @Column(name = "container_name", length = 128)
    private String containerName;

    @Column(name = "preview_subdomain", length = 100, nullable = false, unique = true)
    private String previewSubdomain;

    @Column(name = "preview_url", length = 255, nullable = false)
    private String previewUrl;

    @Column(name = "allocated_port")
    private Integer allocatedPort;

    @Column(name = "container_port")
    private Integer containerPort;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", length = 32, nullable = false)
    @Builder.Default
    private DeploymentStatus status = DeploymentStatus.STARTING;

    @Enumerated(EnumType.STRING)
    @Column(name = "health_status", length = 32, nullable = false)
    @Builder.Default
    private DeploymentHealthStatus healthStatus = DeploymentHealthStatus.UNKNOWN;

    @Enumerated(EnumType.STRING)
    @Column(name = "approval_status", length = 32, nullable = false)
    @Builder.Default
    private DeploymentApprovalStatus approvalStatus = DeploymentApprovalStatus.PENDING;

    @Column(name = "approved_by")
    private Long approvedBy;

    @Column(name = "approved_at")
    private Instant approvedAt;

    @Column(name = "approval_comment", length = 512)
    private String approvalComment;

    @Column(name = "env_variables_encrypted", columnDefinition = "TEXT")
    private String envVariablesEncrypted;

    @Column(name = "image_tag", length = 255)
    private String imageTag;

    @Column(name = "docker_image_name", length = 255)
    private String dockerImageName;

    @Column(name = "image_published", nullable = false)
    @Builder.Default
    private Boolean imagePublished = false;

    @Column(name = "health_check_path", length = 255)
    private String healthCheckPath;

    @Column(name = "error_message", columnDefinition = "TEXT")
    private String errorMessage;

    @Column(name = "log_storage_uri", length = 512)
    private String logStorageUri;

    @Column(name = "last_health_check")
    private Instant lastHealthCheck;

    @Column(name = "started_at")
    private Instant startedAt;

    @Column(name = "stopped_at")
    private Instant stoppedAt;

    @Column(name = "expires_at")
    private Instant expiresAt;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public void setBuild(Build build) {
        this.build = build;
        if (build != null) {
            this.user = build.getUser();
            this.repository = build.getRepository();
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        Deployment that = (Deployment) o;
        return id != null && Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }
}

