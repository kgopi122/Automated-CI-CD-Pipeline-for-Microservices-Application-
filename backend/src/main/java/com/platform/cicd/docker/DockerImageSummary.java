package com.platform.cicd.docker;

import lombok.Builder;
import lombok.Getter;

import java.util.List;

/**
 * Summary information for a local Docker image.
 */
@Getter
@Builder
public class DockerImageSummary {
    private String id;
    private List<String> repoTags;
    private Long created;
    private Long size;
    private Long virtualSize;
}

