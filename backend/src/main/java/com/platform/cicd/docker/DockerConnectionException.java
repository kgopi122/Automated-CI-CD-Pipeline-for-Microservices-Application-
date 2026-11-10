package com.platform.cicd.docker;

public class DockerConnectionException extends DockerException {
    public DockerConnectionException(String message) {
        super(message);
    }

    public DockerConnectionException(String message, Throwable cause) {
        super(message, cause);
    }
}

