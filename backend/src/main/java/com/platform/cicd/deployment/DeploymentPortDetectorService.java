package com.platform.cicd.deployment;

import com.platform.cicd.docker.DockerImageInspectResult;
import com.platform.cicd.docker.DockerService;
import com.platform.cicd.pipeline.Pipeline;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class DeploymentPortDetectorService {

    private static final Pattern DOCKERFILE_EXPOSE_PATTERN =
            Pattern.compile("(?im)^\\s*EXPOSE\\s+(\\d{2,5})(?:/(?:tcp|udp))?");
    private static final Pattern COMPOSE_PORT_PATTERN =
            Pattern.compile("[\"']?(?:\\d{2,5}:)?(\\d{2,5})(?:/(?:tcp|udp))?[\"']?");
    private static final Set<Integer> RESERVED_PLATFORM_PORTS = Set.of(3306, 5173, 8080, 8081);

    private final DockerService dockerService;

    public int detectContainerPort(Pipeline pipeline, DockerImageInspectResult imageInspect) {
        if (imageInspect != null && imageInspect.getExposedPorts() != null && !imageInspect.getExposedPorts().isEmpty()) {
            return imageInspect.getExposedPorts().get(0);
        }

        if (pipeline != null && pipeline.getDockerfileContent() != null) {
            Matcher m = DOCKERFILE_EXPOSE_PATTERN.matcher(pipeline.getDockerfileContent());
            if (m.find()) {
                int port = parseValidPort(m.group(1));
                if (port > 0) return port;
            }
        }

        if (pipeline != null && pipeline.getComposeContent() != null) {
            String content = pipeline.getComposeContent();
            int portsIdx = content.indexOf("ports:");
            if (portsIdx >= 0) {
                String slice = content.substring(portsIdx, Math.min(content.length(), portsIdx + 250));
                Matcher m = COMPOSE_PORT_PATTERN.matcher(slice);
                if (m.find()) {
                    int port = parseValidPort(m.group(1));
                    if (port > 0) return port;
                }
            }
        }

        String tech = pipeline != null && pipeline.getDetectedTechnology() != null
                ? pipeline.getDetectedTechnology().toUpperCase()
                : "";
        if (tech.contains("SPRING") || tech.contains("JAVA") || tech.contains("MAVEN") || tech.contains("GRADLE")) {
            return 8080;
        }
        if (tech.contains("PYTHON") || tech.contains("FASTAPI") || tech.contains("DJANGO")) {
            return 8000;
        }
        if (tech.contains("FLASK")) {
            return 5000;
        }
        if (tech.contains("NGINX") || tech.contains("STATIC") || tech.contains("HTML")) {
            return 80;
        }
        if (tech.contains("NODE") || tech.contains("REACT") || tech.contains("NEXT") || tech.contains("EXPRESS")) {
            return 3000;
        }
        return 8080;
    }

    public int suggestAvailableHostPort(int preferredContainerPort) {
        int candidate = preferredContainerPort;
        if (candidate >= 1024 && !RESERVED_PLATFORM_PORTS.contains(candidate) && dockerService.isHostPortAvailable(candidate)) {
            return candidate;
        }
        for (int port = 8100; port <= 8999; port++) {
            if (!RESERVED_PLATFORM_PORTS.contains(port) && dockerService.isHostPortAvailable(port)) {
                return port;
            }
        }
        return 8100;
    }

    public boolean isReservedPlatformPort(int port) {
        return RESERVED_PLATFORM_PORTS.contains(port);
    }

    private int parseValidPort(String raw) {
        try {
            int p = Integer.parseInt(raw.trim());
            return (p >= 1 && p <= 65535) ? p : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }
}
