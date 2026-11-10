package com.platform.cicd.build;

import com.platform.cicd.github.WebhookDelivery;
import com.platform.cicd.pipeline.Pipeline;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.user.User;
import jakarta.persistence.CascadeType;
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
import jakarta.persistence.OneToMany;
import jakarta.persistence.OrderBy;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

@Entity
@Table(
    name = "builds",
    uniqueConstraints = {
        @UniqueConstraint(name = "uq_build_tenant_repo_scope", columnNames = {"id", "user_id", "repository_id"}),
        @UniqueConstraint(name = "uq_pipeline_build_number", columnNames = {"pipeline_id", "build_number"}),
        @UniqueConstraint(name = "uq_build_pipeline_webhook_delivery", columnNames = {"pipeline_id", "webhook_delivery_id"})
    }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@ToString(exclude = {"pipeline", "user", "repository", "stages", "webhookDelivery"})
public class Build {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "build_number", nullable = false)
    private Integer buildNumber;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "pipeline_id", referencedColumnName = "id", nullable = false)
    private Pipeline pipeline;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", referencedColumnName = "id", nullable = false)
    private User user;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "repository_id", referencedColumnName = "id", nullable = false)
    private Repository repository;

    @ManyToOne(fetch = FetchType.LAZY)
    @JoinColumn(name = "webhook_delivery_id", referencedColumnName = "id")
    private WebhookDelivery webhookDelivery;

    @Column(name = "jenkins_build_number")
    private Integer jenkinsBuildNumber;

    @Column(name = "jenkins_queue_id")
    private Long jenkinsQueueId;

    @Column(name = "jenkins_queue_url", length = 512)
    private String jenkinsQueueUrl;

    @Column(name = "commit_hash", length = 40, nullable = false)
    private String commitHash;

    @Column(name = "commit_message", columnDefinition = "TEXT")
    private String commitMessage;

    @Column(name = "commit_author", length = 100)
    private String commitAuthor;

    @Column(name = "branch", length = 100, nullable = false)
    private String branch;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", length = 32, nullable = false)
    @Builder.Default
    private BuildStatus status = BuildStatus.PENDING;

    @Column(name = "image_tag", length = 255)
    private String imageTag;

    @Column(name = "started_at")
    private Instant startedAt;

    @Column(name = "completed_at")
    private Instant completedAt;

    @Column(name = "recovered_at")
    private Instant recoveredAt;

    @Column(name = "duration_seconds")
    private Integer durationSeconds;

    @Column(name = "log_storage_uri", length = 512)
    private String logStorageUri;

    @Column(name = "error_message", length = 1024)
    private String errorMessage;

    @CreationTimestamp
    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @UpdateTimestamp
    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    @OneToMany(mappedBy = "build", cascade = CascadeType.ALL, fetch = FetchType.LAZY, orphanRemoval = true)
    @OrderBy("stageOrder ASC")
    @Builder.Default
    private List<BuildStage> stages = new ArrayList<>();

    public void setPipeline(Pipeline pipeline) {
        this.pipeline = pipeline;
        if (pipeline != null) {
            this.user = pipeline.getUser();
            this.repository = pipeline.getRepository();
        }
    }

    public void addStage(BuildStage stage) {
        stages.add(stage);
        stage.setBuild(this);
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (o == null || getClass() != o.getClass()) return false;
        Build that = (Build) o;
        return id != null && Objects.equals(id, that.id);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }
}

