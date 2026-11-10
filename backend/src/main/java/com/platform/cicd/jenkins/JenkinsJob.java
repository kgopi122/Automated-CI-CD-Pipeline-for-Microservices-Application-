package com.platform.cicd.jenkins;

import com.platform.cicd.repository.Repository;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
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
    name = "jenkins_jobs",
    uniqueConstraints = {
        @UniqueConstraint(name = "uq_repo_job_type", columnNames = {"repository_id", "job_type"})
    }
)
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
@Builder
@ToString(exclude = {"repository"})
public class JenkinsJob {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "repository_id", referencedColumnName = "id", nullable = false)
    private Repository repository;

    @Column(name = "job_type", length = 32, nullable = false)
    @Builder.Default
    private String jobType = "DEFAULT";

    @Column(name = "job_name", length = 150, nullable = false, unique = true)
    private String jobName;

    @Column(name = "job_url", length = 512, nullable = false)
    private String jobUrl;

    @Column(name = "jenkinsfile_strategy", length = 32, nullable = false)
    @Builder.Default
    private String jenkinsfileStrategy = "DYNAMIC";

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
        JenkinsJob that = (JenkinsJob) o;
        return jobName != null && Objects.equals(jobName, that.jobName);
    }

    @Override
    public int hashCode() {
        return getClass().hashCode();
    }
}

