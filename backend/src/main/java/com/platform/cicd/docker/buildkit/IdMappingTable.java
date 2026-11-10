package com.platform.cicd.docker.buildkit;

import lombok.Getter;
import lombok.ToString;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Parses and validates Linux user and group ID mappings (/proc/<pid>/uid_map and /proc/<pid>/gid_map).
 *
 * <p>Format per line in Linux:
 * <pre>
 * ID-inside-ns   ID-outside-ns   length
 * </pre>
 *
 * <p>Security Rules:
 * <ul>
 *   <li>All mapping ranges must be parsed and verified.</li>
 *   <li>No range may map inside UID 0 to host UID 0 (host root).</li>
 *   <li>Inside UID 0 must translate to an unprivileged outside UID (UID >= 1000).</li>
 *   <li>Rejects empty, non-numeric, negative, or malformed entries.</li>
 * </ul>
 */
@Getter
@ToString
public class IdMappingTable {

    @Getter
    @ToString
    public static class Range {
        private final long insideStart;
        private final long outsideStart;
        private final long length;

        public Range(long insideStart, long outsideStart, long length) {
            if (insideStart < 0 || outsideStart < 0 || length <= 0) {
                throw new IllegalArgumentException(
                        String.format("Invalid ID mapping range: [%d, %d, %d]", insideStart, outsideStart, length));
            }
            this.insideStart = insideStart;
            this.outsideStart = outsideStart;
            this.length = length;
        }

        public boolean containsInside(long id) {
            return id >= insideStart && id < (insideStart + length);
        }

        public boolean containsOutside(long id) {
            return id >= outsideStart && id < (outsideStart + length);
        }

        public long translateToOutside(long insideId) {
            if (!containsInside(insideId)) {
                throw new IllegalArgumentException("ID " + insideId + " not in range [" + insideStart + ", " + (insideStart + length) + ")");
            }
            return outsideStart + (insideId - insideStart);
        }
    }

    private final List<Range> ranges;
    private final boolean unprivilegedRootless;
    private final boolean mapsToHostRoot;
    private final Long rootMappedTo;
    private final List<String> failureReasons;

    private IdMappingTable(List<Range> ranges, List<String> failureReasons) {
        this.ranges = Collections.unmodifiableList(ranges);
        this.failureReasons = Collections.unmodifiableList(failureReasons);

        Long translatedRoot = null;
        boolean hostRoot = false;

        for (Range r : ranges) {
            if (r.containsInside(0)) {
                translatedRoot = r.translateToOutside(0);
                if (translatedRoot == 0) {
                    hostRoot = true;
                }
            }
            if (r.containsOutside(0) && r.containsInside(0)) {
                hostRoot = true;
            }
        }

        this.rootMappedTo = translatedRoot;
        this.mapsToHostRoot = hostRoot;
        this.unprivilegedRootless = failureReasons.isEmpty()
                && !hostRoot
                && translatedRoot != null
                && translatedRoot >= 1000;
    }

    /**
     * Parses raw /proc/<pid>/uid_map or gid_map content.
     */
    public static IdMappingTable parse(String content) {
        List<Range> ranges = new ArrayList<>();
        List<String> failures = new ArrayList<>();

        if (content == null || content.isBlank()) {
            return new IdMappingTable(Collections.emptyList(), List.of("ID mapping content is empty or null"));
        }

        String[] lines = content.split("\n");
        for (String rawLine : lines) {
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }

            String[] tokens = line.split("\\s+");
            if (tokens.length != 3) {
                failures.add("Malformed mapping line (expected 3 tokens): '" + line + "'");
                continue;
            }

            try {
                long inside = Long.parseLong(tokens[0]);
                long outside = Long.parseLong(tokens[1]);
                long length = Long.parseLong(tokens[2]);

                if (inside < 0 || outside < 0 || length <= 0) {
                    failures.add("Negative ID or invalid range length in mapping line: '" + line + "'");
                    continue;
                }

                ranges.add(new Range(inside, outside, length));
            } catch (NumberFormatException e) {
                failures.add("Non-numeric ID in mapping line: '" + line + "'");
            }
        }

        if (ranges.isEmpty() && failures.isEmpty()) {
            failures.add("No valid ID mapping ranges found in mapping content");
        }

        return new IdMappingTable(ranges, failures);
    }
}

