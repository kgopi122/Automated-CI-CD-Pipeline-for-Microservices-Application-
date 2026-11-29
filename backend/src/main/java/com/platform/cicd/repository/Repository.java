package com.platform.cicd.repository;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.platform.cicd.user.User;
import jakarta.persistence.CascadeType;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.OneToOne;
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
    name = "repositories",
    uniqueConstraints = {
        @UniqueConstraint(name = "uq_repo_user_id", columnNames = {"id", "user_id"}),
        @UniqueConstraint(name = "uq_user_github_repo", columnNames = {"user_id", "github_repo_id"})
    }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@ToString(exclude = {"user", "configuration"})
public class Repository {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @JsonIgnore
    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", referencedColumnName = "id", nullable = false)
    private User user;

    @Column(name = "github_repo_id", nullable = false)
    private Long githubRepoId;

    @Column(name = "owner_name", length = 100, nullable = false)
    private String ownerName;

    @Column(name = "repo_name", length = 100, nullable = false)
    private String repoName;

    @Column(name = "full_name", length = 200, nullable = false)
    private String fullName;

    @Column(name = "clone_url", length = 512, nullable = false)
    private String cloneUrl;

    @Column(name = "default_branch", length = 100, nullable = false)
    @Builder.Default
    private String defaultBranch = "main";

    @Column(name = "is_private", nullable = false)
    @Builder.Default
    private Boolean isPrivate = true;

    @Column(name = "webhook_id")
    private Long webhookId;

    @JsonIgnore
    @Column(name = "webhook_secret_encrypted", length = 512)
    private String webhookSecretEncrypted;

    @Column(name = "is_active", nullable = false)
    @Builder.Default
    private Boolean isActive = true;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @JsonIgnore
    @OneToOne(mappedBy = "repository", cascade = CascadeType.ALL, fetch = FetchType.LAZY, orphanRemoval = true)
    private RepositoryConfiguration configuration;

    public void setConfiguration(RepositoryConfiguration configuration) {
        this.configuration = configuration;
        if (configuration != null) {
            configuration.setRepository(this);
        }
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        Repository that = (Repository) o;
        return id != null && Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }
}

