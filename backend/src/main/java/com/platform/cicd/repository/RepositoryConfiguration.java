package com.platform.cicd.repository;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.OneToOne;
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
@Table(name = "repository_configurations")
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@ToString(exclude = {"repository"})
public class RepositoryConfiguration {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @OneToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "repository_id", referencedColumnName = "id", nullable = false, unique = true)
    private Repository repository;

    @Column(name = "dockerfile_path", length = 255, nullable = false)
    @Builder.Default
    private String dockerfilePath = "Dockerfile";

    @Column(name = "build_context_path", length = 255, nullable = false)
    @Builder.Default
    private String buildContextPath = ".";

    @Column(name = "target_port", nullable = false)
    @Builder.Default
    private Integer targetPort = 8080;

    @Column(name = "env_variables_encrypted", columnDefinition = "TEXT")
    private String envVariablesEncrypted;

    @Column(name = "auto_deploy_branch", length = 100, nullable = false)
    @Builder.Default
    private String autoDeployBranch = "main";

    @Column(name = "auto_deploy_enabled", nullable = false)
    @Builder.Default
    private Boolean autoDeployEnabled = true;

    @Column(name = "preview_env_enabled", nullable = false)
    @Builder.Default
    private Boolean previewEnvEnabled = true;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        RepositoryConfiguration that = (RepositoryConfiguration) o;
        return id != null && Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }
}

