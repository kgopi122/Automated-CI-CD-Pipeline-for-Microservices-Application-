package com.platform.cicd.github;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class GithubWebhookResponse {

    private String status;
    private String deliveryId;
    private String message;
}

