package com.platform.cicd.common;

import com.platform.cicd.user.User;
import com.platform.cicd.user.UserRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
public class AuditLogService {

    private final AuditLogRepository auditLogRepository;
    private final UserRepository userRepository;

    private static final Pattern SENSITIVE_DATA_PATTERN = Pattern.compile(
            "(?i)\"(password|secret|token|accesstoken|refreshtoken|key|authorization|credentials)\"\\s*:\\s*\"[^\"]+\""
    );

    @Transactional
    public AuditLog logUserAction(Long trustedUserId,
                                  String action,
                                  String entityType,
                                  Long entityId,
                                  String ipAddress,
                                  String userAgent,
                                  String detailsJson) {
        User user = null;
        if (trustedUserId != null) {
            user = userRepository.findById(trustedUserId).orElse(null);
        }
        return recordLog(user, action, entityType, entityId, ipAddress, userAgent, detailsJson);
    }

    @Transactional
    public AuditLog logSystemAction(String action,
                                    String entityType,
                                    Long entityId,
                                    String detailsJson) {
        return recordLog(null, action, entityType, entityId, "SYSTEM", "INTERNAL_DAEMON", detailsJson);
    }

    @Transactional(readOnly = true)
    public List<AuditLog> getUserAuditLogs(Long trustedUserId) {
        return auditLogRepository.findByUserIdOrderByCreatedAtDesc(trustedUserId);
    }

    @Transactional(readOnly = true)
    public List<AuditLog> getEntityAuditLogs(String entityType, Long entityId) {
        return auditLogRepository.findByEntityTypeAndEntityIdOrderByCreatedAtDesc(entityType, entityId);
    }

    private AuditLog recordLog(User user,
                               String action,
                               String entityType,
                               Long entityId,
                               String ipAddress,
                               String userAgent,
                               String detailsJson) {
        if (action == null || action.isBlank()) {
            throw new IllegalArgumentException("Audit action is required");
        }
        if (entityType == null || entityType.isBlank()) {
            throw new IllegalArgumentException("Audit entity type is required");
        }

        String sanitizedDetails = detailsJson != null ? sanitizeSensitiveDetails(detailsJson) : null;

        AuditLog log = AuditLog.builder()
                .user(user)
                .action(action.trim().toUpperCase())
                .entityType(entityType.trim().toUpperCase())
                .entityId(entityId)
                .ipAddress(ipAddress)
                .userAgent(userAgent)
                .detailsJson(sanitizedDetails)
                .build();

        return auditLogRepository.save(log);
    }

    private String sanitizeSensitiveDetails(String input) {
        return SENSITIVE_DATA_PATTERN.matcher(input)
                .replaceAll("\"$1\":\"[REDACTED]\"");
    }
}

