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
public class JenkinsQueueItem {

    private Long id;
    private Boolean blocked;
    private Boolean buildable;
    private Boolean stuck;
    private Boolean cancelled;
    private String why;
    private Long inQueueSince;
    private JenkinsNamedObject task;
    private JenkinsExecutable executable;
    private List<JenkinsAction> actions;
    private String params;

    public boolean isExecutable() {
        return executable != null && executable.getNumber() != null;
    }

    public Integer getBuildNumber() {
        return isExecutable() ? executable.getNumber() : null;
    }

    /**
     * Extracts parameters from queue item actions or raw params string.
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
        if (map.isEmpty() && params != null && !params.isBlank()) {
            for (String line : params.split("\n")) {
                int eq = line.indexOf('=');
                if (eq > 0) {
                    map.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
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
