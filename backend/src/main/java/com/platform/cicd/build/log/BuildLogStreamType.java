package com.platform.cicd.build.log;

/**
 * Stream/channel origin of a build log entry.
 */
public enum BuildLogStreamType {
    STDOUT,
    STDERR,
    STAGE_EVENT
}

