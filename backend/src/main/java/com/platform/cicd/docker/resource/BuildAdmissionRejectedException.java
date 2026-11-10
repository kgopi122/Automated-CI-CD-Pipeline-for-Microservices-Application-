package com.platform.cicd.docker.resource;

import lombok.Getter;

/**
 * Dedicated exception thrown when a build execution or trigger is rejected
 * because the {@link BuildAdmissionGate} is not in {@link BuildAdmissionState#READY}.
 *
 * <p>Extends {@link IllegalStateException} to maintain backward compatibility with
 * all callers and tests expecting an IllegalStateException.
 */
@Getter
public class BuildAdmissionRejectedException extends IllegalStateException {

    private final Object contextIdentifier;
    private final BuildAdmissionState state;
    private final String lockReason;

    public BuildAdmissionRejectedException(Object contextIdentifier, BuildAdmissionState state, String lockReason, String message) {
        super(message);
        this.contextIdentifier = contextIdentifier;
        this.state = state;
        this.lockReason = lockReason;
    }

    public BuildAdmissionRejectedException(Object contextIdentifier, BuildAdmissionState state, String lockReason) {
        this(contextIdentifier, state, lockReason, String.format(
                "Build admission rejected for [%s]: Gate is in state %s (%s). New build triggers are prohibited until startup recovery completes successfully.",
                contextIdentifier != null ? contextIdentifier : "unknown",
                state,
                lockReason != null ? lockReason : "Unknown reason"));
    }
}

