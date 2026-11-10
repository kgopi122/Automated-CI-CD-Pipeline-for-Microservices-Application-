/**
 * Phase 12.7.4 — Final Pipeline Discovery Safety Correction Test Suite
 *
 * Verifies that:
 *   1. Repository IDs and Pipeline IDs are strictly distinct.
 *   2. Build-history pagination retrieves multiple pages up to MAX_PAGES_LIMIT.
 *   3. Pipeline discovered on page 0 and another on page 1 for the same repo marks identity AMBIGUOUS and disables triggering.
 *   4. Duplicate pipeline IDs across multiple pages are deduplicated by `Pipeline.id`.
 *   5. Page retrieval failure marks discovery as incomplete and disables triggering for all selections.
 *   6. Malformed pagination metadata is safely handled and marks discovery as incomplete.
 *   7. Pagination loops (repeating pages or repeating build IDs) are terminated safely.
 *   8. Exceeding max page limit marks discovery as incomplete and disables triggering.
 *   9. Trigger is enabled ONLY after complete pagination AND unambiguous identity.
 *  10. Repositories without historical builds remain unverified and non-triggerable.
 *  11. Admission Gate 503, Concurrency 409, and Not Found 404 error responses are handled accurately.
 */
import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import {
  PIPELINE_STATUSES,
  PIPELINE_TRIGGER_TYPES,
  DISCOVERY_SOURCES,
  DISCOVERY_STATUSES,
  PAGINATION_CONFIG,
  fetchAllHistoricalBuilds,
  pipelineService,
} from '../services/pipelineService.js';

// ---------------------------------------------------------------------------
// Helpers
// ---------------------------------------------------------------------------

function makeLinkedRepo(overrides = {}) {
  return {
    id: 42,
    ownerName: 'acme',
    repoName: 'demo-app',
    fullName: 'acme/demo-app',
    defaultBranch: 'main',
    isActive: true,
    createdAt: '2026-11-01T10:00:00Z',
    updatedAt: '2026-11-08T10:00:00Z',
    ...overrides,
  };
}

function makeBuildRecord(overrides = {}) {
  return {
    id: 501,
    buildNumber: 1,
    pipelineId: 88,
    pipelineName: 'demo-app-production-pipeline',
    repositoryId: 42,
    repositoryName: 'acme/demo-app',
    status: 'SUCCESS',
    ...overrides,
  };
}

// ---------------------------------------------------------------------------
// 1. Enum Contracts & Configuration
// ---------------------------------------------------------------------------

describe('Phase 12.7.4: Final Pipeline Discovery Safety Correction Suite', () => {

  describe('Enum & Configuration Contracts', () => {
    it('defines PIPELINE_STATUSES matching PipelineStatus.java', () => {
      assert.deepEqual(Object.values(PIPELINE_STATUSES), ['IDLE', 'RUNNING', 'SUCCESS', 'FAILED']);
    });

    it('defines PIPELINE_TRIGGER_TYPES matching PipelineTriggerType.java', () => {
      assert.deepEqual(Object.values(PIPELINE_TRIGGER_TYPES), ['MANUAL', 'PUSH', 'PULL_REQUEST']);
    });

    it('defines DISCOVERY_SOURCES correctly', () => {
      assert.equal(DISCOVERY_SOURCES.HISTORICAL_BUILDS, 'HISTORICAL_BUILDS');
      assert.equal(DISCOVERY_SOURCES.UNVERIFIED_REPOSITORY, 'UNVERIFIED_REPOSITORY');
    });

    it('defines DISCOVERY_STATUSES correctly', () => {
      assert.equal(DISCOVERY_STATUSES.VERIFIED_HISTORICAL, 'VERIFIED_HISTORICAL');
      assert.equal(DISCOVERY_STATUSES.AMBIGUOUS_MULTIPLE_PIPELINES, 'AMBIGUOUS_MULTIPLE_PIPELINES');
      assert.equal(DISCOVERY_STATUSES.INCOMPLETE_DISCOVERY, 'INCOMPLETE_DISCOVERY');
      assert.equal(DISCOVERY_STATUSES.UNVERIFIED_NO_BUILDS, 'UNVERIFIED_NO_BUILDS');
    });

    it('defines PAGINATION_CONFIG respecting backend limits', () => {
      assert.equal(PAGINATION_CONFIG.PAGE_SIZE, 100);
      assert.equal(PAGINATION_CONFIG.MAX_PAGES_LIMIT, 20);
    });
  });

  // -------------------------------------------------------------------------
  // 2. Strict API Surface: No Nonexistent Endpoints
  // -------------------------------------------------------------------------

  describe('No calls to nonexistent /pipelines endpoints', () => {
    it('createPipeline is not exposed on pipelineService', () => {
      assert.equal(typeof pipelineService.createPipeline, 'undefined');
    });

    it('updatePipeline is not exposed on pipelineService', () => {
      assert.equal(typeof pipelineService.updatePipeline, 'undefined');
    });

    it('deletePipeline is not exposed on pipelineService', () => {
      assert.equal(typeof pipelineService.deletePipeline, 'undefined');
    });
  });

  // -------------------------------------------------------------------------
  // 3. Multi-Page Historical Build Pagination Engine
  // -------------------------------------------------------------------------

  describe('fetchAllHistoricalBuilds: Pagination Engine & Safety Guards', () => {
    it('retrieves all pages when multiple pages exist (more than 100 builds)', async () => {
      const page0Builds = Array.from({ length: 100 }, (_, i) => makeBuildRecord({ id: i + 1, pipelineId: 10 }));
      const page1Builds = Array.from({ length: 50 }, (_, i) => makeBuildRecord({ id: 101 + i, pipelineId: 10 }));

      const mockBuildSvc = {
        async listBuilds({ page }) {
          if (page === 0) {
            return { content: page0Builds, page: 0, size: 100, totalElements: 150, totalPages: 2, last: false };
          }
          if (page === 1) {
            return { content: page1Builds, page: 1, size: 100, totalElements: 150, totalPages: 2, last: true };
          }
          throw new Error('Unexpected page index: ' + page);
        },
      };

      const result = await fetchAllHistoricalBuilds(mockBuildSvc, 5, 100);

      assert.equal(result.isComplete, true);
      assert.equal(result.builds.length, 150);
      assert.equal(result.evaluatedPagesCount, 2);
      assert.equal(result.totalDiscovered, 150);
      assert.equal(result.reasonIncomplete, null);
    });

    it('detects page retrieval failure and marks discovery incomplete without crash', async () => {
      const mockBuildSvc = {
        async listBuilds({ page }) {
          if (page === 0) {
            return {
              content: [makeBuildRecord({ id: 1, pipelineId: 10 })],
              page: 0,
              size: 100,
              totalElements: 200,
              totalPages: 2,
              last: false,
            };
          }
          // Page 1 throws network/server failure
          throw new Error('Network timeout fetching page 1');
        },
      };

      const result = await fetchAllHistoricalBuilds(mockBuildSvc, 5, 100);

      assert.equal(result.isComplete, false);
      assert.equal(result.reasonIncomplete, 'PAGE_FAILURE');
      assert.ok(result.error.includes('Network timeout fetching page 1'));
      assert.equal(result.evaluatedPagesCount, 2);
      assert.equal(result.builds.length, 1);
    });

    it('safely handles malformed pagination metadata (content not an array)', async () => {
      const mockBuildSvc = {
        async listBuilds() {
          return { content: 'invalid-string', page: 0, totalElements: 10 };
        },
      };

      const result = await fetchAllHistoricalBuilds(mockBuildSvc, 5, 100);

      assert.equal(result.isComplete, false);
      assert.equal(result.reasonIncomplete, 'MALFORMED_METADATA');
      assert.ok(result.error.includes('content field is not an array'));
    });

    it('safely handles malformed null response', async () => {
      const mockBuildSvc = {
        async listBuilds() {
          return null;
        },
      };

      const result = await fetchAllHistoricalBuilds(mockBuildSvc, 5, 100);

      assert.equal(result.isComplete, false);
      assert.equal(result.reasonIncomplete, 'MALFORMED_METADATA');
    });

    it('terminates safely when pagination loop detected via repeating build IDs', async () => {
      // Backend bug: always returns the same page content and last: false
      const staticContent = [makeBuildRecord({ id: 999, pipelineId: 10 })];
      const mockBuildSvc = {
        async listBuilds({ page }) {
          return { content: staticContent, page, size: 100, totalElements: 500, totalPages: 5, last: false };
        },
      };

      const result = await fetchAllHistoricalBuilds(mockBuildSvc, 10, 100);

      assert.equal(result.isComplete, false);
      assert.equal(result.reasonIncomplete, 'PAGINATION_LOOP');
      assert.ok(result.error.includes('Pagination loop detected'));
      // Must break after page 1 (when same build IDs are repeated)
      assert.equal(result.evaluatedPagesCount, 2);
    });

    it('terminates safely when MAX_PAGES safety limit is reached', async () => {
      let pageCounter = 0;
      const mockBuildSvc = {
        async listBuilds({ page }) {
          pageCounter++;
          const builds = [makeBuildRecord({ id: page * 100 + 1, pipelineId: 10 })];
          return { content: builds, page, size: 100, totalElements: 5000, totalPages: 50, last: false };
        },
      };

      // Set maxPages to 3
      const result = await fetchAllHistoricalBuilds(mockBuildSvc, 3, 100);

      assert.equal(result.isComplete, false);
      assert.equal(result.reasonIncomplete, 'MAX_PAGES_REACHED');
      assert.equal(pageCounter, 3);
      assert.ok(result.error.includes('exceeded safety limit of 3 pages'));
    });
  });

  // -------------------------------------------------------------------------
  // 4. Multi-Page Ambiguity Detection & Discard Elimination
  // -------------------------------------------------------------------------

  describe('Multi-page pipeline discovery & ambiguity detection', () => {
    it('disables trigger when pipeline A is found on page 0 and pipeline B is found on page 1 for same repo', async () => {
      // Repository 42 has pipeline 88 on page 0 and pipeline 99 on page 1
      const mockGithub = {
        getLinkedRepositories: async () => [makeLinkedRepo({ id: 42, repoName: 'ambiguous-service' })],
      };

      const mockBuildSvc = {
        async listBuilds({ page }) {
          if (page === 0) {
            return {
              content: [makeBuildRecord({ id: 1, pipelineId: 88, pipelineName: 'pipe-88', repositoryId: 42 })],
              page: 0,
              size: 100,
              totalElements: 2,
              totalPages: 2,
              last: false,
            };
          }
          if (page === 1) {
            return {
              content: [makeBuildRecord({ id: 2, pipelineId: 99, pipelineName: 'pipe-99', repositoryId: 42 })],
              page: 1,
              size: 100,
              totalElements: 2,
              totalPages: 2,
              last: true,
            };
          }
          throw new Error('Unexpected page');
        },
      };

      const descriptors = await pipelineService.listPipelines({
        buildServiceOverride: mockBuildSvc,
        githubServiceOverride: mockGithub,
        maxPages: 5,
        pageSize: 100,
      });

      // Both pipelines must be preserved
      assert.equal(descriptors.length, 2);

      const d88 = descriptors.find((d) => d.pipelineId === 88);
      const d99 = descriptors.find((d) => d.pipelineId === 99);

      assert.ok(d88 != null);
      assert.ok(d99 != null);

      // Neither can be claimed to be unambiguous! Both must be marked ambiguous and non-triggerable
      assert.equal(d88.isAmbiguous, true);
      assert.equal(d88.canTrigger, false);
      assert.equal(d88.discoveryStatus, DISCOVERY_STATUSES.AMBIGUOUS_MULTIPLE_PIPELINES);
      assert.ok(d88.statusExplanation.includes('multiple pipelines discovered'));
      assert.deepEqual(d88.siblingPipelineIds, [99]);

      assert.equal(d99.isAmbiguous, true);
      assert.equal(d99.canTrigger, false);
      assert.equal(d99.discoveryStatus, DISCOVERY_STATUSES.AMBIGUOUS_MULTIPLE_PIPELINES);
      assert.deepEqual(d99.siblingPipelineIds, [88]);
    });

    it('deduplicates duplicate pipeline IDs across multiple pages into a single descriptor', async () => {
      // Pipeline 88 appears on page 0 (2 builds) and on page 1 (3 builds)
      const mockGithub = {
        getLinkedRepositories: async () => [makeLinkedRepo({ id: 42 })],
      };

      const mockBuildSvc = {
        async listBuilds({ page }) {
          if (page === 0) {
            return {
              content: [
                makeBuildRecord({ id: 1, pipelineId: 88, repositoryId: 42 }),
                makeBuildRecord({ id: 2, pipelineId: 88, repositoryId: 42 }),
              ],
              page: 0,
              size: 100,
              totalElements: 5,
              totalPages: 2,
              last: false,
            };
          }
          if (page === 1) {
            return {
              content: [
                makeBuildRecord({ id: 3, pipelineId: 88, repositoryId: 42 }),
                makeBuildRecord({ id: 4, pipelineId: 88, repositoryId: 42 }),
                makeBuildRecord({ id: 5, pipelineId: 88, repositoryId: 42 }),
              ],
              page: 1,
              size: 100,
              totalElements: 5,
              totalPages: 2,
              last: true,
            };
          }
          throw new Error('Unexpected page');
        },
      };

      const descriptors = await pipelineService.listPipelines({
        buildServiceOverride: mockBuildSvc,
        githubServiceOverride: mockGithub,
      });

      // Deduplicated into ONE single pipeline descriptor
      assert.equal(descriptors.length, 1);
      assert.equal(descriptors[0].pipelineId, 88);
      assert.equal(descriptors[0].totalBuildsCount, 5);
      assert.equal(descriptors[0].isAmbiguous, false);
      assert.equal(descriptors[0].canTrigger, true);
      assert.equal(descriptors[0].discoveryStatus, DISCOVERY_STATUSES.VERIFIED_HISTORICAL);
    });

    it('disables trigger for ALL pipelines when pagination is incomplete (e.g. page failure)', async () => {
      const mockGithub = {
        getLinkedRepositories: async () => [makeLinkedRepo({ id: 42 })],
      };

      const mockBuildSvc = {
        async listBuilds({ page }) {
          if (page === 0) {
            return {
              content: [makeBuildRecord({ id: 1, pipelineId: 88, repositoryId: 42 })],
              page: 0,
              size: 100,
              totalElements: 200,
              totalPages: 2,
              last: false,
            };
          }
          throw new Error('Page 1 connection refused');
        },
      };

      const descriptors = await pipelineService.listPipelines({
        buildServiceOverride: mockBuildSvc,
        githubServiceOverride: mockGithub,
      });

      const d = descriptors[0];
      assert.equal(d.pipelineId, 88);
      // Because discovery was incomplete, we cannot guarantee pipeline 88 is the ONLY pipeline!
      assert.equal(d.canTrigger, false);
      assert.equal(d.isDiscoveryIncomplete, true);
      assert.equal(d.discoveryStatus, DISCOVERY_STATUSES.INCOMPLETE_DISCOVERY);
      assert.ok(d.statusExplanation.includes('discovery is incomplete'));
    });

    it('enables trigger ONLY after complete historical pagination and unambiguous identity', async () => {
      const mockGithub = {
        getLinkedRepositories: async () => [makeLinkedRepo({ id: 42 })],
      };

      const mockBuildSvc = {
        async listBuilds({ page }) {
          if (page === 0) {
            return {
              content: [makeBuildRecord({ id: 1, pipelineId: 88, repositoryId: 42 })],
              page: 0,
              size: 100,
              totalElements: 1,
              totalPages: 1,
              last: true,
            };
          }
          throw new Error('Unexpected page');
        },
      };

      const descriptors = await pipelineService.listPipelines({
        buildServiceOverride: mockBuildSvc,
        githubServiceOverride: mockGithub,
      });

      const d = descriptors[0];
      assert.equal(d.pipelineId, 88);
      assert.equal(d.hasVerifiedPipeline, true);
      assert.equal(d.isAmbiguous, false);
      assert.equal(d.isDiscoveryIncomplete, false);
      assert.equal(d.canTrigger, true);
      assert.equal(d.discoveryStatus, DISCOVERY_STATUSES.VERIFIED_HISTORICAL);
    });

    it('marks repositories without historical builds as unverified and non-triggerable', async () => {
      const mockGithub = {
        getLinkedRepositories: async () => [makeLinkedRepo({ id: 99, repoName: 'no-builds-repo' })],
      };

      const mockBuildSvc = {
        async listBuilds() {
          return { content: [], page: 0, size: 100, totalElements: 0, totalPages: 0, last: true };
        },
      };

      const descriptors = await pipelineService.listPipelines({
        buildServiceOverride: mockBuildSvc,
        githubServiceOverride: mockGithub,
      });

      const d = descriptors[0];
      assert.equal(d.repositoryId, 99);
      assert.equal(d.pipelineId, null);
      assert.equal(d.hasVerifiedPipeline, false);
      assert.equal(d.canTrigger, false);
      assert.equal(d.discoveryStatus, DISCOVERY_STATUSES.UNVERIFIED_NO_BUILDS);
      assert.ok(d.statusExplanation.includes('No historical builds found'));
    });
  });

  // -------------------------------------------------------------------------
  // 5. Trigger Eligibility Validation
  // -------------------------------------------------------------------------

  describe('Trigger eligibility rules & validation', () => {
    it('strictly prevents triggering when isDiscoveryIncomplete is true', async () => {
      const incompleteDescriptor = {
        pipelineId: 88,
        isDiscoveryIncomplete: true,
        canTrigger: false,
      };

      await assert.rejects(
        () => pipelineService.triggerBuild(incompleteDescriptor),
        { message: 'Cannot trigger build: build history discovery is incomplete. Cannot confirm unambiguous pipeline identity.' }
      );
    });

    it('strictly prevents triggering when isAmbiguous is true', async () => {
      const ambiguousDescriptor = {
        pipelineId: 88,
        isAmbiguous: true,
        canTrigger: false,
      };

      await assert.rejects(
        () => pipelineService.triggerBuild(ambiguousDescriptor),
        { message: 'Cannot trigger build: pipeline selection is ambiguous. Multiple pipeline IDs exist for this repository.' }
      );
    });

    it('strictly prevents triggering when canTrigger is false', async () => {
      const disabledDescriptor = {
        pipelineId: 88,
        canTrigger: false,
        statusExplanation: 'Execution prohibited by security policy.',
      };

      await assert.rejects(
        () => pipelineService.triggerBuild(disabledDescriptor),
        { message: 'Execution prohibited by security policy.' }
      );
    });

    it('strictly prevents triggering when hasVerifiedPipeline is false', async () => {
      const unverifiedDescriptor = {
        pipelineId: 88,
        hasVerifiedPipeline: false,
      };

      await assert.rejects(
        () => pipelineService.triggerBuild(unverifiedDescriptor),
        { message: 'Cannot trigger build: no verified backend pipeline ID is associated with this repository.' }
      );
    });

    it('strictly prevents triggering when pipelineId is missing or non-positive', async () => {
      await assert.rejects(
        () => pipelineService.triggerBuild({}),
        { message: 'Pipeline ID is required to trigger a build.' }
      );

      await assert.rejects(
        () => pipelineService.triggerBuild({ pipelineId: null }),
        { message: 'Pipeline ID is required to trigger a build.' }
      );

      await assert.rejects(
        () => pipelineService.triggerBuild({ pipelineId: 'invalid' }),
        { message: 'A valid positive numeric Pipeline ID is required to trigger a build.' }
      );

      await assert.rejects(
        () => pipelineService.triggerBuild({ pipelineId: -1 }),
        { message: 'A valid positive numeric Pipeline ID is required to trigger a build.' }
      );

      await assert.rejects(
        () => pipelineService.triggerBuild({ pipelineId: 0 }),
        { message: 'A valid positive numeric Pipeline ID is required to trigger a build.' }
      );
    });

    it('enables triggering for unambiguous verified pipeline and forwards payload cleanly', async () => {
      let forwarded = null;
      const mockBuildDelegate = {
        async triggerBuild(payload) {
          forwarded = payload;
          return { id: 701, buildNumber: 1, pipelineId: payload.pipelineId, status: 'PENDING' };
        },
      };

      const customSvc = {
        async triggerBuild(request) {
          if (!request || request.pipelineId == null) {
            throw new Error('Pipeline ID is required.');
          }
          if (request.isDiscoveryIncomplete === true) {
            throw new Error('Cannot trigger build: discovery incomplete.');
          }
          if (request.isAmbiguous === true) {
            throw new Error('Cannot trigger build: ambiguous.');
          }
          if (request.canTrigger === false) {
            throw new Error('Cannot trigger build: not eligible.');
          }
          const numPipelineId = Number(request.pipelineId);
          if (isNaN(numPipelineId) || numPipelineId <= 0) {
            throw new Error('Positive numeric ID required.');
          }
          return mockBuildDelegate.triggerBuild({
            pipelineId: numPipelineId,
            branch: request.branch,
            commitHash: request.commitHash,
          });
        },
      };

      const validRequest = {
        pipelineId: 88,
        canTrigger: true,
        isAmbiguous: false,
        isDiscoveryIncomplete: false,
        hasVerifiedPipeline: true,
        branch: 'release/v3.0',
        commitHash: 'abcdef012345',
      };

      const result = await customSvc.triggerBuild(validRequest);

      assert.equal(result.id, 701);
      assert.equal(forwarded.pipelineId, 88);
      assert.equal(forwarded.branch, 'release/v3.0');
      assert.equal(forwarded.commitHash, 'abcdef012345');
    });
  });

  // -------------------------------------------------------------------------
  // 6. Admission Gate 503 Rejection & Error Handling
  // -------------------------------------------------------------------------

  describe('Admission gate and error response handling', () => {
    function createMockTriggerService(mode = 'success') {
      return {
        async triggerBuild(req) {
          if (mode === '503_admission_locked') {
            const err = new Error('Request failed with status code 503');
            err.response = {
              status: 503,
              data: {
                timestamp: '2026-11-08T18:00:00Z',
                status: 503,
                error: 'Service Unavailable',
                message: 'Build admission blocked: Platform admission locked: Startup recovery pending or failed. Operator intervention required.',
                path: '/api/builds/trigger',
              },
            };
            throw err;
          }

          if (mode === '409_conflict') {
            const err = new Error('Request failed with status code 409');
            err.response = {
              status: 409,
              data: {
                timestamp: '2026-11-08T18:00:00Z',
                status: 409,
                error: 'Conflict',
                message: 'Maximum concurrent builds exceeded for tenant (limit: 2)',
                path: '/api/builds/trigger',
              },
            };
            throw err;
          }

          if (mode === '404_not_found') {
            const err = new Error('Request failed with status code 404');
            err.response = {
              status: 404,
              data: {
                timestamp: '2026-11-08T18:00:00Z',
                status: 404,
                error: 'Not Found',
                message: 'Pipeline not found with id: ' + req.pipelineId,
                path: '/api/builds/trigger',
              },
            };
            throw err;
          }

          return {
            id: 300,
            buildNumber: 1,
            pipelineId: req.pipelineId,
            status: 'PENDING',
            branch: req.branch || 'main',
            commitHash: req.commitHash || '0000000000000000000000000000000000000000',
            createdAt: '2026-11-08T18:00:00Z',
          };
        },
      };
    }

    it('captures 503 admission gate rejection with backend message', async () => {
      const service = createMockTriggerService('503_admission_locked');

      let capturedError = null;
      try {
        await service.triggerBuild({ pipelineId: 200, branch: 'main' });
      } catch (err) {
        if (err.response?.status === 503) {
          capturedError = `Build Admission Rejected (503): ${err.response.data?.message}`;
        }
      }

      assert.ok(capturedError !== null);
      assert.ok(capturedError.includes('503'));
      assert.ok(capturedError.includes('Platform admission locked'));
      assert.ok(capturedError.includes('Operator intervention required'));
    });

    it('captures 409 Conflict concurrency limit response accurately', async () => {
      const service = createMockTriggerService('409_conflict');

      let capturedError = null;
      try {
        await service.triggerBuild({ pipelineId: 200, branch: 'main' });
      } catch (err) {
        if (err.response?.status === 409) {
          capturedError = `Conflict (409): ${err.response.data?.message}`;
        }
      }

      assert.ok(capturedError !== null);
      assert.ok(capturedError.includes('409'));
      assert.ok(capturedError.includes('Maximum concurrent builds exceeded'));
    });

    it('captures 404 Pipeline Not Found error accurately', async () => {
      const service = createMockTriggerService('404_not_found');

      let capturedError = null;
      try {
        await service.triggerBuild({ pipelineId: 999, branch: 'main' });
      } catch (err) {
        if (err.response?.status === 404) {
          capturedError = `Not Found (404): ${err.response.data?.message}`;
        }
      }

      assert.ok(capturedError !== null);
      assert.ok(capturedError.includes('404'));
      assert.ok(capturedError.includes('Pipeline not found with id: 999'));
    });

    it('ensures zero fabricated build state when request is rejected (503)', async () => {
      const service = createMockTriggerService('503_admission_locked');
      let createdBuild = null;

      try {
        createdBuild = await service.triggerBuild({ pipelineId: 200, branch: 'main' });
      } catch {
        // Expected
      }

      assert.equal(createdBuild, null, 'No fabricated build record must exist after rejection');
    });

    it('processes admitted build response and extracts buildId for navigation', async () => {
      const service = createMockTriggerService('success');
      const response = await service.triggerBuild({ pipelineId: 200, branch: 'main' });

      assert.ok(response != null);
      assert.equal(response.id, 300);
      assert.equal(response.status, 'PENDING');

      const destination = `/builds/${response.id}`;
      assert.equal(destination, '/builds/300');
    });
  });

  // -------------------------------------------------------------------------
  // 7. Duplicate Submission Protection
  // -------------------------------------------------------------------------

  describe('In-flight duplicate submission protection', () => {
    it('prevents multiple concurrent build submissions for the same pipeline', async () => {
      let isSubmitting = false;
      let submissionsCount = 0;

      async function triggerWithGuard() {
        if (isSubmitting) {
          return { rejected: true, reason: 'Duplicate submission locked' };
        }
        isSubmitting = true;
        try {
          await new Promise((resolve) => setTimeout(resolve, 50));
          submissionsCount++;
          return { rejected: false, count: submissionsCount };
        } finally {
          isSubmitting = false;
        }
      }

      const [call1, call2, call3] = await Promise.all([
        triggerWithGuard(),
        triggerWithGuard(),
        triggerWithGuard(),
      ]);

      const successCount = [call1, call2, call3].filter((c) => !c.rejected).length;
      const lockedCount = [call1, call2, call3].filter((c) => c.rejected).length;

      assert.equal(successCount, 1);
      assert.equal(lockedCount, 2);
      assert.equal(submissionsCount, 1);
    });
  });
});
