package com.platform.cicd.docker.buildkit;

import lombok.Builder;
import lombok.Getter;
import lombok.ToString;

import java.util.Collections;
import java.util.List;

/**
 * Detailed cryptographic provenance report for the BuildKit image,
 * clearly distinguishing multi-architecture registry index digests from platform-specific manifest digests.
 */
@Getter
@Builder
@ToString
public class BuildKitImageProvenanceReport {

    private final BuildKitImageProvenance status;
    private final String imageReference;
    private final String registryIndexDigest;
    private final String selectedPlatform;
    private final String platformManifestDigest;
    private final String expectedConfigDigest;
    private final String runtimeImageId;
    private final String localImageConfigId;
    private final String containerImageReference;
    private final String containerImageId;
    private final List<String> localRepoDigests;
    private final boolean indexDigestVerified;
    private final boolean platformDigestVerified;
    private final String details;

    public boolean isFullyVerified() {
        return status == BuildKitImageProvenance.VERIFIED
                && (indexDigestVerified || platformDigestVerified)
                && runtimeImageId != null;
    }

    public BuildKitImageProvenanceReport withContainerInfo(String containerImageReference, String containerImageId) {
        return BuildKitImageProvenanceReport.builder()
                .status(this.status)
                .imageReference(this.imageReference)
                .registryIndexDigest(this.registryIndexDigest)
                .selectedPlatform(this.selectedPlatform)
                .platformManifestDigest(this.platformManifestDigest)
                .expectedConfigDigest(this.expectedConfigDigest)
                .runtimeImageId(this.runtimeImageId)
                .localImageConfigId(this.localImageConfigId != null ? this.localImageConfigId : this.runtimeImageId)
                .containerImageReference(containerImageReference)
                .containerImageId(containerImageId)
                .localRepoDigests(this.localRepoDigests)
                .indexDigestVerified(this.indexDigestVerified)
                .platformDigestVerified(this.platformDigestVerified)
                .details(this.details)
                .build();
    }

    public BuildKitImageProvenanceReport withContainerImageId(String containerImageId) {
        return withContainerInfo(this.containerImageReference, containerImageId);
    }

    public static BuildKitImageProvenanceReport unverified(String imageRef, String reason) {
        return BuildKitImageProvenanceReport.builder()
                .status(BuildKitImageProvenance.UNVERIFIED)
                .imageReference(imageRef)
                .localRepoDigests(Collections.emptyList())
                .indexDigestVerified(false)
                .platformDigestVerified(false)
                .details(reason)
                .build();
    }

    public static BuildKitImageProvenanceReport mismatch(
            String imageRef,
            String expectedIndexDigest,
            String platform,
            String expectedPlatformDigest,
            String expectedConfigDigest,
            String runtimeImageId,
            List<String> localRepoDigests,
            String reason) {
        return BuildKitImageProvenanceReport.builder()
                .status(BuildKitImageProvenance.MISMATCH)
                .imageReference(imageRef)
                .registryIndexDigest(expectedIndexDigest)
                .selectedPlatform(platform)
                .platformManifestDigest(expectedPlatformDigest)
                .expectedConfigDigest(expectedConfigDigest)
                .runtimeImageId(runtimeImageId)
                .localImageConfigId(runtimeImageId)
                .containerImageId(null)
                .localRepoDigests(localRepoDigests != null ? localRepoDigests : Collections.emptyList())
                .indexDigestVerified(false)
                .platformDigestVerified(false)
                .details(reason)
                .build();
    }

    public static BuildKitImageProvenanceReport mismatch(
            String imageRef,
            String expectedIndexDigest,
            String platform,
            String expectedPlatformDigest,
            String runtimeImageId,
            List<String> localRepoDigests,
            String reason) {
        return mismatch(imageRef, expectedIndexDigest, platform, expectedPlatformDigest, null, runtimeImageId, localRepoDigests, reason);
    }

    public static BuildKitImageProvenanceReport verified(
            String imageRef,
            String registryIndexDigest,
            String platform,
            String platformManifestDigest,
            String expectedConfigDigest,
            String runtimeImageId,
            List<String> localRepoDigests,
            boolean indexDigestVerified,
            boolean platformDigestVerified,
            String details) {
        return BuildKitImageProvenanceReport.builder()
                .status(BuildKitImageProvenance.VERIFIED)
                .imageReference(imageRef)
                .registryIndexDigest(registryIndexDigest)
                .selectedPlatform(platform)
                .platformManifestDigest(platformManifestDigest)
                .expectedConfigDigest(expectedConfigDigest)
                .runtimeImageId(runtimeImageId)
                .localImageConfigId(runtimeImageId)
                .containerImageId(null)
                .localRepoDigests(localRepoDigests != null ? localRepoDigests : Collections.emptyList())
                .indexDigestVerified(indexDigestVerified)
                .platformDigestVerified(platformDigestVerified)
                .details(details)
                .build();
    }

    public static BuildKitImageProvenanceReport verified(
            String imageRef,
            String registryIndexDigest,
            String platform,
            String platformManifestDigest,
            String runtimeImageId,
            List<String> localRepoDigests,
            boolean indexDigestVerified,
            boolean platformDigestVerified,
            String details) {
        return verified(imageRef, registryIndexDigest, platform, platformManifestDigest, null, runtimeImageId, localRepoDigests, indexDigestVerified, platformDigestVerified, details);
    }
}

