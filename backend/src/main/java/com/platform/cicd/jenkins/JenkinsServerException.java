package com.platform.cicd.jenkins;

public class JenkinsServerException extends JenkinsException {

    public JenkinsServerException(String message) {
        super(message);
    }

    public JenkinsServerException(String message, Throwable cause) {
        super(message, cause);
    }
}

