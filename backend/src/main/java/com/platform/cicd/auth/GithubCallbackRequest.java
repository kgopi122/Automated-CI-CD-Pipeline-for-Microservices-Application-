package com.platform.cicd.auth;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class GithubCallbackRequest {

    private String code;
    private String state;
    private String error;
    private String errorDescription;
}

