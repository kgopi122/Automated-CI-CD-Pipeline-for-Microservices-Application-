package com.platform.cicd.docker;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.List;
import java.util.Map;

@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class DockerImageInspectResult {
    private String id;
    private List<String> repoTags;
    private List<String> repoDigests;
    private String architecture;
    private String created;
    private Long size;
    private List<Integer> exposedPorts;
    private Map<String, String> labels;
}
