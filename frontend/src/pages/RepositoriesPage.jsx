import { useState, useEffect, useCallback } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  GitBranch,
  Github,
  CheckCircle2,
  AlertCircle,
  RefreshCw,
  Trash2,
  Lock,
  Globe,
  ExternalLink,
  ChevronLeft,
  ChevronRight,
  ShieldAlert,
  Search,
  PlayCircle,
} from 'lucide-react';
import { githubService } from '../services/githubService.js';
import { pipelineApiService } from '../services/pipelineApiService.js';
import CreatePipelineModal from '../components/pipelines/CreatePipelineModal.jsx';

/**
 * Validates a GitHub OAuth authorization URL against strict security criteria (SEC-01):
 * - Must be a valid, parseable URL.
 * - Scheme must be strictly 'https:'.
 * - Hostname must be strictly 'github.com'.
 * - Pathname must be strictly '/login/oauth/authorize'.
 * - Must not contain an unexpected custom port (port must be empty).
 * - Must not contain embedded credentials (username and password must be empty).
 *
 * @param {string} urlString
 * @returns {boolean}
 */
function isValidGithubOAuthUrl(urlString) {
  if (!urlString || typeof urlString !== 'string') {
    return false;
  }
  try {
    const parsed = new URL(urlString.trim());
    return (
      parsed.protocol === 'https:' &&
      parsed.hostname === 'github.com' &&
      parsed.pathname === '/login/oauth/authorize' &&
      parsed.port === '' &&
      parsed.username === '' &&
      parsed.password === ''
    );
  } catch {
    return false;
  }
}

export default function RepositoriesPage() {
  const navigate = useNavigate();

  // Connection state
  const [connection, setConnection] = useState({ connected: false, account: null });
  const [loadingConnection, setLoadingConnection] = useState(true);

  // Tab state: 'linked' | 'available'
  const [activeTab, setActiveTab] = useState('linked');

  // Linked Repositories state
  const [linkedRepos, setLinkedRepos] = useState([]);
  const [userPipelines, setUserPipelines] = useState([]);
  const [loadingLinked, setLoadingLinked] = useState(true);
  const [syncingRepoId, setSyncingRepoId] = useState(null);
  const [unlinkingRepo, setUnlinkingRepo] = useState(null);

  // Create Pipeline Modal state
  const [pipelineModalRepo, setPipelineModalRepo] = useState(null);

  // Available Repositories state
  const [availableRepos, setAvailableRepos] = useState([]);
  const [loadingAvailable, setLoadingAvailable] = useState(false);
  const [page, setPage] = useState(1);
  const [totalReturned, setTotalReturned] = useState(0);

  // Search & Filter state
  const [searchQuery, setSearchQuery] = useState('');
  const [visibilityFilter, setVisibilityFilter] = useState('all'); // 'all' | 'public' | 'private'

  // General Notification & Confirmation Modal
  const [disconnectModalOpen, setDisconnectModalOpen] = useState(false);
  const [notification, setNotification] = useState(null); // { type: 'success' | 'error', message: string }

  // 1. Fetch connection status
  const loadConnectionStatus = useCallback(async () => {
    try {
      const status = await githubService.getConnectionStatus();
      setConnection(status);
    } catch {
      setConnection({ connected: false, account: null });
    } finally {
      setLoadingConnection(false);
    }
  }, []);

  // 2. Fetch linked repositories & configured pipelines
  const loadLinkedRepositories = useCallback(async () => {
    setLoadingLinked(true);
    try {
      const [reposData, pipelinesData] = await Promise.all([
        githubService.getLinkedRepositories(),
        pipelineApiService.getUserPipelines().catch(() => []),
      ]);
      setLinkedRepos(reposData || []);
      setUserPipelines(pipelinesData || []);
    } catch (err) {
      setNotification({
        type: 'error',
        message: err.response?.data?.message || 'Failed to load linked repositories.',
      });
    } finally {
      setLoadingLinked(false);
    }
  }, []);

  const handlePipelineCreated = async ({ pipeline, build, triggerWarning }) => {
    await loadLinkedRepositories();
    if (build?.id) {
      navigate(`/builds/${build.id}`);
      return;
    }
    if (triggerWarning) {
      setNotification({
        type: 'success',
        message: `Pipeline "${pipeline.name}" created. Execution notice: ${triggerWarning}`,
      });
    } else {
      setNotification({
        type: 'success',
        message: `CI/CD Pipeline "${pipeline.name}" created and ready.`,
      });
    }
  };

  // 3. Fetch available repositories
  const loadAvailableRepositories = useCallback(async (targetPage = 1) => {
    setLoadingAvailable(true);
    try {
      const response = await githubService.discoverRepositories(targetPage, 15);
      setAvailableRepos(response.repositories || []);
      setTotalReturned(response.totalReturned || response.repositories?.length || 0);
      setPage(targetPage);
      if (response.oauthTokenExpired && response.warning) {
        setNotification({
          type: 'error',
          message: response.warning,
        });
      }
    } catch (err) {
      const msg = err.response?.data?.message || 'Failed to discover GitHub repositories.';
      if (!msg.includes('GitHub App Private Key is not configured')) {
        setNotification({
          type: 'error',
          message: msg,
        });
      }
    } finally {
      setLoadingAvailable(false);
    }
  }, []);

  useEffect(() => {
    loadConnectionStatus();
    loadLinkedRepositories();
  }, [loadConnectionStatus, loadLinkedRepositories]);

  // Resume CreatePipelineModal after GitHub OAuth reconnect
  useEffect(() => {
    try {
      const pendingRaw = sessionStorage.getItem('cicd_pending_pipeline_repo');
      if (pendingRaw) {
        sessionStorage.removeItem('cicd_pending_pipeline_repo');
        const pending = JSON.parse(pendingRaw);
        if (pending?.repository) {
          setPipelineModalRepo({
            ...pending.repository,
            defaultBranch: pending.selectedBranch || pending.repository.defaultBranch || 'main',
          });
        }
      }
    } catch {
      // ignore malformed session storage
    }
  }, []);

  // Load available repos when switching to 'available' tab
  useEffect(() => {
    if (activeTab === 'available' && connection.connected) {
      loadAvailableRepositories(1);
    }
  }, [activeTab, connection.connected, loadAvailableRepositories]);

  // Handle Connect GitHub Flow
  const handleConnectGithub = async () => {
    try {
      const { authorizationUrl } = await githubService.initiateConnection();
      if (!isValidGithubOAuthUrl(authorizationUrl)) {
        setNotification({
          type: 'error',
          message: 'Security validation failed: Invalid or untrusted GitHub authorization URL received from server.',
        });
        return;
      }
      window.location.href = authorizationUrl;
    } catch (err) {
      setNotification({
        type: 'error',
        message: err.response?.data?.message || 'Failed to initiate GitHub authorization.',
      });
    }
  };

  // Handle Disconnect GitHub Flow
  const handleConfirmDisconnect = async () => {
    try {
      await githubService.disconnect();
      setDisconnectModalOpen(false);
      setNotification({ type: 'success', message: 'GitHub account successfully disconnected.' });
      setConnection({ connected: false, account: null });
      setAvailableRepos([]);
      setActiveTab('linked');
    } catch (err) {
      setNotification({
        type: 'error',
        message: err.response?.data?.message || 'Failed to disconnect GitHub account.',
      });
    }
  };

  // Handle Sync Repository
  const handleSyncRepo = async (repoId) => {
    if (syncingRepoId) return;
    setSyncingRepoId(repoId);
    setNotification(null);

    try {
      await githubService.syncRepository(repoId);
      setNotification({ type: 'success', message: 'Repository metadata synchronized.' });
      await loadLinkedRepositories();
    } catch (err) {
      setNotification({
        type: 'error',
        message: err.response?.data?.message || 'Failed to sync repository.',
      });
    } finally {
      setSyncingRepoId(null);
    }
  };

  // Handle Unlink Repository
  const handleConfirmUnlink = async () => {
    if (!unlinkingRepo) return;
    try {
      await githubService.unlinkRepository(unlinkingRepo.id);
      setNotification({
        type: 'success',
        message: `Repository ${unlinkingRepo.fullName} was unlinked.`,
      });
      setUnlinkingRepo(null);
      await loadLinkedRepositories();
    } catch (err) {
      setNotification({
        type: 'error',
        message: err.response?.data?.message || 'Failed to unlink repository.',
      });
    }
  };

  const isRepoLinked = (githubRepoId) => {
    return linkedRepos.some((r) => String(r.githubRepoId) === String(githubRepoId));
  };

  // Filtered available repositories by search query and visibility
  const filteredAvailableRepos = availableRepos.filter((repo) => {
    const nameMatch = !searchQuery.trim() ||
      (repo.fullName || repo.name || '').toLowerCase().includes(searchQuery.toLowerCase().trim()) ||
      (repo.description || '').toLowerCase().includes(searchQuery.toLowerCase().trim());
    const visibilityMatch =
      visibilityFilter === 'all' ||
      (visibilityFilter === 'private' && repo.isPrivate) ||
      (visibilityFilter === 'public' && !repo.isPrivate);
    return nameMatch && visibilityMatch;
  });

  return (
    <div style={{ maxWidth: '1100px', margin: '0 auto', fontFamily: 'sans-serif' }}>
      {/* Page Header */}
      <div style={{ marginBottom: '1.5rem' }}>
        <h1 style={{ fontSize: '1.5rem', fontWeight: 600, color: '#0f172a', margin: '0 0 0.375rem 0' }}>
          Repository Management
        </h1>
        <p style={{ color: '#64748b', fontSize: '0.875rem', margin: 0 }}>
          Connect your GitHub account, manage active webhook links, and track platform repositories.
        </p>
      </div>

      {/* Global Notification Banner */}
      {notification && (
        <div
          role="alert"
          style={{
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'space-between',
            padding: '0.75rem 1rem',
            borderRadius: '6px',
            marginBottom: '1.5rem',
            backgroundColor: notification.type === 'error' ? '#fef2f2' : '#ecfdf5',
            border: `1px solid ${notification.type === 'error' ? '#fecaca' : '#a7f3d0'}`,
            color: notification.type === 'error' ? '#991b1b' : '#065f46',
            fontSize: '0.875rem',
          }}
        >
          <div style={{ display: 'flex', alignItems: 'center', gap: '0.5rem' }}>
            {notification.type === 'error' ? <AlertCircle size={18} /> : <CheckCircle2 size={18} />}
            <span>{notification.message}</span>
          </div>
          <button
            type="button"
            onClick={() => setNotification(null)}
            style={{ background: 'none', border: 'none', cursor: 'pointer', color: 'inherit', fontWeight: 600 }}
          >
            &times;
          </button>
        </div>
      )}

      {/* GitHub Connection Card */}
      <div style={{
        backgroundColor: '#ffffff',
        border: '1px solid #e2e8f0',
        borderRadius: '8px',
        padding: '1.25rem 1.5rem',
        marginBottom: '1.5rem',
        boxShadow: '0 1px 3px 0 rgba(0, 0, 0, 0.05)',
      }}>
        {loadingConnection ? (
          <div style={{ color: '#64748b', fontSize: '0.875rem' }}>Checking GitHub connection status...</div>
        ) : connection.connected ? (
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', flexWrap: 'wrap', gap: '1rem' }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: '1rem' }}>
              <div style={{
                width: '44px',
                height: '44px',
                borderRadius: '50%',
                overflow: 'hidden',
                backgroundColor: '#f1f5f9',
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'center',
              }}>
                {connection.account?.avatarUrl ? (
                  <img
                    src={connection.account.avatarUrl}
                    alt={connection.account.githubUsername}
                    style={{ width: '100%', height: '100%', objectFit: 'cover' }}
                  />
                ) : (
                  <Github size={24} color="#334155" />
                )}
              </div>
              <div>
                <div style={{ display: 'flex', alignItems: 'center', gap: '0.5rem' }}>
                  <span style={{ fontWeight: 600, fontSize: '0.9375rem', color: '#0f172a' }}>
                    {connection.account?.githubUsername}
                  </span>
                  <span style={{
                    display: 'inline-flex',
                    alignItems: 'center',
                    gap: '0.25rem',
                    fontSize: '0.6875rem',
                    fontWeight: 600,
                    padding: '0.15rem 0.5rem',
                    backgroundColor: '#ecfdf5',
                    color: '#065f46',
                    borderRadius: '9999px',
                    border: '1px solid #a7f3d0',
                  }}>
                    <CheckCircle2 size={12} />
                    Connected
                  </span>
                  <span style={{
                    display: 'inline-flex',
                    alignItems: 'center',
                    gap: '0.25rem',
                    fontSize: '0.6875rem',
                    fontWeight: 500,
                    padding: '0.15rem 0.5rem',
                    backgroundColor: '#eff6ff',
                    color: '#1d4ed8',
                    borderRadius: '9999px',
                    border: '1px solid #bfdbfe',
                  }}>
                    OAuth Active
                  </span>
                </div>
                <div style={{ fontSize: '0.75rem', color: '#64748b', marginTop: '0.125rem' }}>
                  Scopes: {connection.account?.tokenScope || 'repo, read:user'}
                </div>
              </div>
            </div>

            <button
              type="button"
              onClick={() => setDisconnectModalOpen(true)}
              style={{
                padding: '0.5rem 0.875rem',
                backgroundColor: '#ffffff',
                border: '1px solid #fecaca',
                color: '#dc2626',
                borderRadius: '6px',
                fontSize: '0.8125rem',
                fontWeight: 500,
                cursor: 'pointer',
              }}
            >
              Disconnect GitHub
            </button>
          </div>
        ) : (
          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', flexWrap: 'wrap', gap: '1rem' }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: '0.875rem' }}>
              <div style={{
                width: '42px',
                height: '42px',
                borderRadius: '8px',
                backgroundColor: '#f1f5f9',
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'center',
                color: '#334155',
              }}>
                <Github size={24} />
              </div>
              <div>
                <div style={{ fontWeight: 600, fontSize: '0.9375rem', color: '#0f172a' }}>
                  Connect your GitHub Account
                </div>
                <div style={{ fontSize: '0.8125rem', color: '#64748b' }}>
                  Authorizing GitHub enables discovery of your personal and organization repositories.
                </div>
              </div>
            </div>

            <button
              type="button"
              onClick={handleConnectGithub}
              style={{
                display: 'inline-flex',
                alignItems: 'center',
                gap: '0.5rem',
                padding: '0.5625rem 1rem',
                backgroundColor: '#24292f',
                color: '#ffffff',
                border: 'none',
                borderRadius: '6px',
                fontSize: '0.875rem',
                fontWeight: 500,
                cursor: 'pointer',
              }}
            >
              <Github size={16} />
              <span>Connect GitHub</span>
            </button>
          </div>
        )}
      </div>

      {/* Tabs Header */}
      <div style={{
        display: 'flex',
        gap: '0.5rem',
        borderBottom: '1px solid #e2e8f0',
        marginBottom: '1.5rem',
      }}>
        <button
          type="button"
          onClick={() => setActiveTab('linked')}
          style={{
            padding: '0.625rem 1rem',
            fontSize: '0.875rem',
            fontWeight: activeTab === 'linked' ? 600 : 500,
            color: activeTab === 'linked' ? '#0284c7' : '#64748b',
            background: 'none',
            border: 'none',
            borderBottom: activeTab === 'linked' ? '2px solid #0284c7' : '2px solid transparent',
            cursor: 'pointer',
            display: 'flex',
            alignItems: 'center',
            gap: '0.5rem',
          }}
        >
          <span>Linked Repositories</span>
          <span style={{
            backgroundColor: activeTab === 'linked' ? '#e0f2fe' : '#f1f5f9',
            color: activeTab === 'linked' ? '#0369a1' : '#64748b',
            borderRadius: '9999px',
            fontSize: '0.75rem',
            padding: '0.1rem 0.5rem',
            fontWeight: 600,
          }}>
            {linkedRepos.length}
          </span>
        </button>

        <button
          type="button"
          onClick={() => setActiveTab('available')}
          style={{
            padding: '0.625rem 1rem',
            fontSize: '0.875rem',
            fontWeight: activeTab === 'available' ? 600 : 500,
            color: activeTab === 'available' ? '#0284c7' : '#64748b',
            background: 'none',
            border: 'none',
            borderBottom: activeTab === 'available' ? '2px solid #0284c7' : '2px solid transparent',
            cursor: 'pointer',
          }}
        >
          Available Repositories (GitHub)
        </button>
      </div>

      {/* Tab 1: Linked Repositories Content */}
      {activeTab === 'linked' && (
        <div>
          {loadingLinked ? (
            <div style={{ textAlign: 'center', padding: '3rem', color: '#64748b' }}>
              Loading platform repositories...
            </div>
          ) : linkedRepos.length === 0 ? (
            <div style={{
              backgroundColor: '#ffffff',
              border: '1px solid #e2e8f0',
              borderRadius: '8px',
              padding: '3rem 2rem',
              textAlign: 'center',
            }}>
              <GitBranch size={36} color="#94a3b8" style={{ marginBottom: '0.75rem' }} />
              <h3 style={{ fontSize: '1.125rem', fontWeight: 600, color: '#0f172a', margin: '0 0 0.5rem 0' }}>
                No Repositories Linked
              </h3>
              <p style={{ color: '#64748b', fontSize: '0.875rem', maxWidth: '420px', margin: '0 auto 1.5rem auto' }}>
                {connection.connected
                  ? 'Switch to the "Available Repositories" tab to import your GitHub repositories.'
                  : 'Connect your GitHub account above to discover and link your repositories.'}
              </p>
              {connection.connected && (
                <button
                  type="button"
                  onClick={() => setActiveTab('available')}
                  style={{
                    padding: '0.5625rem 1.125rem',
                    backgroundColor: '#0284c7',
                    color: '#ffffff',
                    border: 'none',
                    borderRadius: '6px',
                    fontSize: '0.875rem',
                    fontWeight: 500,
                    cursor: 'pointer',
                  }}
                >
                  Discover Repositories
                </button>
              )}
            </div>
          ) : (
            <div style={{ display: 'flex', flexDirection: 'column', gap: '0.75rem' }}>
              {linkedRepos.map((repo) => (
                <div
                  key={repo.id}
                  style={{
                    backgroundColor: '#ffffff',
                    border: '1px solid #e2e8f0',
                    borderRadius: '8px',
                    padding: '1.25rem 1.5rem',
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    flexWrap: 'wrap',
                    gap: '1rem',
                  }}
                >
                  <div>
                    <div style={{ display: 'flex', alignItems: 'center', gap: '0.625rem', marginBottom: '0.375rem' }}>
                      <span style={{ fontWeight: 600, fontSize: '1rem', color: '#0f172a' }}>
                        {repo.fullName}
                      </span>
                      <span style={{
                        display: 'inline-flex',
                        alignItems: 'center',
                        gap: '0.25rem',
                        fontSize: '0.6875rem',
                        fontWeight: 600,
                        padding: '0.15rem 0.5rem',
                        borderRadius: '4px',
                        backgroundColor: repo.isPrivate ? '#fef2f2' : '#f1f5f9',
                        color: repo.isPrivate ? '#991b1b' : '#475569',
                      }}>
                        {repo.isPrivate ? <Lock size={11} /> : <Globe size={11} />}
                        {repo.isPrivate ? 'Private' : 'Public'}
                      </span>
                    </div>

                    <div style={{ display: 'flex', alignItems: 'center', gap: '1rem', fontSize: '0.8125rem', color: '#64748b', flexWrap: 'wrap' }}>
                      <span>Branch: <strong>{repo.defaultBranch || 'main'}</strong></span>
                      <span>&bull;</span>
                      <span>
                        Pipelines: <strong>{userPipelines.filter((p) => String(p.repositoryId) === String(repo.id)).length}</strong>
                      </span>
                      <span>&bull;</span>
                      <span style={{
                        color: repo.webhookId ? '#059669' : '#d97706',
                        display: 'inline-flex',
                        alignItems: 'center',
                        gap: '0.25rem',
                      }}>
                        <CheckCircle2 size={13} />
                        {repo.webhookId ? 'Webhook Active' : 'Webhook Pending'}
                      </span>
                    </div>
                  </div>

                  <div style={{ display: 'flex', alignItems: 'center', gap: '0.5rem', flexWrap: 'wrap' }}>
                    <button
                      type="button"
                      onClick={() => setPipelineModalRepo(repo)}
                      style={{
                        display: 'inline-flex',
                        alignItems: 'center',
                        gap: '0.375rem',
                        padding: '0.4375rem 0.875rem',
                        backgroundColor: '#0284c7',
                        border: 'none',
                        borderRadius: '6px',
                        fontSize: '0.8125rem',
                        color: '#ffffff',
                        fontWeight: 500,
                        cursor: 'pointer',
                      }}
                    >
                      <PlayCircle size={14} />
                      <span>Create CI/CD Pipeline</span>
                    </button>
                    <button
                      type="button"
                      onClick={() => handleSyncRepo(repo.id)}
                      disabled={syncingRepoId === repo.id}
                      title="Sync repository metadata and webhooks"
                      style={{
                        display: 'inline-flex',
                        alignItems: 'center',
                        gap: '0.375rem',
                        padding: '0.4375rem 0.75rem',
                        backgroundColor: '#ffffff',
                        border: '1px solid #cbd5e1',
                        borderRadius: '6px',
                        fontSize: '0.8125rem',
                        color: '#334155',
                        cursor: syncingRepoId === repo.id ? 'not-allowed' : 'pointer',
                      }}
                    >
                      <RefreshCw size={14} className={syncingRepoId === repo.id ? 'spin' : ''} />
                      <span>{syncingRepoId === repo.id ? 'Syncing...' : 'Sync'}</span>
                    </button>

                    <button
                      type="button"
                      onClick={() => setUnlinkingRepo(repo)}
                      title="Unlink repository from platform"
                      style={{
                        display: 'inline-flex',
                        alignItems: 'center',
                        gap: '0.375rem',
                        padding: '0.4375rem 0.75rem',
                        backgroundColor: '#ffffff',
                        border: '1px solid #fecaca',
                        borderRadius: '6px',
                        fontSize: '0.8125rem',
                        color: '#dc2626',
                        cursor: 'pointer',
                      }}
                    >
                      <Trash2 size={14} />
                      <span>Unlink</span>
                    </button>
                  </div>
                </div>
              ))}
            </div>
          )}
        </div>
      )}

      {/* Tab 2: Available Repositories Content */}
      {activeTab === 'available' && (
        <div>
          {!connection.connected ? (
            <div style={{
              backgroundColor: '#ffffff',
              border: '1px solid #e2e8f0',
              borderRadius: '8px',
              padding: '3rem 2rem',
              textAlign: 'center',
            }}>
              <Github size={36} color="#94a3b8" style={{ marginBottom: '0.75rem' }} />
              <h3 style={{ fontSize: '1.125rem', fontWeight: 600, color: '#0f172a', margin: '0 0 0.5rem 0' }}>
                GitHub Connection Required
              </h3>
              <p style={{ color: '#64748b', fontSize: '0.875rem', maxWidth: '420px', margin: '0 auto 1.5rem auto' }}>
                Please connect your GitHub account to allow the platform to discover your repositories.
              </p>
              <button
                type="button"
                onClick={handleConnectGithub}
                style={{
                  display: 'inline-flex',
                  alignItems: 'center',
                  gap: '0.5rem',
                  padding: '0.5625rem 1.125rem',
                  backgroundColor: '#24292f',
                  color: '#ffffff',
                  border: 'none',
                  borderRadius: '6px',
                  fontSize: '0.875rem',
                  fontWeight: 500,
                  cursor: 'pointer',
                }}
              >
                <Github size={16} />
                <span>Connect GitHub</span>
              </button>
            </div>
          ) : loadingAvailable ? (
            <div style={{ textAlign: 'center', padding: '3rem', color: '#64748b' }}>
              Discovering GitHub repositories...
            </div>
          ) : availableRepos.length === 0 ? (
            <div style={{
              backgroundColor: '#ffffff',
              border: '1px solid #e2e8f0',
              borderRadius: '8px',
              padding: '3rem',
              textAlign: 'center',
              color: '#64748b',
            }}>
              No GitHub repositories found for this account.
            </div>
          ) : (
            <div>
              {/* Search & Filter Bar */}
              <div style={{
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'space-between',
                flexWrap: 'wrap',
                gap: '0.75rem',
                marginBottom: '1rem',
              }}>
                <div style={{
                  position: 'relative',
                  flex: '1 1 240px',
                  maxWidth: '360px',
                }}>
                  <Search size={16} style={{
                    position: 'absolute',
                    left: '0.75rem',
                    top: '50%',
                    transform: 'translateY(-50%)',
                    color: '#94a3b8',
                  }} />
                  <input
                    type="text"
                    placeholder="Search repositories..."
                    value={searchQuery}
                    onChange={(e) => setSearchQuery(e.target.value)}
                    style={{
                      width: '100%',
                      padding: '0.5rem 0.75rem 0.5rem 2.25rem',
                      fontSize: '0.875rem',
                      border: '1px solid #cbd5e1',
                      borderRadius: '6px',
                      outline: 'none',
                      boxSizing: 'border-box',
                    }}
                  />
                </div>

                <div style={{ display: 'flex', gap: '0.375rem' }}>
                  {['all', 'public', 'private'].map((filter) => (
                    <button
                      key={filter}
                      type="button"
                      onClick={() => setVisibilityFilter(filter)}
                      style={{
                        padding: '0.375rem 0.75rem',
                        fontSize: '0.75rem',
                        fontWeight: 500,
                        textTransform: 'capitalize',
                        borderRadius: '6px',
                        border: '1px solid',
                        borderColor: visibilityFilter === filter ? '#0284c7' : '#e2e8f0',
                        backgroundColor: visibilityFilter === filter ? '#f0f9ff' : '#ffffff',
                        color: visibilityFilter === filter ? '#0284c7' : '#64748b',
                        cursor: 'pointer',
                      }}
                    >
                      {filter}
                    </button>
                  ))}
                </div>
              </div>

              {filteredAvailableRepos.length === 0 ? (
                <div style={{
                  backgroundColor: '#ffffff',
                  border: '1px solid #e2e8f0',
                  borderRadius: '8px',
                  padding: '2.5rem',
                  textAlign: 'center',
                  color: '#64748b',
                  fontSize: '0.875rem',
                  marginBottom: '1.5rem',
                }}>
                  No repositories match your current search or filter.
                </div>
              ) : (
                <div style={{ display: 'flex', flexDirection: 'column', gap: '0.75rem', marginBottom: '1.5rem' }}>
                  {filteredAvailableRepos.map((repo) => {
                    const linked = isRepoLinked(repo.id);

                    return (
                      <div
                        key={repo.id}
                        style={{
                          backgroundColor: '#ffffff',
                          border: '1px solid #e2e8f0',
                          borderRadius: '8px',
                          padding: '1.25rem 1.5rem',
                          display: 'flex',
                          alignItems: 'center',
                          justifyContent: 'space-between',
                          flexWrap: 'wrap',
                          gap: '1rem',
                        }}
                      >
                        <div>
                          <div style={{ display: 'flex', alignItems: 'center', gap: '0.625rem', marginBottom: '0.25rem' }}>
                            <span style={{ fontWeight: 600, fontSize: '0.95rem', color: '#0f172a' }}>
                              {repo.fullName || repo.name}
                            </span>
                            <span style={{
                              display: 'inline-flex',
                              alignItems: 'center',
                              gap: '0.25rem',
                              fontSize: '0.6875rem',
                              fontWeight: 600,
                              padding: '0.15rem 0.5rem',
                              borderRadius: '4px',
                              backgroundColor: repo.isPrivate ? '#fef2f2' : '#f1f5f9',
                              color: repo.isPrivate ? '#991b1b' : '#475569',
                            }}>
                              {repo.isPrivate ? <Lock size={11} /> : <Globe size={11} />}
                              {repo.isPrivate ? 'Private' : 'Public'}
                            </span>
                          </div>

                          {repo.description && (
                            <p style={{ fontSize: '0.8125rem', color: '#64748b', margin: '0 0 0.375rem 0' }}>
                              {repo.description}
                            </p>
                          )}

                          <div style={{ display: 'flex', alignItems: 'center', gap: '0.875rem', fontSize: '0.75rem', color: '#94a3b8' }}>
                            <span>Default: <strong>{repo.defaultBranch || 'main'}</strong></span>
                            {repo.language && (
                              <>
                                <span>&bull;</span>
                                <span>{repo.language}</span>
                              </>
                            )}
                            {(repo.updatedAt || repo.pushedAt) && (
                              <>
                                <span>&bull;</span>
                                <span>Updated: {new Date(repo.updatedAt || repo.pushedAt).toLocaleDateString()}</span>
                              </>
                            )}
                            {repo.htmlUrl && (
                              <>
                                <span>&bull;</span>
                                <a
                                  href={repo.htmlUrl}
                                  target="_blank"
                                  rel="noreferrer"
                                  style={{ color: '#0284c7', display: 'inline-flex', alignItems: 'center', gap: '0.25rem', textDecoration: 'none' }}
                                >
                                  <span>GitHub</span>
                                  <ExternalLink size={11} />
                                </a>
                              </>
                            )}
                          </div>
                        </div>

                        <div style={{ display: 'flex', alignItems: 'center', gap: '0.5rem' }}>
                          {linked && (
                            <span style={{
                              display: 'inline-flex',
                              alignItems: 'center',
                              gap: '0.375rem',
                              padding: '0.4375rem 0.75rem',
                              borderRadius: '6px',
                              backgroundColor: '#f1f5f9',
                              color: '#475569',
                              fontSize: '0.8125rem',
                              fontWeight: 500,
                            }}>
                              <CheckCircle2 size={14} color="#059669" />
                              <span>Linked</span>
                            </span>
                          )}
                          <button
                            type="button"
                            onClick={() => setPipelineModalRepo(repo)}
                            style={{
                              display: 'inline-flex',
                              alignItems: 'center',
                              gap: '0.375rem',
                              padding: '0.5rem 0.875rem',
                              backgroundColor: '#0284c7',
                              color: '#ffffff',
                              border: 'none',
                              borderRadius: '6px',
                              fontSize: '0.8125rem',
                              fontWeight: 500,
                              cursor: 'pointer',
                            }}
                          >
                            <PlayCircle size={14} />
                            <span>Create CI/CD Pipeline</span>
                          </button>
                        </div>
                      </div>
                    );
                  })}
                </div>
              )}

              {/* Pagination Controls */}
              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', padding: '0 0.5rem' }}>
                <span style={{ fontSize: '0.8125rem', color: '#64748b' }}>
                  Showing page {page} ({totalReturned} repositories)
                </span>
                <div style={{ display: 'flex', gap: '0.5rem' }}>
                  <button
                    type="button"
                    onClick={() => loadAvailableRepositories(page - 1)}
                    disabled={page <= 1 || loadingAvailable}
                    style={{
                      display: 'inline-flex',
                      alignItems: 'center',
                      gap: '0.25rem',
                      padding: '0.4375rem 0.75rem',
                      backgroundColor: '#ffffff',
                      border: '1px solid #cbd5e1',
                      borderRadius: '6px',
                      fontSize: '0.8125rem',
                      cursor: page <= 1 ? 'not-allowed' : 'pointer',
                      color: page <= 1 ? '#94a3b8' : '#334155',
                    }}
                  >
                    <ChevronLeft size={14} />
                    <span>Previous</span>
                  </button>

                  <button
                    type="button"
                    onClick={() => loadAvailableRepositories(page + 1)}
                    disabled={totalReturned < 15 || loadingAvailable}
                    style={{
                      display: 'inline-flex',
                      alignItems: 'center',
                      gap: '0.25rem',
                      padding: '0.4375rem 0.75rem',
                      backgroundColor: '#ffffff',
                      border: '1px solid #cbd5e1',
                      borderRadius: '6px',
                      fontSize: '0.8125rem',
                      cursor: totalReturned < 15 ? 'not-allowed' : 'pointer',
                      color: totalReturned < 15 ? '#94a3b8' : '#334155',
                    }}
                  >
                    <span>Next</span>
                    <ChevronRight size={14} />
                  </button>
                </div>
              </div>
            </div>
          )}
        </div>
      )}

      {/* Disconnect Confirmation Modal */}
      {disconnectModalOpen && (
        <div style={{
          position: 'fixed',
          inset: 0,
          backgroundColor: 'rgba(15, 23, 42, 0.4)',
          display: 'flex',
          alignItems: 'center',
          justifyContent: 'center',
          zIndex: 60,
          padding: '1.5rem',
        }}>
          <div style={{
            backgroundColor: '#ffffff',
            borderRadius: '8px',
            maxWidth: '440px',
            width: '100%',
            padding: '1.75rem',
            boxShadow: '0 20px 25px -5px rgba(0, 0, 0, 0.1)',
          }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: '0.75rem', marginBottom: '1rem' }}>
              <div style={{
                width: '40px',
                height: '40px',
                borderRadius: '8px',
                backgroundColor: '#fef2f2',
                color: '#dc2626',
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'center',
              }}>
                <ShieldAlert size={22} />
              </div>
              <h3 style={{ fontSize: '1.125rem', fontWeight: 600, color: '#0f172a', margin: 0 }}>
                Disconnect GitHub?
              </h3>
            </div>
            <p style={{ color: '#64748b', fontSize: '0.875rem', margin: '0 0 1.5rem 0', lineHeight: 1.5 }}>
              Disconnecting will revoke repository discovery tokens. Existing linked repositories will remain, but automatic webhook sync will be paused.
            </p>
            <div style={{ display: 'flex', justifyContent: 'flex-end', gap: '0.75rem' }}>
              <button
                type="button"
                onClick={() => setDisconnectModalOpen(false)}
                style={{
                  padding: '0.5rem 1rem',
                  backgroundColor: '#ffffff',
                  border: '1px solid #cbd5e1',
                  borderRadius: '6px',
                  fontSize: '0.875rem',
                  fontWeight: 500,
                  cursor: 'pointer',
                  color: '#475569',
                }}
              >
                Cancel
              </button>
              <button
                type="button"
                onClick={handleConfirmDisconnect}
                style={{
                  padding: '0.5rem 1rem',
                  backgroundColor: '#dc2626',
                  color: '#ffffff',
                  border: 'none',
                  borderRadius: '6px',
                  fontSize: '0.875rem',
                  fontWeight: 500,
                  cursor: 'pointer',
                }}
              >
                Disconnect
              </button>
            </div>
          </div>
        </div>
      )}

      {/* Unlink Confirmation Modal */}
      {unlinkingRepo && (
        <div style={{
          position: 'fixed',
          inset: 0,
          backgroundColor: 'rgba(15, 23, 42, 0.4)',
          display: 'flex',
          alignItems: 'center',
          justifyContent: 'center',
          zIndex: 60,
          padding: '1.5rem',
        }}>
          <div style={{
            backgroundColor: '#ffffff',
            borderRadius: '8px',
            maxWidth: '440px',
            width: '100%',
            padding: '1.75rem',
            boxShadow: '0 20px 25px -5px rgba(0, 0, 0, 0.1)',
          }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: '0.75rem', marginBottom: '1rem' }}>
              <div style={{
                width: '40px',
                height: '40px',
                borderRadius: '8px',
                backgroundColor: '#fef2f2',
                color: '#dc2626',
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'center',
              }}>
                <Trash2 size={22} />
              </div>
              <h3 style={{ fontSize: '1.125rem', fontWeight: 600, color: '#0f172a', margin: 0 }}>
                Unlink Repository?
              </h3>
            </div>
            <p style={{ color: '#64748b', fontSize: '0.875rem', margin: '0 0 1.5rem 0', lineHeight: 1.5 }}>
              Are you sure you want to unlink <strong>{unlinkingRepo.fullName}</strong> from the CI/CD platform? Associated pipelines and webhooks will be deactivated.
            </p>
            <div style={{ display: 'flex', justifyContent: 'flex-end', gap: '0.75rem' }}>
              <button
                type="button"
                onClick={() => setUnlinkingRepo(null)}
                style={{
                  padding: '0.5rem 1rem',
                  backgroundColor: '#ffffff',
                  border: '1px solid #cbd5e1',
                  borderRadius: '6px',
                  fontSize: '0.875rem',
                  fontWeight: 500,
                  cursor: 'pointer',
                  color: '#475569',
                }}
              >
                Cancel
              </button>
              <button
                type="button"
                onClick={handleConfirmUnlink}
                style={{
                  padding: '0.5rem 1rem',
                  backgroundColor: '#dc2626',
                  color: '#ffffff',
                  border: 'none',
                  borderRadius: '6px',
                  fontSize: '0.875rem',
                  fontWeight: 500,
                  cursor: 'pointer',
                }}
              >
                Unlink Repository
              </button>
            </div>
          </div>
        </div>
      )}
      {/* Create CI/CD Pipeline Configuration Modal */}
      <CreatePipelineModal
        isOpen={Boolean(pipelineModalRepo)}
        repository={pipelineModalRepo}
        onClose={() => setPipelineModalRepo(null)}
        onCreated={handlePipelineCreated}
      />
    </div>
  );
}

