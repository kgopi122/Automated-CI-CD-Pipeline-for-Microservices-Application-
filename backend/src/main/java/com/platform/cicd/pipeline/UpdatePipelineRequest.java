package com.platform.cicd.pipeline;

import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class UpdatePipelineRequest {

    @Size(max = 100, message = "Pipeline name must not exceed 100 characters")
    private String name;

    private PipelineTriggerType triggerType;
}
