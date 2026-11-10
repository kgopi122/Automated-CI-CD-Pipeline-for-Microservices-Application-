package com.platform.cicd.docker.buildkit;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class IdMappingTableTest {

    @Test
    @DisplayName("Should successfully parse single line unprivileged UID map (0 1000 1)")
    void shouldParseSingleLineUnprivilegedMapping() {
        String map = "         0       1000          1\n";
        IdMappingTable table = IdMappingTable.parse(map);

        assertThat(table.getFailureReasons()).isEmpty();
        assertThat(table.getRanges()).hasSize(1);
        assertThat(table.isUnprivilegedRootless()).isTrue();
        assertThat(table.isMapsToHostRoot()).isFalse();
        assertThat(table.getRootMappedTo()).isEqualTo(1000L);
    }

    @Test
    @DisplayName("Should parse multi-range Linux subuid allocation correctly")
    void shouldParseMultiRangeSubuidMapping() {
        // Standard RootlessKit subuid allocation:
        // Inside root (0) -> Outside UID 1000 (length 1)
        // Inside 1..65536 -> Outside subuid 100000..165535 (length 65536)
        String multiRange = """
                0       1000          1
                1     100000      65536
                """;

        IdMappingTable table = IdMappingTable.parse(multiRange);

        assertThat(table.getFailureReasons()).isEmpty();
        assertThat(table.getRanges()).hasSize(2);
        assertThat(table.isUnprivilegedRootless()).isTrue();
        assertThat(table.isMapsToHostRoot()).isFalse();
        assertThat(table.getRootMappedTo()).isEqualTo(1000L);

        // Verify translation across ranges
        IdMappingTable.Range rootRange = table.getRanges().get(0);
        assertThat(rootRange.translateToOutside(0)).isEqualTo(1000L);

        IdMappingTable.Range subuidRange = table.getRanges().get(1);
        assertThat(subuidRange.translateToOutside(1)).isEqualTo(100000L);
        assertThat(subuidRange.translateToOutside(500)).isEqualTo(100499L);
        assertThat(subuidRange.translateToOutside(65536)).isEqualTo(165535L);
    }

    @Test
    @DisplayName("Should detect host root mapping and reject unprivilegedRootless")
    void shouldDetectHostRootMapping() {
        String hostRootMap = "         0          0 4294967295\n";
        IdMappingTable table = IdMappingTable.parse(hostRootMap);

        assertThat(table.getFailureReasons()).isEmpty();
        assertThat(table.isMapsToHostRoot()).isTrue();
        assertThat(table.isUnprivilegedRootless()).isFalse();
        assertThat(table.getRootMappedTo()).isEqualTo(0L);
    }

    @Test
    @DisplayName("Should reject mapping where inside root is missing")
    void shouldRejectWhenInsideRootMissing() {
        String noRootMap = "         1       1000       1000\n";
        IdMappingTable table = IdMappingTable.parse(noRootMap);

        assertThat(table.getRootMappedTo()).isNull();
        assertThat(table.isUnprivilegedRootless()).isFalse();
        assertThat(table.isMapsToHostRoot()).isFalse();
    }

    @Test
    @DisplayName("Should handle malformed lines, negative values, and zero length")
    void shouldHandleMalformedLines() {
        String malformed = """
                0 1000
                0 1000 abc
                -1 1000 1
                0 1000 0
                """;

        IdMappingTable table = IdMappingTable.parse(malformed);

        assertThat(table.getFailureReasons()).isNotEmpty();
        assertThat(table.isUnprivilegedRootless()).isFalse();
        assertThat(table.getFailureReasons()).anyMatch(r -> r.contains("expected 3 tokens"));
        assertThat(table.getFailureReasons()).anyMatch(r -> r.contains("Non-numeric ID"));
        assertThat(table.getFailureReasons()).anyMatch(r -> r.contains("Negative ID or invalid range length"));
    }

    @Test
    @DisplayName("Should handle null, blank, or comment-only content")
    void shouldHandleBlankContent() {
        IdMappingTable nullTable = IdMappingTable.parse(null);
        assertThat(nullTable.isUnprivilegedRootless()).isFalse();
        assertThat(nullTable.getFailureReasons()).anyMatch(r -> r.contains("empty or null"));

        IdMappingTable emptyTable = IdMappingTable.parse("   \n\t  ");
        assertThat(emptyTable.isUnprivilegedRootless()).isFalse();
        assertThat(emptyTable.getFailureReasons()).anyMatch(r -> r.contains("empty or null"));

        IdMappingTable commentTable = IdMappingTable.parse("# this is a comment\n# another comment");
        assertThat(commentTable.isUnprivilegedRootless()).isFalse();
        assertThat(commentTable.getFailureReasons()).anyMatch(r -> r.contains("No valid ID mapping ranges found"));
    }

    @Test
    @DisplayName("Range translateToOutside should throw for IDs outside range")
    void rangeTranslateShouldThrowForOutOfBounds() {
        IdMappingTable.Range range = new IdMappingTable.Range(0, 1000, 1);
        assertThat(range.translateToOutside(0)).isEqualTo(1000);
        assertThatThrownBy(() -> range.translateToOutside(1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}

