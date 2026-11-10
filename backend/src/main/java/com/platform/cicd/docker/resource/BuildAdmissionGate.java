package com.platform.cicd.docker.resource;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Gatekeeper controlling build admission across the platform.
 *
 * <p>Enforces the rule: No new build trigger requests may be accepted while
 * in RECOVERY_REQUIRED or LOCKED states.
 */
@Component
@Slf4j
public class BuildAdmissionGate {

    private final AtomicReference<BuildAdmissionState> state = new AtomicReference<>(BuildAdmissionState.RECOVERY_REQUIRED);
    private final AtomicReference<String> lockReason = new AtomicReference<>("Platform startup in progress: Recovery required");

    /**
     * Checks whether new builds can be admitted.
     *
     * @param contextIdentifier Diagnostic context (e.g. pipeline ID or build request info)
     * @throws BuildAdmissionRejectedException if the admission gate is not READY
     */
    public void checkAdmission(Object contextIdentifier) {
        BuildAdmissionState currentState = state.get();
        if (currentState != BuildAdmissionState.READY) {
            String currentReason = lockReason.get();
            String msg = String.format("Build admission rejected for [%s]: Gate is in state %s (%s). New build triggers are prohibited until startup recovery completes successfully.",
                    contextIdentifier != null ? contextIdentifier : "unknown",
                    currentState,
                    currentReason);
            log.warn(msg);
            throw new BuildAdmissionRejectedException(contextIdentifier, currentState, currentReason, msg);
        }
    }

    public boolean isAdmittingBuilds() {
        return state.get() == BuildAdmissionState.READY;
    }

    public BuildAdmissionState getState() {
        return state.get();
    }

    public String getLockReason() {
        return lockReason.get();
    }

    public void transitionToReady(String reason) {
        state.set(BuildAdmissionState.READY);
        lockReason.set(reason != null ? reason : "Ready to admit builds");
        log.info("Build admission gate transitioned to READY: {}", reason);
    }

    public void lock(String reason) {
        state.set(BuildAdmissionState.LOCKED);
        lockReason.set(reason != null ? reason : "Admission locked due to failure");
        log.error("Build admission gate transitioned to LOCKED: {}", reason);
    }

    public void resetToRecoveryRequired() {
        state.set(BuildAdmissionState.RECOVERY_REQUIRED);
        lockReason.set("Platform recovery required");
        log.info("Build admission gate reset to RECOVERY_REQUIRED");
    }
}

