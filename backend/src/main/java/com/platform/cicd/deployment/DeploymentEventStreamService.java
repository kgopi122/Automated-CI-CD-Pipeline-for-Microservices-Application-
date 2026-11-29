package com.platform.cicd.deployment;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

@Service
@Slf4j
public class DeploymentEventStreamService {

    private static final long SSE_TIMEOUT_MS = 300_000L;
    private static final int MAX_BUFFERED_LOGS = 200;

    private final Map<Long, CopyOnWriteArrayList<SseEmitter>> emitters = new ConcurrentHashMap<>();
    private final Map<Long, List<String>> logBuffers = new ConcurrentHashMap<>();

    public SseEmitter subscribe(Long deploymentId) {
        SseEmitter emitter = new SseEmitter(SSE_TIMEOUT_MS);
        emitters.computeIfAbsent(deploymentId, k -> new CopyOnWriteArrayList<>()).add(emitter);

        emitter.onCompletion(() -> removeEmitter(deploymentId, emitter));
        emitter.onTimeout(() -> removeEmitter(deploymentId, emitter));
        emitter.onError(e -> removeEmitter(deploymentId, emitter));

        List<String> buffered = logBuffers.get(deploymentId);
        if (buffered != null && !buffered.isEmpty()) {
            try {
                for (String line : buffered) {
                    emitter.send(SseEmitter.event()
                            .name("deployment-log")
                            .data(Map.of("deploymentId", deploymentId, "line", line, "timestamp", Instant.now().toString())));
                }
            } catch (IOException e) {
                removeEmitter(deploymentId, emitter);
            }
        }
        return emitter;
    }

    public void appendLog(Long deploymentId, String line) {
        if (deploymentId == null || line == null) return;
        String formatted = "[" + Instant.now() + "] " + line;
        List<String> buffer = logBuffers.computeIfAbsent(deploymentId, k -> new CopyOnWriteArrayList<>());
        buffer.add(formatted);
        while (buffer.size() > MAX_BUFFERED_LOGS) {
            buffer.remove(0);
        }
        broadcast(deploymentId, "deployment-log", Map.of(
                "deploymentId", deploymentId,
                "line", formatted,
                "timestamp", Instant.now().toString()
        ));
    }

    public void publishStatus(DeploymentResponse response) {
        if (response == null || response.getId() == null) return;
        broadcast(response.getId(), "deployment-status", response);
    }

    public List<String> getBufferedLogs(Long deploymentId) {
        return logBuffers.getOrDefault(deploymentId, List.of());
    }

    private void broadcast(Long deploymentId, String eventName, Object payload) {
        CopyOnWriteArrayList<SseEmitter> list = emitters.get(deploymentId);
        if (list == null || list.isEmpty()) return;

        for (SseEmitter emitter : list) {
            try {
                emitter.send(SseEmitter.event().name(eventName).data(payload));
            } catch (Exception e) {
                removeEmitter(deploymentId, emitter);
            }
        }
    }

    private void removeEmitter(Long deploymentId, SseEmitter emitter) {
        CopyOnWriteArrayList<SseEmitter> list = emitters.get(deploymentId);
        if (list != null) {
            list.remove(emitter);
            if (list.isEmpty()) {
                emitters.remove(deploymentId);
            }
        }
    }
}
