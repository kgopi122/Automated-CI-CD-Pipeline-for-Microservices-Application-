package com.platform.cicd.jenkins;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.ToString;

/**
 * Encapsulates a progressive console log response from Jenkins.
 *
 * <p>Contains the raw response bytes, Jenkins byte offsets, and execution state.
 */
@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@ToString(exclude = {"rawBytes"})
public class JenkinsProgressiveLog {

    private byte[] rawBytes;
    private long startOffset;
    private long nextByteOffset;
    private boolean hasMoreData;
    private int bytesRead;

    public byte[] getRawBytes() {
        return rawBytes != null ? rawBytes : new byte[0];
    }
}

