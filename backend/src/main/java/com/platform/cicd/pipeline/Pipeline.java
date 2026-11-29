package com.platform.cicd.pipeline;

import com.fasterxml.jackson.annotation.JsonIgnore;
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
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.Table;
import jakarta.persistence.UniqueConstraint;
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
    name = "pipelines",
    uniqueConstraints = {
        @UniqueConstraint(name = "uq_pipeline_scope", columnNames = {"id", "user_id", "repository_id"})
    }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@ToString(exclude = {"repository", "user", "envVariablesEncrypted"})
public class Pipeline {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "repository_id", referencedColumnName = "id", nullable = false)
    private Repository repository;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", referencedColumnName = "id", nullable = false)
    private User user;

    @Column(name = "name", length = 100, nullable = false)
    private String name;

    @Column(name = "branch", length = 100, nullable = false)
    @Builder.Default
    private String branch = "main";

    @Column(name = "detected_technology", length = 64)
    private String detectedTechnology;

    @Column(name = "install_command", length = 512)
    private String installCommand;

    @Column(name = "build_command", length = 512)
    private String buildCommand;

    @Column(name = "test_command", length = 512)
    private String testCommand;

    @Column(name = "dockerfile_path", length = 255, nullable = false)
    @Builder.Default
    private String dockerfilePath = "Dockerfile";

    @Column(name = "docker_image_name", length = 255)
    private String dockerImageName;

    @Column(name = "docker_image_tag", length = 100)
    @Builder.Default
    private String dockerImageTag = "latest";

    @JsonIgnore
    @Column(name = "env_variables_encrypted", columnDefinition = "TEXT")
    private String envVariablesEncrypted;

    @Column(name = "auto_deploy_enabled", nullable = false)
    @Builder.Default
    private Boolean autoDeployEnabled = false;

    @Column(name = "require_approval", nullable = false)
    @Builder.Default
    private Boolean requireApproval = true;

    @Column(name = "jenkinsfile_path", length = 255)
    private String jenkinsfilePath;

    @Column(name = "jenkinsfile_source", length = 32)
    private String jenkinsfileSource;

    @Column(name = "jenkinsfile_content", columnDefinition = "MEDIUMTEXT")
    private String jenkinsfileContent;

    @Column(name = "dockerfile_source", length = 32)
    private String dockerfileSource;

    @Column(name = "dockerfile_content", columnDefinition = "MEDIUMTEXT")
    private String dockerfileContent;

    @Column(name = "docker_build_context", length = 255)
    private String dockerBuildContext;

    @Column(name = "compose_path", length = 255)
    private String composePath;

    @Column(name = "compose_source", length = 32)
    private String composeSource;

    @Column(name = "compose_content", columnDefinition = "MEDIUMTEXT")
    private String composeContent;

    @Enumerated(EnumType.STRING)
    @Column(name = "trigger_type", length = 32, nullable = false)
    private PipelineTriggerType triggerType;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", length = 32, nullable = false)
    @Builder.Default
    private PipelineStatus status = PipelineStatus.IDLE;

    @Column(name = "last_run_at")
    private Instant lastRunAt;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    public void setRepository(Repository repository) {
        this.repository = repository;
        if (repository != null && this.user == null) {
            this.user = repository.getUser();
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        Pipeline that = (Pipeline) o;
        return id != null && Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }
}

