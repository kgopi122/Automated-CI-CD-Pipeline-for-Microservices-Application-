package com.platform.cicd.deployment;

public enum DeploymentStatus {
    PENDING,
    VALIDATING,
    IMAGE_PREPARATION,
    DEPLOYING,
    STARTING,
    HEALTH_CHECKING,
    RUNNING,
    FAILED,
    STOPPING,
    STOPPED,
    RESTARTING,
    ROLLING_BACK,
    TERMINATED
}

