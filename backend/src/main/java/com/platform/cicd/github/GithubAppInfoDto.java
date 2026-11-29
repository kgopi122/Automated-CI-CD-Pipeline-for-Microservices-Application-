package com.platform.cicd.github;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class GithubAppInfoDto {

    private String appId;
    private String appName;
    private String clientId;
    private String installationUrl;
    private Boolean isConfigured;
}

