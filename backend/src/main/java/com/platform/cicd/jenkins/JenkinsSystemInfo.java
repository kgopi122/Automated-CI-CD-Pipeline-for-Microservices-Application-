package com.platform.cicd.jenkins;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class JenkinsSystemInfo {

    private String mode;
    private String nodeDescription;
    private String nodeName;
    private Integer numExecutors;
    private Boolean quietingDown;
    private Boolean terminating;
    private Boolean useCrumbs;
    private Boolean useSecurity;
    private String url;
}

