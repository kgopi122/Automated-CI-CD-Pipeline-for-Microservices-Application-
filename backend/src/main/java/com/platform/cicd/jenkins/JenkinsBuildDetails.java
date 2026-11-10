package com.platform.cicd.jenkins;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class JenkinsBuildDetails {

    private Integer number;
    private String url;
    private Boolean building;
    private String result;
    private Long duration;
    private Long estimatedDuration;
    private Long timestamp;
    private String fullDisplayName;
    private String displayName;
    private String description;
    private Integer queueId;
    private List<JenkinsAction> actions;

    /**
     * Extracts parameters from build actions.
     */
    public Map<String, String> getParameters() {
        Map<String, String> map = new HashMap<>();
        if (actions != null) {
            for (JenkinsAction action : actions) {
                if (action != null && action.getParameters() != null) {
                    for (JenkinsParameterValue param : action.getParameters()) {
                        if (param != null && param.getName() != null) {
                            map.put(param.getName(), param.getValueAsString());
                        }
                    }
                }
            }
        }
        return Collections.unmodifiableMap(map);
    }

    /**
     * Retrieves a specific parameter value by name.
     */
    public String getParameter(String paramName) {
        if (paramName == null || paramName.isBlank()) {
            return null;
        }
        return getParameters().get(paramName.trim());
    }
}
