package com.platform.cicd.pipeline;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.List;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class ConfigValidationResult {

    private boolean valid;
    private String fileType;
    private List<ConfigDiagnostic> errors;
    private List<ConfigDiagnostic> warnings;

    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ConfigDiagnostic {
        private Integer line;
        private String severity; // ERROR, WARNING
        private String message;
    }
}
