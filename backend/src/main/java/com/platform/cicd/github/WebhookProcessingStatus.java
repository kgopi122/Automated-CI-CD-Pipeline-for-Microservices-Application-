package com.platform.cicd.github;

public enum WebhookProcessingStatus {
    RECEIVED,
    PROCESSING,
    PROCESSED,
    IGNORED,
    FAILED,
    ADMISSION_BLOCKED,
    RETRY_PENDING
}


