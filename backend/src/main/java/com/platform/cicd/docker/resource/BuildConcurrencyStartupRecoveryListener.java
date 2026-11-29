package com.platform.cicd.docker.resource;

import com.platform.cicd.build.Build;
import com.platform.cicd.build.BuildRepository;
import com.platform.cicd.build.BuildStatus;
import com.platform.cicd.docker.DockerService;
import com.platform.cicd.docker.buildkit.BuildKitProperties;
import jakarta.annotation.Nullable;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * Startup listener that reconstructs in-flight and unconfirmed concurrency slot
 * reservations from database build records and inspects runtime availability,
 * governing the platform BuildAdmissionGate.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Admission gate starts in RECOVERY_REQUIRED.</li>
 *   <li>Queries persisted records for active (BUILDING, TRIGGERING, QUEUED) and UNCERTAIN builds.</li>
 *   <li>Pre-allocates concurrency permits to prevent newly arriving builds from exceeding maxSlots.</li>
 *   <li>Inspects Docker and BuildKit runtime availability before opening admission.</li>
 *   <li>Transitions admission gate to READY only if recovery and runtime checks succeed.</li>
 *   <li>Locks the gate if database query or runtime inspection fails.</li>
 * </ul>
 */
@Component
@Slf4j
public class BuildConcurrencyStartupRecoveryListener {

    private static final Set<BuildStatus> IN_FLIGHT_STATUSES = EnumSet.of(
            BuildStatus.BUILDING,
            BuildStatus.TRIGGERING,
            BuildStatus.QUEUED,
            BuildStatus.UNCERTAIN
    );

    private final BuildConcurrencyLimiter concurrencyLimiter;
    private final BuildRepository buildRepository;
    private final BuildAdmissionGate admissionGate;
    private final DockerService dockerService;
    private final BuildKitProperties buildKitProperties;
    private final com.platform.cicd.docker.buildkit.BuildKitRuntimeManager buildKitRuntimeManager;

    @Autowired
    public BuildConcurrencyStartupRecoveryListener(
            BuildConcurrencyLimiter concurrencyLimiter,
            @Nullable @Autowired(required = false) BuildRepository buildRepository,
            @Nullable @Autowired(required = false) BuildAdmissionGate admissionGate,
            @Nullable @Autowired(required = false) DockerService dockerService,
            @Nullable @Autowired(required = false) BuildKitProperties buildKitProperties,
            @Nullable @Autowired(required = false) com.platform.cicd.docker.buildkit.BuildKitRuntimeManager buildKitRuntimeManager) {
        this.concurrencyLimiter = concurrencyLimiter;
        this.buildRepository = buildRepository;
        this.admissionGate = admissionGate != null ? admissionGate : new BuildAdmissionGate();
        this.dockerService = dockerService;
        this.buildKitProperties = buildKitProperties;
        this.buildKitRuntimeManager = buildKitRuntimeManager;
    }

    public BuildConcurrencyStartupRecoveryListener(
            BuildConcurrencyLimiter concurrencyLimiter,
            BuildRepository buildRepository,
            BuildAdmissionGate admissionGate,
            DockerService dockerService,
            BuildKitProperties buildKitProperties) {
        this(concurrencyLimiter, buildRepository, admissionGate, dockerService, buildKitProperties, null);
    }

    public BuildConcurrencyStartupRecoveryListener(
            BuildConcurrencyLimiter concurrencyLimiter,
            BuildRepository buildRepository) {
        this(concurrencyLimiter, buildRepository, new BuildAdmissionGate(), null, null, null);
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        performStartupRecoveryAndRuntimeInspection();
    }

    /**
     * Executes the complete startup recovery sequence and runtime inspection,
     * transitioning the admission gate to READY or LOCKED.
     */
    public boolean performStartupRecoveryAndRuntimeInspection() {
        try {
            admissionGate.resetToRecoveryRequired();

            // 1. Database recovery and reservation reconstruction
            int recoveredCount = reconstructActiveBuildReservations();
            if (recoveredCount < 0) {
                admissionGate.lock("Database query failed during startup recovery");
                return false;
            }

            // 2. Runtime inspection
            if (buildKitProperties != null && buildKitProperties.isEnabled()) {
                if (dockerService == null || !dockerService.isConnected()) {
                    String reason = "Docker daemon is disconnected or unavailable on startup; BuildKit runtime cannot be activated";
                    log.error(reason);
                    admissionGate.lock(reason);
                    return false;
                }

                if (buildKitRuntimeManager != null) {
                    com.platform.cicd.docker.buildkit.BuildKitRuntimeStatus status = buildKitRuntimeManager.getStatus();
                    if (status == null || !status.isAvailable() || !"RUNNING".equalsIgnoreCase(status.getState())) {
                        String reason = "BuildKit daemon is not running, unhealthy, or unverified on startup: "
                                + (status != null ? status.getMessage() : "null status");
                        log.error(reason);
                        admissionGate.lock(reason);
                        return false;
                    }

                    if (status.getWorkerEvidence() == null || !status.getWorkerEvidence().isFullyVerified()) {
                        String reason = "BuildKit worker availability could not be verified on startup";
                        log.error(reason);
                        admissionGate.lock(reason);
                        return false;
                    }

                    // Consolidated evaluation of all mandatory security controls:
                    // Provenance, Rootless Userns, Worker OCI, Kernel Capabilities, Network Egress,
                    // Evidence Freshness, and Contradictory Evidence detection.
                    java.util.List<String> blockers = status.getAdmissionBlockers();
                    if (!blockers.isEmpty()) {
                        String reason = "Build admission locked due to unverified mandatory security controls: " + String.join("; ", blockers);
                        log.error(reason);
                        admissionGate.lock(reason);
                        return false;
                    }
                }
            }

            // 3. All checks succeeded: Transition admission gate to READY
            String successMsg = String.format("Startup recovery and runtime inspection completed successfully (%d active/uncertain reservations reconstructed)",
                    recoveredCount);
            admissionGate.transitionToReady(successMsg);
            log.info("CI/CD Platform Backend is READY and listening for API requests on port 8081");
            return true;

        } catch (Exception e) {
            String errorMsg = "Startup recovery encountered unexpected error: " + e.getMessage();
            log.error(errorMsg, e);
            admissionGate.lock(errorMsg);
            return false;
        }
    }

    /**
     * Reconstructs concurrency reservations for active builds from the database.
     *
     * @return Number of in-flight/uncertain builds for which reservations were reconstructed, or -1 on DB failure
     */
    public int reconstructActiveBuildReservations() {
        if (buildRepository == null) {
            log.info("BuildRepository not available; skipping concurrency startup reconstruction");
            return 0;
        }

        try {
            List<Build> activeBuilds = buildRepository.findByStatusIn(IN_FLIGHT_STATUSES);
            if (activeBuilds.isEmpty()) {
                log.info("Concurrency startup audit: No in-flight builds found; full capacity ({} slots) available",
                        concurrencyLimiter.getMaxSlots());
                return 0;
            }

            int count = 0;
            for (Build build : activeBuilds) {
                String reason = "Startup recovery: Persisted build " + build.getId() + " in status " + build.getStatus();
                boolean newlyReserved = concurrencyLimiter.reconstructReservation(build.getId(), reason);
                if (newlyReserved) {
                    count++;
                }
            }

            log.info("Concurrency startup audit completed: Reconstructed {} active/uncertain reservations. Available permits: {}/{}",
                    count, concurrencyLimiter.getAvailablePermits(), concurrencyLimiter.getMaxSlots());
            return count;

        } catch (Exception e) {
            log.error("Failed to query active builds during concurrency startup audit; applying conservative lockout", e);
            concurrencyLimiter.reconstructReservation(Long.MAX_VALUE, "Conservative startup lockout: DB query failed");
            return -1;
        }
    }

    public BuildAdmissionGate getAdmissionGate() {
        return admissionGate;
    }
}
