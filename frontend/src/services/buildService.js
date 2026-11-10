import api from './api.js';

export const BUILD_STATUSES = {
  PENDING: 'PENDING',
  TRIGGERING: 'TRIGGERING',
  CANCELLATION_REQUESTED: 'CANCELLATION_REQUESTED',
  QUEUED: 'QUEUED',
  BUILDING: 'BUILDING',
  SUCCESS: 'SUCCESS',
  FAILED: 'FAILED',
  ABORTED: 'ABORTED',
  UNCERTAIN: 'UNCERTAIN',
};

export const STAGE_STATUSES = {
  PENDING: 'PENDING',
  RUNNING: 'RUNNING',
  SUCCESS: 'SUCCESS',
  FAILED: 'FAILED',
  SKIPPED: 'SKIPPED',
};

export const STANDARD_STAGES = [
  'VALIDATION',
  'WORKSPACE_PREPARATION',
  'BUILD',
  'FINALIZATION',
];

export const CANCELLABLE_STATUSES = [
  BUILD_STATUSES.PENDING,
  BUILD_STATUSES.TRIGGERING,
  BUILD_STATUSES.CANCELLATION_REQUESTED,
  BUILD_STATUSES.QUEUED,
  BUILD_STATUSES.BUILDING,
];

export const TERMINAL_STATUSES = [
  BUILD_STATUSES.SUCCESS,
  BUILD_STATUSES.FAILED,
  BUILD_STATUSES.ABORTED,
  BUILD_STATUSES.UNCERTAIN,
];

export const buildService = {
  /**
   * Retrieves paginated build records for the authenticated tenant.
   * @param {Object} options
   * @param {number} [options.page=0]
   * @param {number} [options.size=20]
   * @param {number} [options.repositoryId]
   * @param {number} [options.pipelineId]
   * @param {string} [options.status]
   * @returns {Promise<Object>} PagedBuildResponse
   */
  async listBuilds({ page = 0, size = 20, repositoryId, pipelineId, status } = {}) {
    const params = { page, size };
    if (repositoryId != null) params.repositoryId = repositoryId;
    if (pipelineId != null) params.pipelineId = pipelineId;
    if (status) params.status = status;

    const response = await api.get('/builds', { params });
    return response.data;
  },

  /**
   * Retrieves single build details by ID.
   * @param {number|string} buildId
   * @returns {Promise<Object>} BuildResponse
   */
  async getBuild(buildId) {
    const response = await api.get(`/builds/${buildId}`);
    return response.data;
  },

  /**
   * Retrieves lightweight build status for polling/refresh.
   * @param {number|string} buildId
   * @returns {Promise<Object>} BuildStatusResponse
   */
  async getBuildStatus(buildId) {
    const response = await api.get(`/builds/${buildId}/status`);
    return response.data;
  },

  /**
   * Retrieves ordered execution stages for a build.
   * @param {number|string} buildId
   * @returns {Promise<Array<Object>>} List<BuildStageResponse>
   */
  async getBuildStages(buildId) {
    const response = await api.get(`/builds/${buildId}/stages`);
    return response.data;
  },

  /**
   * Retrieves paginated/offset logs for a build.
   * @param {number|string} buildId
   * @param {number} [byteOffset=0]
   * @param {number} [maxLines=100]
   * @returns {Promise<Object>} BuildLogResponse
   */
  async getBuildLogs(buildId, byteOffset = 0, maxLines = 100) {
    const response = await api.get(`/builds/${buildId}/logs`, {
      params: { byteOffset, maxLines },
    });
    return response.data;
  },

  /**
   * Requests cancellation of an active or pending build.
   * @param {number|string} buildId
   * @returns {Promise<Object>} BuildResponse
   */
  async cancelBuild(buildId) {
    const response = await api.post(`/builds/${buildId}/cancel`);
    return response.data;
  },

  /**
   * Submits a build trigger request to the backend.
   * @param {Object} payload
   * @param {number|string} payload.pipelineId
   * @param {string} [payload.branch]
   * @param {string} [payload.commitHash]
   * @param {string} [payload.commitMessage]
   * @param {string} [payload.commitAuthor]
   * @returns {Promise<Object>} BuildResponse (HTTP 201 Created)
   */
  async triggerBuild(payload) {
    const response = await api.post('/builds/trigger', payload);
    return response.data;
  },

  /**
   * Checks whether a build status permits cancellation.
   * @param {string} status
   * @returns {boolean}
   */
  isCancellable(status) {
    return CANCELLABLE_STATUSES.includes(status);
  },

  /**
   * Checks whether a build status is terminal.
   * @param {string} status
   * @returns {boolean}
   */
  isTerminal(status) {
    return TERMINAL_STATUSES.includes(status);
  },
};

