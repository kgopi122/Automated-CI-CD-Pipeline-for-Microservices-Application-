import api from './api.js';

export const githubService = {
  /**
   * Retrieves GitHub connection status for the authenticated user.
   * Resolves with { connected: false, account: null } when HTTP 404 is returned.
   */
  async getConnectionStatus() {
    try {
      const response = await api.get('/auth/github/status');
      return { connected: true, account: response.data };
    } catch (err) {
      if (err.response && err.response.status === 404) {
        return { connected: false, account: null };
      }
      throw err;
    }
  },

  /**
   * Initiates GitHub OAuth authorization flow by requesting state and auth URL.
   */
  async initiateConnection() {
    const response = await api.get('/auth/github/connect');
    return response.data; // { authorizationUrl, state }
  },

  /**
   * Consumes OAuth callback code and state to finalize GitHub account linkage.
   */
  async handleCallback({ code, state, error, errorDescription }) {
    const response = await api.post('/auth/github/callback', {
      code,
      state,
      error,
      errorDescription,
    });
    return response.data; // ConnectedGithubAccountResponse
  },

  /**
   * Disconnects the user's GitHub account and revokes stored credentials.
   */
  async disconnect() {
    await api.delete('/auth/github/disconnect');
  },

  /**
   * Discovers accessible GitHub repositories with pagination.
   */
  async discoverRepositories(page = 1, perPage = 30) {
    const response = await api.get('/github/repositories', {
      params: { page, per_page: perPage },
    });
    return response.data; // GithubRepoPageResponse: { page, perPage, totalReturned, repositories }
  },

  /**
   * Retrieves repositories already linked to the authenticated user on the platform.
   */
  async getLinkedRepositories() {
    const response = await api.get('/github/repositories/linked');
    return response.data; // List<Repository>
  },

  /**
   * Links a GitHub repository to the platform for continuous integration.
   */
  async linkRepository({ githubRepoId, ownerName, repoName, fullName }) {
    const response = await api.post('/github/repositories/link', {
      githubRepoId,
      ownerName,
      repoName,
      fullName,
    });
    return response.data; // Repository
  },

  /**
   * Synchronizes repository metadata and updates webhooks.
   */
  async syncRepository(repoId) {
    const response = await api.post(`/github/repositories/${repoId}/sync`);
    return response.data; // Repository
  },

  /**
   * Unlinks a repository from the platform.
   */
  async unlinkRepository(repoId) {
    await api.delete(`/github/repositories/${repoId}`);
  },

  /**
   * Lists branches for a GitHub repository.
   */
  async getRepositoryBranches(githubRepoId) {
    const response = await api.get(`/github/repositories/${githubRepoId}/branches`);
    return response.data; // List<String>
  },

  /**
   * Inspects repository files and detects technology stack & suggested commands.
   */
  async detectProjectStack(githubRepoId, branch) {
    const response = await api.get(`/github/repositories/${githubRepoId}/detect-stack`, {
      params: branch ? { branch } : undefined,
    });
    return response.data; // ProjectDetectionResponse
  },
};

export default githubService;

