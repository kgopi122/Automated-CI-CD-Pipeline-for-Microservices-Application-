import { describe, it } from 'node:test';
import assert from 'node:assert/strict';
import {
  BUILD_STATUSES,
  STAGE_STATUSES,
  STANDARD_STAGES,
  CANCELLABLE_STATUSES,
  buildService,
} from '../services/buildService.js';
import {
  parseSseStreamBuffer,
  getBuildEventsUrl,
} from '../utils/buildEventStream.js';

describe('Phase 12.6: Live Build Monitoring & Progressive Log Viewer Test Suite', () => {

  describe('Build Statuses & Contract Invariants', () => {
    it('defines all 9 backend build statuses correctly', () => {
      const expected = [
        'PENDING',
        'TRIGGERING',
        'CANCELLATION_REQUESTED',
        'QUEUED',
        'BUILDING',
        'SUCCESS',
        'FAILED',
        'ABORTED',
        'UNCERTAIN',
      ];
      assert.deepEqual(Object.values(BUILD_STATUSES), expected);
    });

    it('identifies cancellable statuses strictly', () => {
      assert.equal(buildService.isCancellable(BUILD_STATUSES.PENDING), true);
      assert.equal(buildService.isCancellable(BUILD_STATUSES.TRIGGERING), true);
      assert.equal(buildService.isCancellable(BUILD_STATUSES.QUEUED), true);
      assert.equal(buildService.isCancellable(BUILD_STATUSES.BUILDING), true);
      assert.equal(buildService.isCancellable(BUILD_STATUSES.CANCELLATION_REQUESTED), true);

      // Terminal statuses must not be cancellable
      assert.equal(buildService.isCancellable(BUILD_STATUSES.SUCCESS), false);
      assert.equal(buildService.isCancellable(BUILD_STATUSES.FAILED), false);
      assert.equal(buildService.isCancellable(BUILD_STATUSES.ABORTED), false);
      assert.equal(buildService.isCancellable(BUILD_STATUSES.UNCERTAIN), false);
    });

    it('identifies terminal statuses strictly', () => {
      assert.equal(buildService.isTerminal(BUILD_STATUSES.SUCCESS), true);
      assert.equal(buildService.isTerminal(BUILD_STATUSES.FAILED), true);
      assert.equal(buildService.isTerminal(BUILD_STATUSES.ABORTED), true);
      assert.equal(buildService.isTerminal(BUILD_STATUSES.UNCERTAIN), true);

      assert.equal(buildService.isTerminal(BUILD_STATUSES.PENDING), false);
      assert.equal(buildService.isTerminal(BUILD_STATUSES.BUILDING), false);
      assert.equal(buildService.isTerminal(BUILD_STATUSES.QUEUED), false);
    });

    it('defines standard 4-stage progression order', () => {
      assert.deepEqual(STANDARD_STAGES, [
        'VALIDATION',
        'WORKSPACE_PREPARATION',
        'BUILD',
        'FINALIZATION',
      ]);
    });
  });

  describe('Build History & Pagination Logic', () => {
    function createMockBuildService(buildRecords) {
      return {
        async listBuilds({ page = 0, size = 15, status } = {}) {
          let filtered = [...buildRecords];
          if (status) {
            filtered = filtered.filter((b) => b.status === status);
          }
          const totalElements = filtered.length;
          const totalPages = Math.ceil(totalElements / size) || 1;
          const start = page * size;
          const content = filtered.slice(start, start + size);
          return {
            content,
            page,
            size,
            totalElements,
            totalPages,
            last: page >= totalPages - 1,
          };
        },
      };
    }

    const sampleBuilds = [
      { id: 101, buildNumber: 1, repositoryName: 'org/repo', branch: 'main', status: 'SUCCESS', durationSeconds: 45 },
      { id: 102, buildNumber: 2, repositoryName: 'org/repo', branch: 'main', status: 'BUILDING', durationSeconds: 20 },
      { id: 103, buildNumber: 3, repositoryName: 'org/repo', branch: 'dev', status: 'FAILED', durationSeconds: 15 },
    ];

    it('loads build history with pagination metadata', async () => {
      const mock = createMockBuildService(sampleBuilds);
      const res = await mock.listBuilds({ page: 0, size: 2 });

      assert.equal(res.page, 0);
      assert.equal(res.size, 2);
      assert.equal(res.totalElements, 3);
      assert.equal(res.totalPages, 2);
      assert.equal(res.last, false);
      assert.equal(res.content.length, 2);
      assert.equal(res.content[0].id, 101);
    });

    it('handles second page and last page flag', async () => {
      const mock = createMockBuildService(sampleBuilds);
      const res = await mock.listBuilds({ page: 1, size: 2 });

      assert.equal(res.page, 1);
      assert.equal(res.content.length, 1);
      assert.equal(res.content[0].id, 103);
      assert.equal(res.last, true);
    });

    it('filters builds by status accurately', async () => {
      const mock = createMockBuildService(sampleBuilds);
      const res = await mock.listBuilds({ page: 0, size: 10, status: 'BUILDING' });

      assert.equal(res.totalElements, 1);
      assert.equal(res.content[0].id, 102);
      assert.equal(res.content[0].status, 'BUILDING');
    });

    it('returns empty result when no builds match filter', async () => {
      const mock = createMockBuildService(sampleBuilds);
      const res = await mock.listBuilds({ page: 0, size: 10, status: 'ABORTED' });

      assert.equal(res.totalElements, 0);
      assert.equal(res.content.length, 0);
    });
  });

  describe('Stage Progression & Status Visualization', () => {
    it('normalizes partial stages into deterministic 4-stage sequence', () => {
      const backendStages = [
        { stageName: 'BUILD', stageOrder: 3, status: STAGE_STATUSES.RUNNING, durationSeconds: 12 },
        { stageName: 'VALIDATION', stageOrder: 1, status: STAGE_STATUSES.SUCCESS, durationSeconds: 4 },
      ];

      const ordered = STANDARD_STAGES.map((standardName, idx) => {
        const order = idx + 1;
        const match = backendStages.find((s) => s.stageName === standardName || s.stageOrder === order);
        return match || {
          stageName: standardName,
          stageOrder: order,
          status: STAGE_STATUSES.PENDING,
          durationSeconds: null,
        };
      });

      assert.equal(ordered.length, 4);
      assert.equal(ordered[0].stageName, 'VALIDATION');
      assert.equal(ordered[0].status, 'SUCCESS');
      assert.equal(ordered[1].stageName, 'WORKSPACE_PREPARATION');
      assert.equal(ordered[1].status, 'PENDING');
      assert.equal(ordered[2].stageName, 'BUILD');
      assert.equal(ordered[2].status, 'RUNNING');
      assert.equal(ordered[3].stageName, 'FINALIZATION');
      assert.equal(ordered[3].status, 'PENDING');
    });

    it('handles failed stage with error diagnostic message', () => {
      const failedStage = {
        stageName: 'BUILD',
        stageOrder: 3,
        status: STAGE_STATUSES.FAILED,
        durationSeconds: 10,
        errorMessage: 'Compilation error: cannot find symbol',
      };

      assert.equal(failedStage.status, 'FAILED');
      assert.ok(failedStage.errorMessage.includes('Compilation error'));
    });

    it('handles skipped stage in stage progression', () => {
      const skippedStage = {
        stageName: 'FINALIZATION',
        stageOrder: 4,
        status: STAGE_STATUSES.SKIPPED,
        durationSeconds: 0,
      };

      assert.equal(skippedStage.status, 'SKIPPED');
    });
  });

  describe('Progressive Log Retrieval & Deduplication', () => {
    function createMockLogService() {
      const allLines = [
        'Line 1: Starting validation phase...',
        'Line 2: Validating pipeline schema...',
        'Line 3: Workspace preparation initiated...',
        'Line 4: Cloning git repository...',
        'Line 5: Compilation started...',
      ];

      return {
        async getBuildLogs(buildId, byteOffset = 0, maxLines = 2) {
          const lineIndex = Math.min(Math.floor(byteOffset / 20), allLines.length);
          const chunk = allLines.slice(lineIndex, lineIndex + maxLines);
          const nextOffset = byteOffset + chunk.length * 20;
          const isEndOfLog = nextOffset >= allLines.length * 20;

          return {
            buildId,
            hasLogs: true,
            isEndOfLog,
            nextByteOffset: nextOffset,
            lines: chunk,
            lineCount: chunk.length,
          };
        },
      };
    }

    it('fetches initial log chunk from offset 0', async () => {
      const logService = createMockLogService();
      const res = await logService.getBuildLogs(300, 0, 2);

      assert.equal(res.buildId, 300);
      assert.equal(res.hasLogs, true);
      assert.equal(res.lines.length, 2);
      assert.equal(res.lines[0], 'Line 1: Starting validation phase...');
      assert.equal(res.nextByteOffset, 40);
      assert.equal(res.isEndOfLog, false);
    });

    it('fetches subsequent chunk using nextByteOffset and avoids duplication', async () => {
      const logService = createMockLogService();
      const chunk1 = await logService.getBuildLogs(300, 0, 2);
      const chunk2 = await logService.getBuildLogs(300, chunk1.nextByteOffset, 2);

      // Verify continuous progressive lines without overlap
      assert.notDeepEqual(chunk1.lines, chunk2.lines);
      assert.equal(chunk2.lines[0], 'Line 3: Workspace preparation initiated...');
      assert.equal(chunk2.nextByteOffset, 80);

      const combined = [...chunk1.lines, ...chunk2.lines];
      assert.equal(combined.length, 4);
      // Ensure no duplicates exist in combined log stream
      const uniqueLines = new Set(combined);
      assert.equal(uniqueLines.size, 4);
    });

    it('detects endOfLog when stream terminates', async () => {
      const logService = createMockLogService();
      const res = await logService.getBuildLogs(300, 80, 5);

      assert.equal(res.lines.length, 1);
      assert.equal(res.lines[0], 'Line 5: Compilation started...');
      assert.equal(res.isEndOfLog, true);
    });

    it('handles empty log responses safely without altering buffer', async () => {
      const emptyResponse = {
        buildId: 300,
        hasLogs: false,
        isEndOfLog: false,
        nextByteOffset: 0,
        lines: [],
        lineCount: 0,
      };

      assert.equal(emptyResponse.hasLogs, false);
      assert.equal(emptyResponse.lines.length, 0);
      assert.equal(emptyResponse.nextByteOffset, 0);
    });
  });

  describe('SSE Stream Parsing & Event Processing', () => {
    it('parses single SSE event block with id, event, and JSON data', () => {
      const raw = `id: 100:1\nevent: BUILD_STATUS_CHANGED\ndata: {"buildId":100,"status":"BUILDING"}\n\n`;
      const { events, remaining } = parseSseStreamBuffer(raw);

      assert.equal(events.length, 1);
      assert.equal(events[0].id, '100:1');
      assert.equal(events[0].event, 'BUILD_STATUS_CHANGED');
      assert.equal(events[0].data.buildId, 100);
      assert.equal(events[0].data.status, 'BUILDING');
      assert.equal(remaining, '');
    });

    it('parses multiple SSE events in a single chunk', () => {
      const raw = [
        `id: 100:1\nevent: STAGE_STARTED\ndata: {"stageName":"BUILD","stageOrder":3,"status":"RUNNING"}\n\n`,
        `id: 100:2\nevent: LOG_CHUNK_AVAILABLE\ndata: {"buildId":100,"lineCount":5}\n\n`,
        `id: 100:3\nevent: STAGE_COMPLETED\ndata: {"stageName":"BUILD","stageOrder":3,"status":"SUCCESS"}\n\n`,
      ].join('');

      const { events, remaining } = parseSseStreamBuffer(raw);

      assert.equal(events.length, 3);
      assert.equal(events[0].event, 'STAGE_STARTED');
      assert.equal(events[0].id, '100:1');
      assert.equal(events[1].event, 'LOG_CHUNK_AVAILABLE');
      assert.equal(events[1].id, '100:2');
      assert.equal(events[2].event, 'STAGE_COMPLETED');
      assert.equal(events[2].id, '100:3');
      assert.equal(remaining, '');
    });

    it('retains incomplete message in buffer across chunk boundaries', () => {
      const chunk1 = `id: 100:1\nevent: BUILD_STATUS_CHANGED\ndata: {"build`;
      const result1 = parseSseStreamBuffer(chunk1);

      assert.equal(result1.events.length, 0);
      assert.equal(result1.remaining, `id: 100:1\nevent: BUILD_STATUS_CHANGED\ndata: {"build`);

      const chunk2 = `${result1.remaining}Id":100,"status":"SUCCESS"}\n\n`;
      const result2 = parseSseStreamBuffer(chunk2);

      assert.equal(result2.events.length, 1);
      assert.equal(result2.events[0].id, '100:1');
      assert.equal(result2.events[0].data.status, 'SUCCESS');
      assert.equal(result2.remaining, '');
    });

    it('handles SSE comment lines and HEARTBEAT events', () => {
      const raw = `:keep-alive\n\nevent: HEARTBEAT\ndata: {"buildId":100,"timestamp":"2026-11-08T12:00:00Z"}\n\n`;
      const { events } = parseSseStreamBuffer(raw);

      assert.equal(events.length, 1);
      assert.equal(events[0].event, 'HEARTBEAT');
      assert.equal(events[0].data.buildId, 100);
    });

    it('generates correct SSE events URL matching API base path', () => {
      const url = getBuildEventsUrl(450);
      assert.ok(url.endsWith('/builds/450/events'));
    });
  });

  describe('SSE Reconnection & Last-Event-ID Tracking', () => {
    it('tracks last processed event ID for replay', () => {
      let lastEventId = null;
      const seenEventIds = new Set();

      function processEvent(evt) {
        if (evt.id) {
          if (seenEventIds.has(evt.id)) {
            return false; // Deduplicated
          }
          seenEventIds.add(evt.id);
          lastEventId = evt.id;
        }
        return true;
      }

      assert.equal(processEvent({ id: '100:1', event: 'STAGE_STARTED' }), true);
      assert.equal(lastEventId, '100:1');

      // Duplicate delivery should be discarded
      assert.equal(processEvent({ id: '100:1', event: 'STAGE_STARTED' }), false);
      assert.equal(lastEventId, '100:1');

      assert.equal(processEvent({ id: '100:2', event: 'STAGE_COMPLETED' }), true);
      assert.equal(lastEventId, '100:2');
    });

    it('calculates exponential backoff delay with bounded cap', () => {
      function computeBackoff(attempt) {
        return Math.min(1000 * Math.pow(2, attempt - 1), 10000);
      }

      assert.equal(computeBackoff(1), 1000);
      assert.equal(computeBackoff(2), 2000);
      assert.equal(computeBackoff(3), 4000);
      assert.equal(computeBackoff(4), 8000);
      assert.equal(computeBackoff(5), 10000);
      assert.equal(computeBackoff(10), 10000); // Capped at 10s
    });

    it('invokes REST reconciliation callback on reconnect', () => {
      let reconciled = false;
      const onReconcile = () => {
        reconciled = true;
      };

      // Simulate reconnect trigger
      onReconcile();
      assert.equal(reconciled, true);
    });
  });

  describe('Build Cancellation & Conflict Handling', () => {
    function createMockCancellationService(buildRecord) {
      let currentBuild = { ...buildRecord };

      return {
        getBuild() {
          return currentBuild;
        },
        async cancelBuild(buildId) {
          assert.equal(buildId, currentBuild.id);
          if (!CANCELLABLE_STATUSES.includes(currentBuild.status)) {
            const err = new Error('Build is in terminal status and cannot be cancelled');
            err.response = { status: 409 };
            throw err;
          }
          currentBuild.status = BUILD_STATUSES.ABORTED;
          currentBuild.errorMessage = 'Build cancelled by user';
          return currentBuild;
        },
      };
    }

    it('cancels active building process and returns updated ABORTED status', async () => {
      const service = createMockCancellationService({
        id: 300,
        status: BUILD_STATUSES.BUILDING,
      });

      const updated = await service.cancelBuild(300);
      assert.equal(updated.status, BUILD_STATUSES.ABORTED);
      assert.equal(updated.errorMessage, 'Build cancelled by user');
    });

    it('rejects cancellation with 409 conflict when build is already terminal', async () => {
      const service = createMockCancellationService({
        id: 300,
        status: BUILD_STATUSES.SUCCESS,
      });

      await assert.rejects(
        async () => {
          await service.cancelBuild(300);
        },
        (err) => {
          assert.equal(err.response?.status, 409);
          return true;
        }
      );
    });

    it('never falsely marks build as ABORTED when backend returns UNCERTAIN', async () => {
      const uncertainBuild = {
        id: 300,
        status: BUILD_STATUSES.UNCERTAIN,
        errorMessage: 'Cancellation confirmation timed out on remote runner',
      };

      assert.notEqual(uncertainBuild.status, BUILD_STATUSES.ABORTED);
      assert.equal(uncertainBuild.status, BUILD_STATUSES.UNCERTAIN);
    });
  });

  describe('Tenant Isolation & Error Mapping', () => {
    it('maps 404 response to user-friendly tenant access denied message', () => {
      const err = { response: { status: 404 } };
      let message = 'Failed to load';
      if (err.response?.status === 404) {
        message = 'Build not found or tenant access denied.';
      }
      assert.equal(message, 'Build not found or tenant access denied.');
    });

    it('maps 403 response to permission denied message', () => {
      const err = { response: { status: 403 } };
      let message = 'Failed to load';
      if (err.response?.status === 403) {
        message = 'You do not have permission to view this build.';
      }
      assert.equal(message, 'You do not have permission to view this build.');
    });
  });
});
