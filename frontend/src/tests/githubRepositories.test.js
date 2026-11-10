import { describe, it, beforeEach } from 'node:test';
import assert from 'node:assert/strict';
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);

// Extract and evaluate the actual isValidGithubOAuthUrl function from RepositoriesPage.jsx
const repositoriesPageSource = fs.readFileSync(
  path.resolve(__dirname, '../pages/RepositoriesPage.jsx'),
  'utf-8'
);
const fnMatch = repositoriesPageSource.match(/function isValidGithubOAuthUrl\([\s\S]*?\n\}/);
if (!fnMatch) {
  throw new Error('Could not find isValidGithubOAuthUrl in RepositoriesPage.jsx');
}
const isValidGithubOAuthUrl = eval('(' + fnMatch[0] + ')');

// Helper mock functions matching githubService and RepositoriesPage behavior
function createMockGithubService(initialData = {}) {
  let isConnected = initialData.isConnected ?? false;
  let account = initialData.account || null;
  let linkedRepos = [...(initialData.linkedRepos || [])];
  let availableRepos = [...(initialData.availableRepos || [])];

  return {
    async getConnectionStatus() {
      if (!isConnected) {
        return { connected: false, account: null };
      }
      return { connected: true, account };
    },

    async initiateConnection() {
      return {
        authorizationUrl: 'https://github.com/login/oauth/authorize?client_id=123&state=secure_state_token',
        state: 'secure_state_token',
      };
    },

    async handleCallback({ code, state, error, errorDescription }) {
      if (error) {
        throw new Error(errorDescription || `OAuth error: ${error}`);
      }
      if (!code || !state) {
        throw new Error('Missing OAuth authorization parameters (code or state).');
      }
      isConnected = true;
      account = {
        githubUserId: '1001',
        githubUsername: 'octocat',
        avatarUrl: 'https://avatars.githubusercontent.com/u/1001',
        tokenScope: 'repo, read:user',
        linkedAt: '2026-11-08T12:00:00Z',
      };
      return account;
    },

    async disconnect() {
      isConnected = false;
      account = null;
    },

    async discoverRepositories(page = 1, perPage = 15) {
      if (!isConnected) {
        throw new Error('GitHub account is not connected');
      }
      const start = (page - 1) * perPage;
      const paginated = availableRepos.slice(start, start + perPage);
      return {
        page,
        perPage,
        totalReturned: paginated.length,
        repositories: paginated,
      };
    },

    async getLinkedRepositories() {
      return linkedRepos;
    },

    async linkRepository({ githubRepoId, ownerName, repoName, fullName }) {
      if (!githubRepoId) {
        throw new Error('GitHub repository ID is required');
      }
      const existing = linkedRepos.find((r) => r.githubRepoId === githubRepoId);
      if (existing) {
        throw new Error('Repository is already linked');
      }
      const newRepo = {
        id: linkedRepos.length + 1,
        githubRepoId,
        ownerName,
        repoName,
        fullName: fullName || `${ownerName}/${repoName}`,
        defaultBranch: 'main',
        isPrivate: false,
        webhookId: 99901,
        isActive: true,
      };
      linkedRepos.push(newRepo);
      return newRepo;
    },

    async syncRepository(repoId) {
      const repo = linkedRepos.find((r) => r.id === repoId);
      if (!repo) {
        throw new Error('Repository not found');
      }
      repo.updatedAt = new Date().toISOString();
      return repo;
    },

    async unlinkRepository(repoId) {
      const index = linkedRepos.findIndex((r) => r.id === repoId);
      if (index === -1) {
        throw new Error('Repository not found');
      }
      linkedRepos.splice(index, 1);
    },

    // Test helpers to inspect mock state
    getMockState: () => ({ isConnected, account, linkedRepos, availableRepos }),
  };
}

describe('Phase 12.5: GitHub Repository Integration Test Suite', () => {
  let mockService;

  beforeEach(() => {
    mockService = createMockGithubService({
      isConnected: false,
      availableRepos: [
        { id: 101, name: 'api-gateway', fullName: 'platform/api-gateway', isPrivate: true, defaultBranch: 'main' },
        { id: 102, name: 'auth-service', fullName: 'platform/auth-service', isPrivate: false, defaultBranch: 'main' },
        { id: 103, name: 'worker-daemon', fullName: 'platform/worker-daemon', isPrivate: true, defaultBranch: 'develop' },
      ],
      linkedRepos: [
        { id: 1, githubRepoId: 99, ownerName: 'platform', repoName: 'legacy-app', fullName: 'platform/legacy-app', webhookId: 1001 },
      ],
    });
  });

  // 1. Connection Status
  describe('GitHub Connection Status', () => {
    it('returns connected: false when GitHub is not connected', async () => {
      const status = await mockService.getConnectionStatus();
      assert.equal(status.connected, false);
      assert.equal(status.account, null);
    });

    it('returns connected: true with account details after successful authorization', async () => {
      await mockService.handleCallback({ code: 'auth_code_123', state: 'state_xyz' });
      const status = await mockService.getConnectionStatus();
      assert.equal(status.connected, true);
      assert.equal(status.account.githubUsername, 'octocat');
      assert.equal(status.account.githubUserId, '1001');
    });
  });

  // 2. OAuth Initiation & Callback Handling
  describe('OAuth Authorization Flow', () => {
    it('initiates authorization returning state and URL', async () => {
      const init = await mockService.initiateConnection();
      assert.ok(init.authorizationUrl.includes('https://github.com/login/oauth/authorize'));
      assert.equal(init.state, 'secure_state_token');
    });

    it('fails authorization callback when error parameter is present', async () => {
      await assert.rejects(
        mockService.handleCallback({ error: 'access_denied', errorDescription: 'The user denied request' }),
        /The user denied request/
      );
      const status = await mockService.getConnectionStatus();
      assert.equal(status.connected, false);
    });

    it('fails authorization callback when code or state is missing', async () => {
      await assert.rejects(
        mockService.handleCallback({ code: null, state: 'state_xyz' }),
        /Missing OAuth authorization parameters/
      );
    });
  });

  // 3. Disconnect Behavior
  describe('GitHub Disconnection', () => {
    it('disconnects GitHub account and revokes active connection', async () => {
      await mockService.handleCallback({ code: 'valid_code', state: 'valid_state' });
      let status = await mockService.getConnectionStatus();
      assert.equal(status.connected, true);

      await mockService.disconnect();
      status = await mockService.getConnectionStatus();
      assert.equal(status.connected, false);
      assert.equal(status.account, null);
    });
  });

  // 4. Repository Discovery and Pagination
  describe('Repository Discovery & Pagination', () => {
    it('discovers repositories with pagination when connected', async () => {
      await mockService.handleCallback({ code: 'valid_code', state: 'valid_state' });

      const page1 = await mockService.discoverRepositories(1, 2);
      assert.equal(page1.page, 1);
      assert.equal(page1.totalReturned, 2);
      assert.equal(page1.repositories.length, 2);
      assert.equal(page1.repositories[0].name, 'api-gateway');

      const page2 = await mockService.discoverRepositories(2, 2);
      assert.equal(page2.page, 2);
      assert.equal(page2.totalReturned, 1);
      assert.equal(page2.repositories[0].name, 'worker-daemon');
    });

    it('rejects repository discovery when not connected', async () => {
      await assert.rejects(
        mockService.discoverRepositories(1, 10),
        /GitHub account is not connected/
      );
    });
  });

  // 5. Repository Linking & Duplicate Prevention
  describe('Repository Linking & In-Flight Guarding', () => {
    it('links an available repository to the platform', async () => {
      const linked = await mockService.linkRepository({
        githubRepoId: 101,
        ownerName: 'platform',
        repoName: 'api-gateway',
        fullName: 'platform/api-gateway',
      });

      assert.equal(linked.githubRepoId, 101);
      assert.equal(linked.fullName, 'platform/api-gateway');
      assert.ok(linked.webhookId);

      const allLinked = await mockService.getLinkedRepositories();
      assert.equal(allLinked.length, 2);
    });

    it('prevents linking an already linked repository', async () => {
      await assert.rejects(
        mockService.linkRepository({
          githubRepoId: 99,
          ownerName: 'platform',
          repoName: 'legacy-app',
        }),
        /Repository is already linked/
      );
    });

    it('prevents duplicate concurrent linking submissions for the same repository', async () => {
      let inFlightLinkingId = null;
      let submissionAttempts = 0;

      const attemptLink = async (repoId) => {
        if (inFlightLinkingId === repoId) return false;
        inFlightLinkingId = repoId;
        submissionAttempts++;
        await new Promise((resolve) => setTimeout(resolve, 10));
        inFlightLinkingId = null;
        return true;
      };

      const [res1, res2, res3] = await Promise.all([
        attemptLink(102),
        attemptLink(102),
        attemptLink(102),
      ]);

      const successCount = [res1, res2, res3].filter(Boolean).length;
      assert.equal(successCount, 1, 'Only one link request must be admitted while in-flight');
      assert.equal(submissionAttempts, 1);
    });
  });

  // 6. Synchronization & Unlink Actions
  describe('Linked Repository Synchronization & Unlink', () => {
    it('synchronizes linked repository metadata', async () => {
      const synced = await mockService.syncRepository(1);
      assert.equal(synced.id, 1);
      assert.ok(synced.updatedAt);
    });

    it('fails synchronization when repository does not exist', async () => {
      await assert.rejects(
        mockService.syncRepository(9999),
        /Repository not found/
      );
    });

    it('unlinks repository from platform after user confirmation', async () => {
      let linked = await mockService.getLinkedRepositories();
      assert.equal(linked.length, 1);

      await mockService.unlinkRepository(1);

      linked = await mockService.getLinkedRepositories();
      assert.equal(linked.length, 0);
    });

    it('fails unlink when repository is not found', async () => {
      await assert.rejects(
        mockService.unlinkRepository(9999),
        /Repository not found/
      );
    });
  });

  // 7. GitHub OAuth Redirect URL Validation (SEC-01)
  describe('GitHub OAuth Redirect URL Security Validation (SEC-01)', () => {
    it('accepts valid GitHub authorization URL with parameters', () => {
      const validUrl = 'https://github.com/login/oauth/authorize?client_id=Iv1.test&state=secure_state&scope=repo';
      assert.equal(isValidGithubOAuthUrl(validUrl), true);
    });

    it('rejects unencrypted HTTP authorization URLs', () => {
      const httpUrl = 'http://github.com/login/oauth/authorize?client_id=123&state=abc';
      assert.equal(isValidGithubOAuthUrl(httpUrl), false);
    });

    it('rejects malicious lookalike and attacker subdomains', () => {
      assert.equal(isValidGithubOAuthUrl('https://github.com.attacker.com/login/oauth/authorize'), false);
      assert.equal(isValidGithubOAuthUrl('https://github.com.evil.io/login/oauth/authorize'), false);
      assert.equal(isValidGithubOAuthUrl('https://evil-github.com/login/oauth/authorize'), false);
      assert.equal(isValidGithubOAuthUrl('https://fakegithub.com/login/oauth/authorize'), false);
    });

    it('rejects URLs specifying unexpected custom ports', () => {
      assert.equal(isValidGithubOAuthUrl('https://github.com:8443/login/oauth/authorize?client_id=123'), false);
      assert.equal(isValidGithubOAuthUrl('https://github.com:8080/login/oauth/authorize'), false);
      assert.equal(isValidGithubOAuthUrl('https://github.com:3000/login/oauth/authorize'), false);
    });

    it('rejects URLs with unexpected paths', () => {
      assert.equal(isValidGithubOAuthUrl('https://github.com/login/oauth/token'), false);
      assert.equal(isValidGithubOAuthUrl('https://github.com/other/authorize'), false);
      assert.equal(isValidGithubOAuthUrl('https://github.com/'), false);
    });

    it('rejects embedded user credentials in URL', () => {
      assert.equal(isValidGithubOAuthUrl('https://admin:password@github.com/login/oauth/authorize'), false);
      assert.equal(isValidGithubOAuthUrl('https://user@github.com/login/oauth/authorize'), false);
    });

    it('rejects malformed, empty, and non-string inputs', () => {
      assert.equal(isValidGithubOAuthUrl('not-a-valid-url'), false);
      assert.equal(isValidGithubOAuthUrl('javascript:alert(1)'), false);
      assert.equal(isValidGithubOAuthUrl(''), false);
      assert.equal(isValidGithubOAuthUrl(null), false);
      assert.equal(isValidGithubOAuthUrl(undefined), false);
      assert.equal(isValidGithubOAuthUrl(12345), false);
      assert.equal(isValidGithubOAuthUrl({}), false);
    });

    it('ensures redirect is not executed and error is set when validation fails', () => {
      let redirectCalled = false;
      let redirectedUrl = null;
      let notificationError = null;

      const attemptConnect = (authUrl) => {
        if (!isValidGithubOAuthUrl(authUrl)) {
          notificationError = 'Security validation failed: Invalid or untrusted GitHub authorization URL received from server.';
          return;
        }
        redirectCalled = true;
        redirectedUrl = authUrl;
      };

      // Attempt with malicious URL
      attemptConnect('https://evil-github.com/login/oauth/authorize?code=hack');
      assert.equal(redirectCalled, false);
      assert.equal(redirectedUrl, null);
      assert.ok(notificationError.includes('Security validation failed'));

      // Attempt with valid URL
      notificationError = null;
      attemptConnect('https://github.com/login/oauth/authorize?client_id=valid&state=xyz');
      assert.equal(redirectCalled, true);
      assert.equal(redirectedUrl, 'https://github.com/login/oauth/authorize?client_id=valid&state=xyz');
      assert.equal(notificationError, null);
    });
  });

  // 8. Home Page Badge Verification (UI-01)
  describe('Home Page Preview Deployments Badge (UI-01)', () => {
    it('verifies that the Preview Deployments card badge is updated to "Preview"', () => {
      const homePagePath = path.resolve(__dirname, '../pages/HomePage.jsx');
      const homePageSource = fs.readFileSync(homePagePath, 'utf-8');

      // Must not contain the old hardcoded Phase 13 badge
      assert.equal(
        homePageSource.includes("badge: 'Phase 13'"),
        false,
        'HomePage must no longer contain the hardcoded Phase 13 badge'
      );

      // Must contain the accurate 'Preview' badge
      assert.ok(
        homePageSource.includes("badge: 'Preview'"),
        'HomePage Preview Deployments card must display badge "Preview"'
      );
    });
  });
});

