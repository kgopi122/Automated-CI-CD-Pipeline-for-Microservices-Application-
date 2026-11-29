import api from './api.js';

/**
 * Direct REST API client for backend PipelineController (/api/pipelines).
 */
export const pipelineApiService = {
  /**
   * Creates a new pipeline via POST /api/pipelines.
   * Supports both basic (repositoryId, name, triggerType) and full configured creation
   * (with githubRepoId internal registration, detected technology, commands, and Docker config).
   * @param {Object} data
   * @returns {Promise<Object>} PipelineResponse
   */
  async createPipeline(data) {
    const response = await api.post('/pipelines', data);
    return response.data;
  },

  /**
   * Retrieves all pipelines for the authenticated user via GET /api/pipelines.
   * @returns {Promise<Array<Object>>} List of PipelineResponse
   */
  async getUserPipelines() {
    const response = await api.get('/pipelines');
    return response.data;
  },

  /**
   * Retrieves a single pipeline by ID via GET /api/pipelines/:id.
   * @param {number} pipelineId
   * @returns {Promise<Object>} PipelineResponse
   */
  async getPipelineById(pipelineId) {
    const response = await api.get(`/pipelines/${pipelineId}`);
    return response.data;
  },

  /**
   * Retrieves pipelines for a specific repository via GET /api/pipelines/repository/:repoId.
   * @param {number} repoId
   * @returns {Promise<Array<Object>>} List of PipelineResponse
   */
  async getPipelinesByRepository(repoId) {
    const response = await api.get(`/pipelines/repository/${repoId}`);
    return response.data;
  },

  /**
   * Updates a pipeline via PUT /api/pipelines/:id.
   * @param {number} pipelineId
   * @param {{ name?: string, triggerType?: string }} data
   * @returns {Promise<Object>} PipelineResponse
   */
  async updatePipeline(pipelineId, { name, triggerType }) {
    const response = await api.put(`/pipelines/${pipelineId}`, { name, triggerType });
    return response.data;
  },

  /**
   * Deletes a pipeline via DELETE /api/pipelines/:id.
   * @param {number} pipelineId
   * @returns {Promise<void>}
   */
  async deletePipeline(pipelineId) {
    await api.delete(`/pipelines/${pipelineId}`);
  },

  async getJenkinsEnvironment() {
    const response = await api.get('/pipelines/jenkins/environment');
    return response.data;
  },

  async validateConfig(fileType, content, executionEnvironment) {
    const response = await api.post('/pipelines/configs/validate', {
      fileType,
      content,
      executionEnvironment,
    });
    return response.data;
  },

  async generateConfig(fileType, detection, dockerfiles) {
    const response = await api.post('/pipelines/configs/generate', {
      fileType,
      detection,
      dockerfiles,
    });
    return response.data;
  },
};

export default pipelineApiService;
