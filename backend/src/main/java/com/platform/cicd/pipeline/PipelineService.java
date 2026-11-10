package com.platform.cicd.pipeline;

import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import com.platform.cicd.repository.Repository;
import com.platform.cicd.repository.RepositoryRepository;
import com.platform.cicd.user.User;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;

@Service
@RequiredArgsConstructor
public class PipelineService {

    private final PipelineRepository pipelineRepository;
    private final RepositoryRepository repositoryRepository;

    @Transactional
    public Pipeline createPipeline(Long trustedUserId, Long repositoryId, String name, PipelineTriggerType triggerType) {
        if (name == null || name.isBlank()) {
            throw new IllegalArgumentException("Pipeline name cannot be empty");
        }
        if (triggerType == null) {
            throw new IllegalArgumentException("Pipeline trigger type is required");
        }

        Repository repository = repositoryRepository.findByIdAndUserId(repositoryId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Repository not found with id: " + repositoryId));

        User user = repository.getUser();

        Pipeline pipeline = Pipeline.builder()
                .repository(repository)
                .user(user)
                .name(name.trim())
                .triggerType(triggerType)
                .status(PipelineStatus.IDLE)
                .build();

        return pipelineRepository.save(pipeline);
    }

    @Transactional(readOnly = true)
    public Pipeline getPipeline(Long trustedUserId, Long pipelineId) {
        return pipelineRepository.findByIdAndUserId(pipelineId, trustedUserId)
                .orElseThrow(() -> new ResourceNotFoundException("Pipeline not found with id: " + pipelineId));
    }

    @Transactional(readOnly = true)
    public List<Pipeline> getPipelinesByRepository(Long trustedUserId, Long repositoryId) {
        // Enforce repository ownership before returning its pipelines
        if (!repositoryRepository.existsById(repositoryId)) {
            throw new ResourceNotFoundException("Repository not found with id: " + repositoryId);
        }
        return pipelineRepository.findByRepositoryIdAndUserId(repositoryId, trustedUserId);
    }

    @Transactional(readOnly = true)
    public List<Pipeline> getUserPipelines(Long trustedUserId) {
        return pipelineRepository.findByUserId(trustedUserId);
    }

    @Transactional
    public Pipeline updatePipeline(Long trustedUserId, Long pipelineId, String name, PipelineTriggerType triggerType) {
        Pipeline pipeline = getPipeline(trustedUserId, pipelineId);

        if (name != null && !name.isBlank()) {
            pipeline.setName(name.trim());
        }
        if (triggerType != null) {
            pipeline.setTriggerType(triggerType);
        }

        return pipelineRepository.save(pipeline);
    }

    @Transactional
    public Pipeline updatePipelineStatus(Long trustedUserId, Long pipelineId, PipelineStatus status) {
        Pipeline pipeline = getPipeline(trustedUserId, pipelineId);
        pipeline.setStatus(status);
        if (status == PipelineStatus.RUNNING) {
            pipeline.setLastRunAt(Instant.now());
        }
        return pipelineRepository.save(pipeline);
    }

    @Transactional
    public void deletePipeline(Long trustedUserId, Long pipelineId) {
        Pipeline pipeline = getPipeline(trustedUserId, pipelineId);
        pipelineRepository.delete(pipeline);
    }
}

