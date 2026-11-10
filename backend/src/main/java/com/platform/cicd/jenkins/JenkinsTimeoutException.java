package com.platform.cicd.jenkins;

public class JenkinsTimeoutException extends JenkinsException {

    private final String jobName;
    private final boolean outcomeUncertain;

    public JenkinsTimeoutException(String message, String jobName, Throwable cause) {
        super(message, cause);
        this.jobName = jobName;
        this.outcomeUncertain = true;
    }

    public String getJobName() {
        return jobName;
    }

    public boolean isOutcomeUncertain() {
        return outcomeUncertain;
    }
}

