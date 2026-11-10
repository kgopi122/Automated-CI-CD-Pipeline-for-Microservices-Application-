package com.platform.cicd.build;

public enum BuildStatus {
    PENDING,
    TRIGGERING,
    CANCELLATION_REQUESTED,
    QUEUED,
    BUILDING,
    SUCCESS,
    FAILED,
    ABORTED,
    UNCERTAIN
}
