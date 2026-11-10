package com.platform.cicd.jenkins;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class JenkinsParameterValue {

    @JsonProperty("_class")
    private String clazz;

    private String name;

    private Object value;

    public String getValueAsString() {
        return value != null ? String.valueOf(value) : null;
    }
}

