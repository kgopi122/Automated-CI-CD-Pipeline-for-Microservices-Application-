package com.platform.cicd.docker;

import lombok.Builder;
import lombok.Getter;

/**
 * Docker daemon operating and host system metrics.
 */
@Getter
@Builder
public class DockerDaemonInfo {
    private String id;
    private String name;
    private String operatingSystem;
    private String osType;
    private String architecture;
    private Integer containers;
    private Integer containersRunning;
    private Integer containersPaused;
    private Integer containersStopped;
    private Integer images;
    private String serverVersion;
    private String rootDir;
    private Long memTotal;
    private Integer ncpu;
    private String driver;
    private Boolean memoryLimit;
    private Boolean swapLimit;
    private Boolean cpuCfsPeriod;
    private Boolean cpuCfsQuota;
    private Boolean oomKillDisable;
}

