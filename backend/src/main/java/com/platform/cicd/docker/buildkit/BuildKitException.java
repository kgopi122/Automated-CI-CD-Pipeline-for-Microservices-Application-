package com.platform.cicd.docker.buildkit;

/**
 * Exception thrown when a BuildKit runtime operation, security check, or lifecycle action fails.
 */
public class BuildKitException extends RuntimeException {

    public BuildKitException(String message) {
        super(message);
    }

    public BuildKitException(String message, Throwable cause) {
        super(message, cause);
    }
}

