package com.platform.cicd.build;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.time.Duration;

/**
 * Configuration properties for the background build execution worker and orchestrator.
 */
@Configuration
@ConfigurationProperties(prefix = "app.build.worker")
@Getter
@Setter
public class BuildWorkerProperties {

    /**
     * Master switch to enable or disable background build polling and execution.
     */
    private boolean enabled = true;

    /**
     * Polling interval in milliseconds between worker execution cycles.
     */
    private long pollIntervalMs = 5000;

    /**
     * Maximum number of pending builds claimed and processed in a single polling cycle.
     */
    private int maxBuildsPerPoll = 10;

    /**
     * Maximum number of concurrent build trigger threads in the bounded executor pool.
     */
    private int maxConcurrentTriggers = 5;

    /**
     * Whether progress tracking of QUEUED and BUILDING builds is enabled during worker cycles.
     */
    private boolean trackingEnabled = true;

    /**
     * Polling interval in milliseconds between active build tracking cycles (QUEUED, BUILDING).
     */
    private long trackingIntervalMs = 3000;

    /**
     * Maximum time in milliseconds to wait for active execution tasks during graceful shutdown.
     */
    private long shutdownTimeoutMs = 10000;

    public Duration getPollInterval() {
        return Duration.ofMillis(pollIntervalMs > 0 ? pollIntervalMs : 5000);
    }
}

