package com.platform.cicd.docker.buildkit;

/**
 * Verification state of the BuildKit container image provenance.
 *
 * <p>Enforces cryptographic image identity:
 * <ul>
 *   <li>{@link #VERIFIED}: Verified against the official upstream registry digest and local repository digest.</li>
 *   <li>{@link #UNVERIFIED}: Provenance cannot be determined (e.g. Docker daemon is unreachable or image not inspected).</li>
 *   <li>{@link #MISMATCH}: Image digest does not match the official approved digest.</li>
 * </ul>
 */
public enum BuildKitImageProvenance {
    /**
     * Image digest matches the official upstream registry digest and local image repository digest.
     */
    VERIFIED,

    /**
     * Image provenance cannot be verified (e.g. daemon offline, image missing, or verification failed).
     */
    UNVERIFIED,

    /**
     * Pinned image digest does not match the official approved digest or local repository digest.
     */
    MISMATCH
}

