import api from './api.js';

export const deploymentService = {
  async preflight(buildId) {
    const response = await api.get('/deployments/preflight', { params: { buildId } });
    return response.data;
  },

  async transferImage(buildId, imageTag) {
    const params = imageTag ? { buildId, imageTag } : { buildId };
    const response = await api.post('/deployments/transfer-image', null, { params });
    return response.data;
  },

  async createDeployment(payload) {
    const response = await api.post('/deployments', payload);
    return response.data;
  },

  async listDeployments() {
    const response = await api.get('/deployments');
    return response.data;
  },

  async getDeployment(id) {
    const response = await api.get(`/deployments/${id}`);
    return response.data;
  },

  async approveDeployment(id, comment) {
    const response = await api.post(`/deployments/${id}/approve`, comment ? { comment } : {});
    return response.data;
  },

  async rejectDeployment(id, comment) {
    const response = await api.post(`/deployments/${id}/reject`, comment ? { comment } : {});
    return response.data;
  },

  async stopDeployment(id) {
    const response = await api.post(`/deployments/${id}/stop`);
    return response.data;
  },

  async restartDeployment(id) {
    const response = await api.post(`/deployments/${id}/restart`);
    return response.data;
  },

  async redeployDeployment(id, buildId) {
    const response = await api.post(`/deployments/${id}/redeploy`, buildId ? { buildId } : {});
    return response.data;
  },

  async removeDeployment(id) {
    const response = await api.delete(`/deployments/${id}`);
    return response.data;
  },

  async getDeploymentLogs(id, tail = 300) {
    const response = await api.get(`/deployments/${id}/logs`, { params: { tail } });
    return response.data;
  },

  async getPreviewStatus(id) {
    const response = await api.get(`/deployments/${id}/preview-status`);
    return response.data;
  },
};

export default deploymentService;
