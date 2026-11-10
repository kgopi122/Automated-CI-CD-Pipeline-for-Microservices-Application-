package com.platform.cicd.docker.resource;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * Enforces server-side concurrency quotas across isolated build workloads.
 *
 * <p><strong>Single-Instance Architectural Guarantee</strong>:
 * This limiter coordinates concurrent execution slots on the local host. The platform
 * operates in single-instance mode per Docker daemon. Multi-instance execution against
 * a single shared BuildKit daemon is explicitly unsupported and prohibited without
 * distributed orchestration or per-tenant daemon containers.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Enforces max concurrent build count through a fair semaphore.</li>
 *   <li>Tracks active build slot holders and slot acquisition timestamps.</li>
 *   <li>Rejects duplicate slot acquisitions for the same build ID.</li>
 *   <li>Safe, idempotent permit release preventing resource leaks on build failure or cancellation.</li>
 *   <li>Preserves and retains concurrency slots when worker process termination is unconfirmed.</li>
 * </ul>
 */
@Component
@Slf4j
public class BuildConcurrencyLimiter {

    private final int maxSlots;
    private final Semaphore semaphore;
    private final ConcurrentHashMap<Long, Instant> activeBuilds = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, String> unconfirmedBuilds = new ConcurrentHashMap<>();

    public BuildConcurrencyLimiter() {
        this(3); // Default 3 slots
    }

    public BuildConcurrencyLimiter(int maxSlots) {
        if (maxSlots <= 0 || maxSlots > 50) {
            throw new IllegalArgumentException("Max concurrency slots must be between 1 and 50. Provided: " + maxSlots);
        }
        this.maxSlots = maxSlots;
        this.semaphore = new Semaphore(maxSlots, true); // Fair FIFO queuing
    }

    /**
     * Acquires a concurrency execution slot for the given build.
     *
     * @param buildId Platform build ID
     * @param waitTimeout Maximum duration to await an available slot
     * @throws IllegalStateException if slot cannot be acquired within timeout or build already holds a slot
     */
    public void acquireSlot(Long buildId, Duration waitTimeout) {
        if (buildId == null || buildId <= 0) {
            throw new IllegalArgumentException("Build ID must be a positive non-null integer");
        }

        // Fast pre-check to reject duplicate build slot request before acquiring semaphore permit
        synchronized (this) {
            if (activeBuilds.containsKey(buildId) || unconfirmedBuilds.containsKey(buildId)) {
                throw new IllegalStateException("Build ID [" + buildId + "] already holds an active or unconfirmed build execution slot");
            }
        }

        long timeoutMs = waitTimeout != null ? Math.max(0, waitTimeout.toMillis()) : 0;
        boolean acquired;
        try {
            acquired = semaphore.tryAcquire(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while awaiting build execution slot for build ID " + buildId, e);
        }

        if (!acquired) {
            throw new IllegalStateException(
                    "Build concurrency quota exhausted. Maximum " + maxSlots
                            + " concurrent builds allowed. Slot unavailable for build ID " + buildId
            );
        }

        // Atomic post-acquire registration under lock: guarantee no duplicate entry and no permit leak
        synchronized (this) {
            if (activeBuilds.containsKey(buildId) || unconfirmedBuilds.containsKey(buildId)) {
                semaphore.release();
                throw new IllegalStateException("Build ID [" + buildId + "] already holds an active or unconfirmed build execution slot");
            }
            activeBuilds.put(buildId, Instant.now());
        }

        log.info("Acquired build execution slot for build ID {}. Active slots: {}/{}",
                buildId, activeBuilds.size(), maxSlots);
    }

    /**
     * Releases the concurrency slot held by the given build. Safe and idempotent.
     *
     * <p>Duplicate calls are harmless and will not release additional permits.
     */
    public synchronized boolean releaseSlot(Long buildId) {
        if (buildId == null) {
            return false;
        }
        Instant acquiredAt = activeBuilds.remove(buildId);
        if (acquiredAt != null) {
            semaphore.release();
            Duration held = Duration.between(acquiredAt, Instant.now());
            log.info("Released build execution slot for build ID {} (held for {}s). Active slots: {}/{}",
                    buildId, held.toSeconds(), activeBuilds.size(), maxSlots);
            return true;
        }
        return false;
    }

    /**
     * Retains a concurrency slot without releasing its semaphore permit when worker process
     * termination cannot be independently confirmed.
     *
     * <p>Prevents oversubscribing host hardware or admitting new builds while unconfirmed
     * worker processes may still be consuming CPU or memory.
     *
     * @param buildId build identifier
     * @param reason diagnostic explanation for retaining the slot
     */
    public synchronized void retainSlotUnconfirmed(Long buildId, String reason) {
        if (buildId == null) {
            return;
        }
        Instant active = activeBuilds.remove(buildId);
        if (active == null && !unconfirmedBuilds.containsKey(buildId)) {
            // Did not hold an active permit; try to acquire one to prevent over-allocation
            semaphore.tryAcquire();
        }
        unconfirmedBuilds.put(buildId, reason != null ? reason : "Worker termination unconfirmed");
        log.warn("Retained concurrency slot for unconfirmed build ID {}: {}. Active slots: {} (unconfirmed: {}), available: {}/{}",
                buildId, reason, activeBuilds.size(), unconfirmedBuilds.size(), semaphore.availablePermits(), maxSlots);
    }

    /**
     * Authoritatively releases a slot held either as active or unconfirmed.
     * Safe and idempotent: returns true if a slot was released/recovered, false otherwise.
     */
    public synchronized boolean releaseOrRecoverSlot(Long buildId, String recoveryProof) {
        if (buildId == null) {
            return false;
        }
        if (activeBuilds.containsKey(buildId)) {
            return releaseSlot(buildId);
        }
        if (unconfirmedBuilds.containsKey(buildId)) {
            return recoverUnconfirmedSlot(buildId, recoveryProof != null ? recoveryProof : "Authoritative recovery");
        }
        return false;
    }

    public boolean isBuildTracked(Long buildId) {
        return buildId != null && (activeBuilds.containsKey(buildId) || unconfirmedBuilds.containsKey(buildId));
    }

    /**
     * Reconstructs an active or unconfirmed reservation on platform startup from
     * persisted database records or runtime evidence.
     *
     * <p>Decrements available permits to preserve capacity for in-flight/recovering builds,
     * ensuring that the configured maxSlots limit cannot be exceeded by new builds arriving
     * after restart.
     *
     * @param buildId build identifier
     * @param reason diagnostic explanation
     * @return true if reservation was newly reconstructed; false if already tracked or buildId is invalid
     */
    public synchronized boolean reconstructReservation(Long buildId, String reason) {
        if (buildId == null || buildId <= 0) {
            return false;
        }
        if (activeBuilds.containsKey(buildId) || unconfirmedBuilds.containsKey(buildId)) {
            log.info("Build ID {} is already tracked in concurrency limiter; skipping duplicate reconstruction", buildId);
            return false;
        }

        boolean permitAcquired = semaphore.tryAcquire();
        unconfirmedBuilds.put(buildId, reason != null ? reason : "Reconstructed startup reservation");

        if (permitAcquired) {
            log.info("Reconstructed concurrency slot reservation on startup for build ID {}: {}. Available permits: {}/{}",
                    buildId, reason, semaphore.availablePermits(), maxSlots);
        } else {
            log.warn("Reconstructed reservation for build ID {} capped available permits at 0 (all {} permits held). Unconfirmed total: {}",
                    buildId, maxSlots, unconfirmedBuilds.size());
        }
        return true;
    }

    /**
     * Explicitly recovers an unconfirmed slot after independent verification that the
     * worker container or process has been completely stopped.
     */
    public synchronized boolean recoverUnconfirmedSlot(Long buildId, String recoveryProof) {
        if (buildId == null || !unconfirmedBuilds.containsKey(buildId)) {
            return false;
        }
        unconfirmedBuilds.remove(buildId);

        // Only release permit if remaining held builds (active + unconfirmed) is less than maxSlots
        int totalHeld = activeBuilds.size() + unconfirmedBuilds.size();
        int targetAvailable = Math.max(0, maxSlots - totalHeld);
        if (semaphore.availablePermits() < targetAvailable) {
            semaphore.release();
        }

        log.info("Recovered unconfirmed concurrency slot for build ID {} with proof: {}. Available: {}/{}",
                buildId, recoveryProof, semaphore.availablePermits(), maxSlots);
        return true;
    }

    public int getActiveCount() {
        return activeBuilds.size();
    }

    public boolean isBuildActive(Long buildId) {
        return buildId != null && activeBuilds.containsKey(buildId);
    }

    public int getUnconfirmedCount() {
        return unconfirmedBuilds.size();
    }

    public int getAvailablePermits() {
        return semaphore.availablePermits();
    }

    public int getMaxSlots() {
        return maxSlots;
    }

    public boolean isSlotAvailable() {
        return semaphore.availablePermits() > 0;
    }

    public Map<Long, Instant> getActiveBuilds() {
        return Collections.unmodifiableMap(activeBuilds);
    }

    public Map<Long, String> getUnconfirmedBuilds() {
        return Collections.unmodifiableMap(unconfirmedBuilds);
    }
}
