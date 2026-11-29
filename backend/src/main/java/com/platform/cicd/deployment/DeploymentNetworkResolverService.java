package com.platform.cicd.deployment;

import com.platform.cicd.docker.DockerService;
import com.platform.cicd.pipeline.Pipeline;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.Yaml;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@Slf4j
public class DeploymentNetworkResolverService {

    private static final Pattern UPSTREAM_NOT_FOUND_PATTERN =
            Pattern.compile("host not found in upstream\\s+\"([^\"]+)\"");

    private final DockerService dockerService;

    @Getter
    @Builder
    @AllArgsConstructor
    public static class NetworkResolution {
        private final String architectureType; // FRONTEND_ONLY, BACKEND_ONLY, FULL_STACK, MULTI_SERVICE
        private final String targetNetwork;
        private final List<String> serviceAliases;
        private final List<String> requiredUpstreamServices;
        private final List<String> missingUpstreamServices;
        private final String diagnosticMessage;
    }

    @SuppressWarnings("unchecked")
    public NetworkResolution resolve(Pipeline pipeline, String imageTag) {
        Map<String, Object> composeServices = parseComposeServices(pipeline != null ? pipeline.getComposeContent() : null);
        String composeNetwork = parseComposeNetworkName(pipeline != null ? pipeline.getComposeContent() : null);

        String architecture = classifyArchitecture(pipeline, composeServices, imageTag);
        String matchedService = matchServiceForImage(composeServices, imageTag);
        List<String> aliases = new ArrayList<>();
        if (matchedService != null) {
            aliases.add(matchedService);
            Object svcObj = composeServices.get(matchedService);
            if (svcObj instanceof Map<?, ?> svcMap && svcMap.get("container_name") != null) {
                String cn = String.valueOf(svcMap.get("container_name")).trim();
                if (!cn.isEmpty() && !aliases.contains(cn)) {
                    aliases.add(cn);
                }
            }
        }

        Set<String> requiredUpstreams = new LinkedHashSet<>();
        if (matchedService != null && composeServices.get(matchedService) instanceof Map<?, ?> svcMap) {
            extractDependsOn(svcMap.get("depends_on"), composeServices, requiredUpstreams);
        }

        // If frontend image is deployed in a multi-service stack without explicit depends_on,
        // inspect compose for backend service names (e.g. springboot-backend, backend, api)
        if (requiredUpstreams.isEmpty() && isFrontendImage(imageTag) && composeServices.size() > 1) {
            for (Map.Entry<String, Object> entry : composeServices.entrySet()) {
                String svcName = entry.getKey();
                if (svcName.equals(matchedService)) continue;
                String lower = svcName.toLowerCase(Locale.ROOT);
                if (lower.contains("backend") || lower.contains("api") || lower.contains("server")) {
                    String hostAlias = svcName;
                    if (entry.getValue() instanceof Map<?, ?> m && m.get("container_name") != null) {
                        hostAlias = String.valueOf(m.get("container_name")).trim();
                    }
                    requiredUpstreams.add(hostAlias);
                }
            }
        }

        String targetNetwork = composeNetwork;
        List<String> missingUpstreams = new ArrayList<>();

        if (dockerService != null && dockerService.isConnected()) {
            for (String upstream : requiredUpstreams) {
                String runningNet = dockerService.findNetworkForRunningService(upstream);
                if (runningNet != null) {
                    if (targetNetwork == null || targetNetwork.isBlank()) {
                        targetNetwork = runningNet;
                    } else if (!targetNetwork.equals(runningNet)) {
                        // Prefer the actual live network where the running upstream resides
                        targetNetwork = runningNet;
                    }
                } else {
                    missingUpstreams.add(upstream);
                }
            }
            // Fallback discovery for frontend images when composeContent is absent or incomplete
            if ((targetNetwork == null || targetNetwork.isBlank()) && isFrontendImage(imageTag)) {
                for (String commonBackend : List.of("springboot-backend", "veritrue-backend", "backend", "api")) {
                    String runningNet = dockerService.findNetworkForRunningService(commonBackend);
                    if (runningNet != null) {
                        targetNetwork = runningNet;
                        break;
                    }
                }
            }
        }

        if ((targetNetwork == null || targetNetwork.isBlank())
                && ("FULL_STACK".equals(architecture) || "MULTI_SERVICE".equals(architecture))) {
            String repoSlug = (pipeline != null && pipeline.getRepository() != null && pipeline.getRepository().getFullName() != null)
                    ? pipeline.getRepository().getFullName().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-")
                    : "app";
            targetNetwork = "cicd-" + repoSlug + "-net";
        }

        String diag = null;
        if (!missingUpstreams.isEmpty()) {
            diag = "Required upstream service(s) not running on Docker network '" + targetNetwork + "': "
                    + String.join(", ", missingUpstreams);
        }

        return NetworkResolution.builder()
                .architectureType(architecture)
                .targetNetwork(targetNetwork)
                .serviceAliases(aliases)
                .requiredUpstreamServices(new ArrayList<>(requiredUpstreams))
                .missingUpstreamServices(missingUpstreams)
                .diagnosticMessage(diag)
                .build();
    }

    public static String extractUpstreamHostNotFound(String containerLogs) {
        if (containerLogs == null || containerLogs.isBlank()) {
            return null;
        }
        Matcher m = UPSTREAM_NOT_FOUND_PATTERN.matcher(containerLogs);
        return m.find() ? m.group(1) : null;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseComposeServices(String composeContent) {
        if (composeContent == null || composeContent.isBlank()) {
            return Collections.emptyMap();
        }
        try {
            Object loaded = new Yaml().load(composeContent);
            if (loaded instanceof Map<?, ?> root && root.get("services") instanceof Map<?, ?> services) {
                Map<String, Object> result = new LinkedHashMap<>();
                services.forEach((k, v) -> {
                    if (k != null) result.put(String.valueOf(k), v);
                });
                return result;
            }
        } catch (Exception e) {
            log.debug("Could not parse compose YAML for network resolution: {}", e.getMessage());
        }
        return Collections.emptyMap();
    }

    private String parseComposeNetworkName(String composeContent) {
        if (composeContent == null || composeContent.isBlank()) {
            return null;
        }
        try {
            Object loaded = new Yaml().load(composeContent);
            if (loaded instanceof Map<?, ?> root && root.get("networks") instanceof Map<?, ?> networks && !networks.isEmpty()) {
                for (Map.Entry<?, ?> entry : networks.entrySet()) {
                    if (entry.getValue() instanceof Map<?, ?> netCfg && netCfg.get("name") != null) {
                        return String.valueOf(netCfg.get("name")).trim();
                    }
                    if (entry.getKey() != null) {
                        return String.valueOf(entry.getKey()).trim();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    private String classifyArchitecture(Pipeline pipeline, Map<String, Object> composeServices, String imageTag) {
        if (composeServices.size() > 2) {
            return "MULTI_SERVICE";
        }
        if (composeServices.size() == 2) {
            return "FULL_STACK";
        }
        String tech = pipeline != null && pipeline.getDetectedTechnology() != null
                ? pipeline.getDetectedTechnology().toUpperCase(Locale.ROOT)
                : "";
        if (isFrontendImage(imageTag) || tech.contains("REACT") || tech.contains("NEXT")) {
            return "FRONTEND_ONLY";
        }
        return "BACKEND_ONLY";
    }

    private String matchServiceForImage(Map<String, Object> composeServices, String imageTag) {
        if (composeServices.isEmpty() || imageTag == null || imageTag.isBlank()) {
            return null;
        }
        String cleanImage = imageTag.toLowerCase(Locale.ROOT);
        int colon = cleanImage.lastIndexOf(':');
        if (colon > 0) cleanImage = cleanImage.substring(0, colon);

        for (String svc : composeServices.keySet()) {
            if (cleanImage.endsWith("-" + svc.toLowerCase(Locale.ROOT)) || cleanImage.endsWith("/" + svc.toLowerCase(Locale.ROOT))) {
                return svc;
            }
        }
        if (isFrontendImage(imageTag)) {
            for (String svc : composeServices.keySet()) {
                if (svc.toLowerCase(Locale.ROOT).contains("frontend")) return svc;
            }
        }
        return null;
    }

    private void extractDependsOn(Object dependsOnObj, Map<String, Object> composeServices, Set<String> target) {
        List<String> rawDeps = new ArrayList<>();
        if (dependsOnObj instanceof List<?> list) {
            for (Object o : list) {
                if (o != null) rawDeps.add(String.valueOf(o).trim());
            }
        } else if (dependsOnObj instanceof Map<?, ?> map) {
            for (Object k : map.keySet()) {
                if (k != null) rawDeps.add(String.valueOf(k).trim());
            }
        }
        for (String dep : rawDeps) {
            String host = dep;
            if (composeServices.get(dep) instanceof Map<?, ?> svcMap && svcMap.get("container_name") != null) {
                host = String.valueOf(svcMap.get("container_name")).trim();
            }
            target.add(host);
        }
    }

    private boolean isFrontendImage(String imageTag) {
        if (imageTag == null) return false;
        String lower = imageTag.toLowerCase(Locale.ROOT);
        return lower.contains("frontend") || lower.contains("nginx") || lower.contains("web");
    }
}
