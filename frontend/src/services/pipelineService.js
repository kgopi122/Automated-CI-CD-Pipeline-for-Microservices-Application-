import { githubService } from './githubService.js';
import { buildService } from './buildService.js';

/**
 * Pipeline status constants matching backend PipelineStatus enum.
 * Source: Pipeline.java / PipelineStatus.java
 */
export const PIPELINE_STATUSES = {
  IDLE: 'IDLE',
  RUNNING: 'RUNNING',
  SUCCESS: 'SUCCESS',
  FAILED: 'FAILED',
};

/**
 * Pipeline trigger type constants matching backend PipelineTriggerType enum.
 * Source: PipelineTriggerType.java
 */
export const PIPELINE_TRIGGER_TYPES = {
  MANUAL: 'MANUAL',
  PUSH: 'PUSH',
  PULL_REQUEST: 'PULL_REQUEST',
};

/**
 * Discovery source classifications.
 */
export const DISCOVERY_SOURCES = {
  HISTORICAL_BUILDS: 'HISTORICAL_BUILDS',
  UNVERIFIED_REPOSITORY: 'UNVERIFIED_REPOSITORY',
};

/**
 * Pipeline discovery status classifications.
 */
export const DISCOVERY_STATUSES = {
  VERIFIED_HISTORICAL: 'VERIFIED_HISTORICAL',
  AMBIGUOUS_MULTIPLE_PIPELINES: 'AMBIGUOUS_MULTIPLE_PIPELINES',
  INCOMPLETE_DISCOVERY: 'INCOMPLETE_DISCOVERY',
  UNVERIFIED_NO_BUILDS: 'UNVERIFIED_NO_BUILDS',
};

/**
 * Safety Configuration for Historical Build Pagination
 */
export const PAGINATION_CONFIG = {
  PAGE_SIZE: 100,      // Max supported by backend clampedSize
  MAX_PAGES_LIMIT: 20, // Max pages to inspect (up to 2,000 build executions)
};

/**
 * Robustly retrieves all historical build pages from the backend with safety guards:
 * - Respects backend max page size of 100.
 * - Enforces pagination loop detection via visited page numbers and seen build IDs.
 * - Protects against malformed pagination metadata.
 * - Bounds maximum request pages via MAX_PAGES_LIMIT.
 * - Fails safely: if any page fails, marks discovery as incomplete.
 *
 * @param {Object} [buildSvc=buildService]
 * @param {number} [maxPages=PAGINATION_CONFIG.MAX_PAGES_LIMIT]
 * @param {number} [pageSize=PAGINATION_CONFIG.PAGE_SIZE]
 * @returns {Promise<Object>}
 */
export async function fetchAllHistoricalBuilds(
  buildSvc = buildService,
  maxPages = PAGINATION_CONFIG.MAX_PAGES_LIMIT,
  pageSize = PAGINATION_CONFIG.PAGE_SIZE
) {
  const allBuilds = [];
  const seenPageNumbers = new Set();
  const seenBuildIds = new Set();
  let currentPage = 0;
  let isComplete = false;
  let totalDiscovered = 0;
  let totalPagesReported = 1;
  let reasonIncomplete = null;
  let errorMessage = null;

  while (currentPage < maxPages) {
    // 1. Pagination loop protection: page number repeating
    if (seenPageNumbers.has(currentPage)) {
      reasonIncomplete = 'PAGINATION_LOOP';
      errorMessage = `Pagination loop detected on page index ${currentPage}.`;
      break;
    }
    seenPageNumbers.add(currentPage);

    let pageResponse;
    try {
      pageResponse = await buildSvc.listBuilds({ page: currentPage, size: pageSize });
    } catch (err) {
      // If any page fails, do not silently treat the partial result as complete
      reasonIncomplete = 'PAGE_FAILURE';
      errorMessage = err?.message || `Failed to retrieve build history page ${currentPage}.`;
      break;
    }

    // 2. Malformed response check
    if (!pageResponse || typeof pageResponse !== 'object') {
      reasonIncomplete = 'MALFORMED_METADATA';
      errorMessage = 'Malformed page response: expected JSON object.';
      break;
    }

    const content = pageResponse.content;
    if (!Array.isArray(content)) {
      reasonIncomplete = 'MALFORMED_METADATA';
      errorMessage = 'Malformed page response: content field is not an array.';
      break;
    }

    // If page is empty, terminal condition reached
    if (content.length === 0) {
      isComplete = true;
      break;
    }

    // 3. Loop check via build IDs: if every build ID in this non-empty page was already seen, backend is repeating
    let newBuildCount = 0;
    for (const b of content) {
      if (b && b.id != null) {
        if (!seenBuildIds.has(b.id)) {
          seenBuildIds.add(b.id);
          newBuildCount++;
        }
      } else {
        newBuildCount++;
      }
      allBuilds.push(b);
    }

    if (newBuildCount === 0 && content.length > 0) {
      reasonIncomplete = 'PAGINATION_LOOP';
      errorMessage = 'Pagination loop detected: identical build IDs repeated across pages.';
      break;
    }

    // Record reported total metadata
    if (typeof pageResponse.totalElements === 'number' && !isNaN(pageResponse.totalElements)) {
      totalDiscovered = pageResponse.totalElements;
    } else {
      totalDiscovered = allBuilds.length;
    }

    if (typeof pageResponse.totalPages === 'number' && !isNaN(pageResponse.totalPages) && pageResponse.totalPages > 0) {
      totalPagesReported = pageResponse.totalPages;
    }

    // Check terminal condition
    let isLast = false;
    if (typeof pageResponse.last === 'boolean') {
      isLast = pageResponse.last;
    } else if (typeof pageResponse.totalPages === 'number' && pageResponse.totalPages > 0) {
      isLast = currentPage >= pageResponse.totalPages - 1;
    } else {
      isLast = content.length < pageSize;
    }

    if (isLast) {
      isComplete = true;
      break;
    }

    currentPage++;
  }

  // 4. Max pages limit reached without completing
  if (!isComplete && reasonIncomplete == null && currentPage >= maxPages) {
    reasonIncomplete = 'MAX_PAGES_REACHED';
    errorMessage = `Build history exceeded safety limit of ${maxPages} pages (${maxPages * pageSize} builds). Discovery is incomplete.`;
  }

  return {
    builds: allBuilds,
    isComplete: isComplete && reasonIncomplete == null,
    totalDiscovered: totalDiscovered || allBuilds.length,
    evaluatedPagesCount: seenPageNumbers.size,
    totalPagesReported,
    error: errorMessage,
    reasonIncomplete,
  };
}

/**
 * Pipeline service — wraps real backend endpoints and implements complete historical discovery audit rules.
 */
export const pipelineService = {
  /**
   * Returns repository-derived pipeline configurations for the authenticated tenant.
   *
   * Iterates through ALL available historical build pages with safety loop and limit guards.
   * Identifies multi-pipeline repositories across pages, detects incomplete discovery,
   * and prevents false claims of unambiguous pipeline identity.
   *
   * @param {Object} [options]
   * @param {Object} [options.buildServiceOverride]
   * @param {Object} [options.githubServiceOverride]
   * @param {number} [options.maxPages]
   * @param {number} [options.pageSize]
   * @returns {Promise<Array<Object>>}
   */
  async listPipelines(options = {}) {
    const buildSvc = options.buildServiceOverride || buildService;
    const githubSvc = options.githubServiceOverride || githubService;
    const maxPages = options.maxPages || PAGINATION_CONFIG.MAX_PAGES_LIMIT;
    const pageSize = options.pageSize || PAGINATION_CONFIG.PAGE_SIZE;

    const [linkedRepos, paginationResult] = await Promise.all([
      githubSvc.getLinkedRepositories(),
      fetchAllHistoricalBuilds(buildSvc, maxPages, pageSize),
    ]);

    const isDiscoveryIncomplete = !paginationResult.isComplete;
    const totalDiscoveredBuilds = paginationResult.totalDiscovered;

    // 1. Group build records by actual Pipeline.id across ALL retrieved pages
    const pipelineMap = new Map();
    const repoPipelinesMap = new Map(); // repositoryId -> Set<pipelineId>

    for (const build of paginationResult.builds) {
      if (build && build.pipelineId != null) {
        const pId = Number(build.pipelineId);
        const rId = build.repositoryId != null ? Number(build.repositoryId) : null;

        if (!pipelineMap.has(pId)) {
          pipelineMap.set(pId, {
            pipelineId: pId,
            pipelineName: build.pipelineName || `Pipeline #${pId}`,
            repositoryId: rId,
            repositoryName: build.repositoryName || null,
            buildCount: 1,
          });
        } else {
          const existing = pipelineMap.get(pId);
          existing.buildCount += 1;
          if (existing.repositoryId == null && rId != null) {
            existing.repositoryId = rId;
          }
        }

        if (rId != null) {
          if (!repoPipelinesMap.has(rId)) {
            repoPipelinesMap.set(rId, new Set());
          }
          repoPipelinesMap.get(rId).add(pId);
        }
      }
    }

    const descriptors = [];
    const processedPipelineIds = new Set();
    const linkedRepoMap = new Map((linkedRepos || []).map((r) => [r.id, r]));

    // 2. Process linked repositories
    for (const repo of (linkedRepos || [])) {
      const associatedPipelineIds = Array.from(repoPipelinesMap.get(repo.id) || []);

      if (associatedPipelineIds.length === 0) {
        // No historical builds found for this repository across examined pages
        descriptors.push({
          id: `repo-${repo.id}`,
          pipelineId: null,
          repositoryId: repo.id,
          repositoryName: repo.fullName || `${repo.ownerName}/${repo.repoName}`,
          name: `${repo.repoName || 'repo'}-pipeline`,
          defaultBranch: repo.defaultBranch || 'main',
          triggerType: PIPELINE_TRIGGER_TYPES.MANUAL,
          status: PIPELINE_STATUSES.IDLE,
          isActive: repo.isActive !== false,
          createdAt: repo.createdAt,
          updatedAt: repo.updatedAt,
          _isDerived: true,
          hasVerifiedPipeline: false,
          isAmbiguous: false,
          canTrigger: false,
          discoverySource: DISCOVERY_SOURCES.UNVERIFIED_REPOSITORY,
          discoveryStatus: isDiscoveryIncomplete
            ? DISCOVERY_STATUSES.INCOMPLETE_DISCOVERY
            : DISCOVERY_STATUSES.UNVERIFIED_NO_BUILDS,
          statusExplanation: isDiscoveryIncomplete
            ? `Build history discovery is incomplete (${paginationResult.reasonIncomplete || 'unretrieved pages'}). No verified pipeline was discovered in evaluated pages.`
            : `No historical builds found for this repository across all ${paginationResult.evaluatedPagesCount} examined page(s). Cannot determine backend Pipeline entity without historical records.`,
          totalBuildsCount: 0,
          isDiscoveryIncomplete,
        });
      } else {
        // One or more pipelines discovered for this repository
        const hasMultiplePipelinesForRepo = associatedPipelineIds.length > 1;

        for (const pId of associatedPipelineIds) {
          processedPipelineIds.add(pId);
          const pInfo = pipelineMap.get(pId);

          // If discovery was incomplete, we cannot confirm unambiguous identity across pages
          const isAmbiguous = hasMultiplePipelinesForRepo || isDiscoveryIncomplete;
          // Triggering is enabled ONLY when discovery is complete AND identity is unambiguous
          const canTrigger = !isDiscoveryIncomplete && !hasMultiplePipelinesForRepo;

          let discoveryStatus;
          let statusExplanation;

          if (isDiscoveryIncomplete) {
            discoveryStatus = DISCOVERY_STATUSES.INCOMPLETE_DISCOVERY;
            statusExplanation = `Build triggering disabled: build history discovery is incomplete (${paginationResult.reasonIncomplete || 'unretrieved pages'}). Full pipeline inventory cannot be confirmed.`;
          } else if (hasMultiplePipelinesForRepo) {
            discoveryStatus = DISCOVERY_STATUSES.AMBIGUOUS_MULTIPLE_PIPELINES;
            statusExplanation = `Repository has multiple pipelines discovered in build history (IDs: ${associatedPipelineIds.join(', ')}). Triggering is disabled due to ambiguous pipeline configuration.`;
          } else {
            discoveryStatus = DISCOVERY_STATUSES.VERIFIED_HISTORICAL;
            statusExplanation = `Verified unambiguous pipeline #${pId} confirmed across all ${paginationResult.evaluatedPagesCount} historical build page(s).`;
          }

          descriptors.push({
            id: `pipeline-${pId}`,
            pipelineId: pId,
            repositoryId: repo.id,
            repositoryName: repo.fullName || `${repo.ownerName}/${repo.repoName}`,
            name: pInfo.pipelineName || `${repo.repoName}-pipeline`,
            defaultBranch: repo.defaultBranch || 'main',
            triggerType: PIPELINE_TRIGGER_TYPES.MANUAL,
            status: PIPELINE_STATUSES.IDLE,
            isActive: repo.isActive !== false,
            createdAt: repo.createdAt,
            updatedAt: repo.updatedAt,
            _isDerived: true,
            hasVerifiedPipeline: true,
            isAmbiguous,
            canTrigger,
            discoverySource: DISCOVERY_SOURCES.HISTORICAL_BUILDS,
            discoveryStatus,
            statusExplanation,
            totalBuildsCount: pInfo.buildCount,
            isDiscoveryIncomplete,
            siblingPipelineIds: hasMultiplePipelinesForRepo
              ? associatedPipelineIds.filter((id) => id !== pId)
              : [],
          });
        }
      }
    }

    // 3. Any pipelines found in build history for repositories not currently in linkedRepos
    for (const [pId, pInfo] of pipelineMap.entries()) {
      if (!processedPipelineIds.has(pId)) {
        processedPipelineIds.add(pId);
        const rId = pInfo.repositoryId;
        const linkedRepo = rId != null ? linkedRepoMap.get(rId) : null;
        const repoPipelines = rId != null ? Array.from(repoPipelinesMap.get(rId) || []) : [];
        const hasMultiple = repoPipelines.length > 1;

        const isAmbiguous = hasMultiple || isDiscoveryIncomplete;
        const canTrigger = !isDiscoveryIncomplete && !hasMultiple;

        let discoveryStatus;
        let statusExplanation;

        if (isDiscoveryIncomplete) {
          discoveryStatus = DISCOVERY_STATUSES.INCOMPLETE_DISCOVERY;
          statusExplanation = `Build triggering disabled: build history discovery is incomplete. Full pipeline inventory cannot be confirmed.`;
        } else if (hasMultiple) {
          discoveryStatus = DISCOVERY_STATUSES.AMBIGUOUS_MULTIPLE_PIPELINES;
          statusExplanation = `Repository has multiple pipelines discovered in build history (IDs: ${repoPipelines.join(', ')}). Triggering is disabled due to ambiguous pipeline configuration.`;
        } else {
          discoveryStatus = DISCOVERY_STATUSES.VERIFIED_HISTORICAL;
          statusExplanation = `Verified unambiguous pipeline #${pId} confirmed across all ${paginationResult.evaluatedPagesCount} historical build page(s).`;
        }

        descriptors.push({
          id: `pipeline-${pId}`,
          pipelineId: pId,
          repositoryId: rId,
          repositoryName: pInfo.repositoryName || (linkedRepo ? linkedRepo.fullName : `Repository #${rId}`),
          name: pInfo.pipelineName || `pipeline-${pId}`,
          defaultBranch: linkedRepo?.defaultBranch || 'main',
          triggerType: PIPELINE_TRIGGER_TYPES.MANUAL,
          status: PIPELINE_STATUSES.IDLE,
          isActive: linkedRepo ? linkedRepo.isActive !== false : false,
          createdAt: linkedRepo?.createdAt,
          updatedAt: linkedRepo?.updatedAt,
          _isDerived: true,
          hasVerifiedPipeline: true,
          isAmbiguous,
          canTrigger,
          discoverySource: DISCOVERY_SOURCES.HISTORICAL_BUILDS,
          discoveryStatus,
          statusExplanation,
          totalBuildsCount: pInfo.buildCount,
          isDiscoveryIncomplete,
          siblingPipelineIds: hasMultiple ? repoPipelines.filter((id) => id !== pId) : [],
        });
      }
    }

    descriptors.discoveryMetadata = {
      isDiscoveryIncomplete,
      totalDiscoveredBuilds,
      evaluatedBuildsCount: paginationResult.builds.length,
      evaluatedPagesCount: paginationResult.evaluatedPagesCount,
      totalPagesReported: paginationResult.totalPagesReported,
      uniquePipelinesCount: pipelineMap.size,
      reasonIncomplete: paginationResult.reasonIncomplete,
      discoveryError: paginationResult.error,
    };

    return descriptors;
  },

  /**
   * Retrieves discovery metadata regarding build history completeness.
   *
   * @param {Object} [options]
   * @returns {Promise<Object>}
   */
  async getDiscoveryMetadata(options = {}) {
    const list = await this.listPipelines(options);
    return list.discoveryMetadata || {
      isDiscoveryIncomplete: false,
      totalDiscoveredBuilds: 0,
      evaluatedBuildsCount: 0,
      evaluatedPagesCount: 0,
      totalPagesReported: 0,
      uniquePipelinesCount: 0,
      reasonIncomplete: null,
      discoveryError: null,
    };
  },

  /**
   * Looks up a single pipeline by descriptor ID, pipeline ID, or repository ID.
   *
   * @param {number|string} identifier
   * @param {Object} [options]
   * @returns {Promise<Object>}
   */
  async getPipeline(identifier, options = {}) {
    const pipelines = await this.listPipelines(options);

    // 1. Direct match by descriptor ID or verified pipeline ID
    const directMatch = pipelines.find((p) =>
      String(p.id) === String(identifier) ||
      (p.pipelineId != null && String(p.pipelineId) === String(identifier))
    );
    if (directMatch) {
      return directMatch;
    }

    // 2. Match by repository ID
    const repoMatches = pipelines.filter((p) => String(p.repositoryId) === String(identifier));
    if (repoMatches.length === 1) {
      return repoMatches[0];
    }
    if (repoMatches.length > 1) {
      const ids = repoMatches.map((m) => m.pipelineId).filter(Boolean);
      return {
        id: `ambiguous-repo-${identifier}`,
        pipelineId: null,
        repositoryId: Number(identifier),
        repositoryName: repoMatches[0].repositoryName,
        name: `${repoMatches[0].repositoryName} (Ambiguous)`,
        hasVerifiedPipeline: false,
        isAmbiguous: true,
        canTrigger: false,
        discoveryStatus: DISCOVERY_STATUSES.AMBIGUOUS_MULTIPLE_PIPELINES,
        statusExplanation: `Repository has multiple pipelines (IDs: ${ids.join(', ')}). Selection is ambiguous; you must specify an exact pipeline ID.`,
        matchingPipelines: repoMatches,
      };
    }

    const err = new Error(`Pipeline descriptor not found: ${identifier}`);
    err.status = 404;
    throw err;
  },

  /**
   * Submits a build trigger request to POST /api/builds/trigger.
   *
   * Enforces:
   * 1. Request must specify a valid, verified numeric `pipelineId` (NOT a repositoryId).
   * 2. Descriptors with incomplete discovery (`isDiscoveryIncomplete === true`) are rejected.
   * 3. Descriptors with ambiguous selection (`isAmbiguous === true`) are rejected.
   * 4. Descriptors marked non-triggerable (`canTrigger === false`) are rejected.
   * 5. Descriptors without a verified `pipelineId` (`hasVerifiedPipeline === false`) are rejected.
   *
   * @param {Object} request
   * @param {number|string} request.pipelineId  Required verified backend Pipeline.id.
   * @param {boolean}       [request.hasVerifiedPipeline]
   * @param {boolean}       [request.isAmbiguous]
   * @param {boolean}       [request.isDiscoveryIncomplete]
   * @param {boolean}       [request.canTrigger]
   * @param {string}        [request.branch]
   * @param {string}        [request.commitHash]
   * @param {string}        [request.commitMessage]
   * @param {string}        [request.commitAuthor]
   * @returns {Promise<Object>} BuildResponse on HTTP 201
   */
  async triggerBuild(request) {
    if (!request || request.pipelineId == null) {
      throw new Error('Pipeline ID is required to trigger a build.');
    }

    if (request.isDiscoveryIncomplete === true) {
      throw new Error('Cannot trigger build: build history discovery is incomplete. Cannot confirm unambiguous pipeline identity.');
    }

    if (request.isAmbiguous === true) {
      throw new Error('Cannot trigger build: pipeline selection is ambiguous. Multiple pipeline IDs exist for this repository.');
    }

    if (request.canTrigger === false) {
      throw new Error(request.statusExplanation || 'Cannot trigger build: pipeline is not eligible for execution.');
    }

    if (request.hasVerifiedPipeline === false) {
      throw new Error('Cannot trigger build: no verified backend pipeline ID is associated with this repository.');
    }

    const numPipelineId = Number(request.pipelineId);
    if (isNaN(numPipelineId) || numPipelineId <= 0) {
      throw new Error('A valid positive numeric Pipeline ID is required to trigger a build.');
    }

    const payload = {
      pipelineId: numPipelineId,
      branch: request.branch ? request.branch.trim() : undefined,
      commitHash: request.commitHash ? request.commitHash.trim() : undefined,
      commitMessage: request.commitMessage ? request.commitMessage.trim() : undefined,
      commitAuthor: request.commitAuthor ? request.commitAuthor.trim() : undefined,
    };

    return buildService.triggerBuild(payload);
  },
};
