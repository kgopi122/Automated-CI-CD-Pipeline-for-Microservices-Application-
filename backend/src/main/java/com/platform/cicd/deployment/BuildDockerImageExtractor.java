package com.platform.cicd.deployment;

import com.platform.cicd.build.Build;
import com.platform.cicd.pipeline.Pipeline;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Extracts actual Docker image references (`repo/name:tag`) produced by a Jenkins build
 * from build logs, Jenkinsfile `docker build -t ...` steps, and build metadata,
 * rather than blindly assuming `repo:latest`.
 */
public final class BuildDockerImageExtractor {

    private static final Pattern DOCKER_BUILD_TAG_PATTERN =
            Pattern.compile("docker\\s+build\\b[^\\n\\r'\"]*?(?:-t|--tag)\\s+([a-zA-Z0-9][a-zA-Z0-9._/:-]{1,254})");
    private static final Pattern BUILDKIT_NAMING_PATTERN =
            Pattern.compile("naming\\s+to\\s+(?:docker\\.io/library/|docker\\.io/)?([a-zA-Z0-9][a-zA-Z0-9._/:-]{1,254})");
    private static final Pattern SUCCESSFULLY_TAGGED_PATTERN =
            Pattern.compile("Successfully\\s+tagged\\s+([a-zA-Z0-9][a-zA-Z0-9._/:-]{1,254})");

    private BuildDockerImageExtractor() {
    }

    public static List<String> extractCandidateImageRefs(Build build, String buildLogText) {
        Set<String> candidates = new LinkedHashSet<>();

        if (build != null && build.getImageTag() != null && !build.getImageTag().isBlank()) {
            for (String part : build.getImageTag().split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    candidates.add(trimmed);
                }
            }
        }

        if (buildLogText != null && !buildLogText.isBlank()) {
            extractFromPattern(DOCKER_BUILD_TAG_PATTERN, buildLogText, candidates);
            extractFromPattern(SUCCESSFULLY_TAGGED_PATTERN, buildLogText, candidates);
            extractFromPattern(BUILDKIT_NAMING_PATTERN, buildLogText, candidates);
        }

        Pipeline pipeline = build != null ? build.getPipeline() : null;
        if (pipeline != null && pipeline.getJenkinsfileContent() != null && !pipeline.getJenkinsfileContent().isBlank()) {
            extractFromPattern(DOCKER_BUILD_TAG_PATTERN, pipeline.getJenkinsfileContent(), candidates);
        }

        if (candidates.isEmpty() && pipeline != null
                && pipeline.getDockerImageName() != null && !pipeline.getDockerImageName().isBlank()) {
            String tag = (pipeline.getDockerImageTag() != null && !pipeline.getDockerImageTag().isBlank())
                    ? pipeline.getDockerImageTag().trim()
                    : "latest";
            candidates.add(pipeline.getDockerImageName().trim() + ":" + tag);
        }

        return new ArrayList<>(candidates);
    }

    private static void extractFromPattern(Pattern pattern, String text, Set<String> target) {
        Matcher m = pattern.matcher(text);
        while (m.find()) {
            String ref = m.group(1);
            if (ref != null) {
                String cleaned = ref.trim().replaceAll("['\"]+$", "");
                if (!cleaned.isEmpty() && !cleaned.startsWith("$")) {
                    target.add(cleaned);
                }
            }
        }
    }
}
