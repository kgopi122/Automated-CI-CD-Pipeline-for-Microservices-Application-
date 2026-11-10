package com.platform.cicd.build.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.util.Collections;
import java.util.List;

/**
 * Paginated wrapper for build listings.
 */
@Getter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class PagedBuildResponse {

    @Builder.Default
    private List<BuildResponse> content = Collections.emptyList();
    private int page;
    private int size;
    private long totalElements;
    private int totalPages;
    private boolean last;
}

