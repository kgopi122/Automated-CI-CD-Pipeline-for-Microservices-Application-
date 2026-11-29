import { useState, useEffect, useCallback } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import {
  Terminal,
  GitBranch,
  PlayCircle,
  Rocket,
  ShieldCheck,
  ArrowRight,
  CheckCircle2,
  XCircle,
  Clock,
  Loader2,
  RefreshCw,
  ExternalLink,
  Layers,
} from 'lucide-react';
import { useAuth } from '../hooks/useAuth.js';
import { githubService } from '../services/githubService.js';
import { pipelineApiService } from '../services/pipelineApiService.js';
import { buildService, BUILD_STATUSES } from '../services/buildService.js';
import { deploymentService } from '../services/deploymentService.js';

function formatDuration(seconds) {
  if (seconds == null || Number.isNaN(seconds)) return '—';
  if (seconds < 60) return `${seconds}s`;
  const m = Math.floor(seconds / 60);
  const s = seconds % 60;
  return `${m}m ${s}s`;
}

function getBuildBadgeStyle(status) {
  switch (status) {
    case BUILD_STATUSES.SUCCESS:
      return { bg: 'var(--success-bg)', color: 'var(--success-text)', border: 'var(--success-border)', icon: CheckCircle2 };
    case BUILD_STATUSES.FAILED:
      return { bg: 'var(--danger-bg)', color: 'var(--danger-text)', border: 'var(--danger-border)', icon: XCircle };
    case BUILD_STATUSES.BUILDING:
    case BUILD_STATUSES.TRIGGERING:
      return { bg: 'var(--accent-soft)', color: 'var(--accent-primary)', border: 'var(--accent-border)', icon: Loader2, spin: true };
    default:
      return { bg: 'var(--bg-subtle)', color: 'var(--text-secondary)', border: 'var(--border-default)', icon: Clock };
  }
}

function getDeployBadgeStyle(status) {
  if (status === 'RUNNING') {
    return { bg: 'var(--success-bg)', color: 'var(--success-text)', border: 'var(--success-border)' };
  }
  if (status === 'FAILED') {
    return { bg: 'var(--danger-bg)', color: 'var(--danger-text)', border: 'var(--danger-border)' };
  }
  if (['STARTING', 'DEPLOYING', 'HEALTH_CHECKING', 'IMAGE_PREPARATION', 'VALIDATING'].includes(status)) {
    return { bg: 'var(--accent-soft)', color: 'var(--accent-primary)', border: 'var(--accent-border)' };
  }
  return { bg: 'var(--bg-subtle)', color: 'var(--text-secondary)', border: 'var(--border-default)' };
}

export default function HomePage() {
  const { user } = useAuth();
  const navigate = useNavigate();

  const [repos, setRepos] = useState([]);
  const [pipelines, setPipelines] = useState([]);
  const [builds, setBuilds] = useState([]);
  const [totalBuildsCount, setTotalBuildsCount] = useState(0);
  const [deployments, setDeployments] = useState([]);
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);

  const loadDashboard = useCallback(async (isRefresh = false) => {
    if (isRefresh) setRefreshing(true);
    else setLoading(true);

    const [reposRes, pipelinesRes, buildsRes, deploymentsRes] = await Promise.allSettled([
      githubService.getLinkedRepositories(),
      pipelineApiService.getUserPipelines(),
      buildService.listBuilds({ page: 0, size: 20 }),
      deploymentService.listDeployments(),
    ]);

    if (reposRes.status === 'fulfilled') {
      setRepos(Array.isArray(reposRes.value) ? reposRes.value : []);
    }
    if (pipelinesRes.status === 'fulfilled') {
      setPipelines(Array.isArray(pipelinesRes.value) ? pipelinesRes.value : []);
    }
    if (buildsRes.status === 'fulfilled') {
      const data = buildsRes.value || {};
      setBuilds(Array.isArray(data.content) ? data.content : []);
      setTotalBuildsCount(data.totalElements ?? (Array.isArray(data.content) ? data.content.length : 0));
    }
    if (deploymentsRes.status === 'fulfilled') {
      setDeployments(Array.isArray(deploymentsRes.value) ? deploymentsRes.value : []);
    }

    setLoading(false);
    setRefreshing(false);
  }, []);

  useEffect(() => {
    loadDashboard(false);
  }, [loadDashboard]);

  const successBuilds = builds.filter((b) => b.status === BUILD_STATUSES.SUCCESS).length;
  const failedBuilds = builds.filter((b) => b.status === BUILD_STATUSES.FAILED).length;
  const runningDeployments = deployments.filter((d) => d.status === 'RUNNING').length;
  const healthyDeployments = deployments.filter((d) => d.healthStatus === 'HEALTHY').length;
  const activePipelines = pipelines.filter((p) => p.active !== false).length;

  const recentBuilds = builds.slice(0, 5);
  const recentDeployments = deployments.slice(0, 5);

  const statCards = [
    {
      label: 'Repositories',
      value: repos.length,
      subtext: `${repos.filter((r) => r.privateRepo).length} private linked`,
      icon: GitBranch,
      color: '#0284c7',
      bg: '#f0f9ff',
      to: '/repositories',
    },
    {
      label: 'Pipelines',
      value: pipelines.length,
      subtext: `${activePipelines} active configurations`,
      icon: PlayCircle,
      color: '#4f46e5',
      bg: '#eef2ff',
      to: '/pipelines',
    },
    {
      label: 'Build Runs',
      value: totalBuildsCount,
      subtext: `${successBuilds} succeeded · ${failedBuilds} failed`,
      icon: Terminal,
      color: '#059669',
      bg: '#ecfdf5',
      to: '/builds',
    },
    {
      label: 'Deployments',
      value: deployments.length,
      subtext: `${runningDeployments} running · ${healthyDeployments} healthy`,
      icon: Rocket,
      color: '#7c3aed',
      bg: '#f5f3ff',
      to: '/deployments',
    },
  ];

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: '1.5rem' }}>
      {/* Top Overview Header */}
      <div
        className="ui-card"
        style={{
          padding: '1.35rem 1.5rem',
          display: 'flex',
          alignItems: 'center',
          justifyContent: 'space-between',
          flexWrap: 'wrap',
          gap: '1rem',
        }}
      >
        <div>
          <div style={{ display: 'flex', alignItems: 'center', gap: '0.625rem', flexWrap: 'wrap', marginBottom: '0.35rem' }}>
            <span
              className="ui-badge"
              style={{
                backgroundColor: 'var(--success-bg)',
                color: 'var(--success-text)',
                borderColor: 'var(--success-border)',
              }}
            >
              <ShieldCheck size={13} />
              <span>Session Verified</span>
            </span>
            <span style={{ fontSize: '0.75rem', color: 'var(--text-muted)', fontWeight: 500 }}>
              Role: <strong style={{ color: 'var(--text-primary)' }}>{user?.role || 'DEVELOPER'}</strong>
            </span>
          </div>
          <h1 style={{ fontSize: '1.375rem', fontWeight: 700, color: 'var(--text-primary)', letterSpacing: '-0.02em', margin: 0 }}>
            Welcome back, {user?.fullName || user?.username || 'Developer'}
          </h1>
          <p style={{ fontSize: '0.875rem', color: 'var(--text-muted)', margin: '0.25rem 0 0 0' }}>
            Monitor repository connections, Jenkins pipeline executions, and local Docker preview deployments.
          </p>
        </div>

        <div style={{ display: 'flex', alignItems: 'center', gap: '0.625rem', flexWrap: 'wrap' }}>
          <button
            type="button"
            onClick={() => loadDashboard(true)}
            disabled={refreshing}
            className="ui-btn ui-btn-secondary"
          >
            <RefreshCw size={14} className={refreshing ? 'ui-spin' : ''} />
            <span>{refreshing ? 'Refreshing...' : 'Refresh'}</span>
          </button>
          <Link to="/pipelines" className="ui-btn ui-btn-primary">
            <PlayCircle size={14} />
            <span>Run Pipeline</span>
          </Link>
        </div>
      </div>

      {/* KPI Summary Grid */}
      <div style={{
        display: 'grid',
        gridTemplateColumns: 'repeat(auto-fit, minmax(220px, 1fr))',
        gap: '1rem',
      }}>
        {statCards.map((stat) => {
          const Icon = stat.icon;
          return (
            <Link
              key={stat.label}
              to={stat.to}
              className="ui-card ui-card-interactive"
              style={{
                padding: '1.15rem 1.25rem',
                textDecoration: 'none',
                display: 'flex',
                flexDirection: 'column',
                justifyContent: 'space-between',
                gap: '0.75rem',
              }}
            >
              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
                <span style={{ fontSize: '0.8125rem', fontWeight: 600, color: 'var(--text-secondary)' }}>
                  {stat.label}
                </span>
                <div style={{
                  width: '34px',
                  height: '34px',
                  borderRadius: '8px',
                  backgroundColor: stat.bg,
                  color: stat.color,
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'center',
                }}>
                  <Icon size={17} />
                </div>
              </div>
              <div>
                <div style={{ fontSize: '1.625rem', fontWeight: 700, color: 'var(--text-primary)', lineHeight: 1.1 }}>
                  {loading ? '—' : stat.value}
                </div>
                <div style={{ fontSize: '0.75rem', color: 'var(--text-muted)', marginTop: '0.3rem' }}>
                  {loading ? 'Loading metrics...' : stat.subtext}
                </div>
              </div>
            </Link>
          );
        })}
      </div>

      {/* Operational Panels: Recent Builds & Deployments */}
      <div style={{
        display: 'grid',
        gridTemplateColumns: 'repeat(auto-fit, minmax(360px, 1fr))',
        gap: '1.25rem',
      }}>
        {/* Recent Builds */}
        <section className="ui-card" style={{ overflow: 'hidden', display: 'flex', flexDirection: 'column' }}>
          <div style={{
            padding: '1rem 1.25rem',
            borderBottom: '1px solid var(--border-subtle)',
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'space-between',
          }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: '0.5rem' }}>
              <Terminal size={16} color="var(--accent-primary)" />
              <h3 style={{ fontSize: '0.9375rem', fontWeight: 600, margin: 0 }}>Recent Builds</h3>
            </div>
            <Link
              to="/builds"
              style={{
                display: 'inline-flex',
                alignItems: 'center',
                gap: '0.25rem',
                fontSize: '0.8125rem',
                fontWeight: 500,
                color: 'var(--accent-primary)',
                textDecoration: 'none',
              }}
            >
              <span>View all</span>
              <ArrowRight size={14} />
            </Link>
          </div>

          <div style={{ padding: '0.5rem 0', flex: 1 }}>
            {loading ? (
              <div style={{ padding: '2rem', textAlign: 'center', color: 'var(--text-muted)', fontSize: '0.875rem' }}>
                Loading recent builds...
              </div>
            ) : recentBuilds.length === 0 ? (
              <div style={{ padding: '2rem 1.25rem', textAlign: 'center', color: 'var(--text-muted)', fontSize: '0.875rem' }}>
                No build executions recorded yet. Trigger a pipeline to start a build.
              </div>
            ) : (
              <div>
                {recentBuilds.map((b, idx) => {
                  const badge = getBuildBadgeStyle(b.status);
                  const StatusIcon = badge.icon;
                  return (
                    <div
                      key={b.id}
                      onClick={() => navigate(`/builds/${b.id}`)}
                      role="button"
                      tabIndex={0}
                      onKeyDown={(e) => {
                        if (e.key === 'Enter' || e.key === ' ') navigate(`/builds/${b.id}`);
                      }}
                      style={{
                        display: 'flex',
                        alignItems: 'center',
                        justifyContent: 'space-between',
                        gap: '0.75rem',
                        padding: '0.75rem 1.25rem',
                        borderBottom: idx < recentBuilds.length - 1 ? '1px solid var(--border-subtle)' : 'none',
                        cursor: 'pointer',
                        transition: 'background-color 0.12s ease',
                      }}
                      onMouseEnter={(e) => { e.currentTarget.style.backgroundColor = '#f8fafc'; }}
                      onMouseLeave={(e) => { e.currentTarget.style.backgroundColor = 'transparent'; }}
                    >
                      <div style={{ minWidth: 0 }}>
                        <div style={{ display: 'flex', alignItems: 'center', gap: '0.5rem' }}>
                          <span className="ui-mono" style={{ fontSize: '0.8125rem', fontWeight: 600, color: 'var(--text-primary)' }}>
                            #{b.buildNumber ?? b.id}
                          </span>
                          <span style={{
                            fontSize: '0.875rem',
                            fontWeight: 500,
                            color: 'var(--text-primary)',
                            overflow: 'hidden',
                            textOverflow: 'ellipsis',
                            whiteSpace: 'nowrap',
                          }}>
                            {b.pipelineName || b.repositoryFullName || `Pipeline #${b.pipelineId}`}
                          </span>
                        </div>
                        <div style={{ fontSize: '0.75rem', color: 'var(--text-muted)', marginTop: '0.15rem', display: 'flex', gap: '0.6rem', flexWrap: 'wrap' }}>
                          <span>{b.branch || 'main'}</span>
                          <span>·</span>
                          <span>{formatDuration(b.durationSeconds)}</span>
                        </div>
                      </div>

                      <span
                        className="ui-badge"
                        style={{ backgroundColor: badge.bg, color: badge.color, borderColor: badge.border }}
                      >
                        <StatusIcon size={12} className={badge.spin ? 'ui-spin' : ''} />
                        <span>{b.status}</span>
                      </span>
                    </div>
                  );
                })}
              </div>
            )}
          </div>
        </section>

        {/* Active Deployments */}
        <section className="ui-card" style={{ overflow: 'hidden', display: 'flex', flexDirection: 'column' }}>
          <div style={{
            padding: '1rem 1.25rem',
            borderBottom: '1px solid var(--border-subtle)',
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'space-between',
          }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: '0.5rem' }}>
              <Rocket size={16} color="#7c3aed" />
              <h3 style={{ fontSize: '0.9375rem', fontWeight: 600, margin: 0 }}>Local Deployments</h3>
            </div>
            <Link
              to="/deployments"
              style={{
                display: 'inline-flex',
                alignItems: 'center',
                gap: '0.25rem',
                fontSize: '0.8125rem',
                fontWeight: 500,
                color: 'var(--accent-primary)',
                textDecoration: 'none',
              }}
            >
              <span>Manage</span>
              <ArrowRight size={14} />
            </Link>
          </div>

          <div style={{ padding: '0.5rem 0', flex: 1 }}>
            {loading ? (
              <div style={{ padding: '2rem', textAlign: 'center', color: 'var(--text-muted)', fontSize: '0.875rem' }}>
                Loading deployments...
              </div>
            ) : recentDeployments.length === 0 ? (
              <div style={{ padding: '2rem 1.25rem', textAlign: 'center', color: 'var(--text-muted)', fontSize: '0.875rem' }}>
                No container deployments found. Deploy a successful build from the Builds view.
              </div>
            ) : (
              <div>
                {recentDeployments.map((d, idx) => {
                  const st = getDeployBadgeStyle(d.status);
                  return (
                    <div
                      key={d.id}
                      style={{
                        display: 'flex',
                        alignItems: 'center',
                        justifyContent: 'space-between',
                        gap: '0.75rem',
                        padding: '0.75rem 1.25rem',
                        borderBottom: idx < recentDeployments.length - 1 ? '1px solid var(--border-subtle)' : 'none',
                      }}
                    >
                      <div style={{ minWidth: 0 }}>
                        <div style={{
                          fontSize: '0.875rem',
                          fontWeight: 600,
                          color: 'var(--text-primary)',
                          overflow: 'hidden',
                          textOverflow: 'ellipsis',
                          whiteSpace: 'nowrap',
                        }}>
                          {d.containerName || d.repositoryFullName || `Deployment #${d.id}`}
                        </div>
                        <div className="ui-mono" style={{ fontSize: '0.75rem', color: 'var(--text-muted)', marginTop: '0.15rem' }}>
                          {d.allocatedPort ? `${d.allocatedPort} → ${d.containerPort || 80}` : 'No port'} · {d.healthStatus || 'UNKNOWN'}
                        </div>
                      </div>

                      <div style={{ display: 'flex', alignItems: 'center', gap: '0.5rem', flexShrink: 0 }}>
                        <span
                          className="ui-badge"
                          style={{ backgroundColor: st.bg, color: st.color, borderColor: st.border }}
                        >
                          {d.status}
                        </span>
                        {d.status === 'RUNNING' && d.previewUrl && (
                          <a
                            href={d.previewUrl}
                            target="_blank"
                            rel="noopener noreferrer"
                            className="ui-btn ui-btn-secondary"
                            style={{ padding: '0.3rem 0.55rem', fontSize: '0.75rem' }}
                          >
                            <ExternalLink size={12} />
                            <span>Preview</span>
                          </a>
                        )}
                      </div>
                    </div>
                  );
                })}
              </div>
            )}
          </div>
        </section>
      </div>

      {/* Quick Workflow Shortcuts */}
      <div style={{
        display: 'grid',
        gridTemplateColumns: 'repeat(auto-fit, minmax(260px, 1fr))',
        gap: '1rem',
      }}>
        <Link to="/repositories" className="ui-card ui-card-interactive" style={{ padding: '1rem 1.25rem', textDecoration: 'none', display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: '0.75rem' }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: '0.75rem' }}>
            <div style={{ width: '36px', height: '36px', borderRadius: '8px', backgroundColor: '#f0f9ff', color: '#0284c7', display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
              <GitBranch size={18} />
            </div>
            <div>
              <div style={{ fontSize: '0.875rem', fontWeight: 600, color: 'var(--text-primary)' }}>Manage Repositories</div>
              <div style={{ fontSize: '0.75rem', color: 'var(--text-muted)' }}>Sync GitHub repos &amp; detect build systems</div>
            </div>
          </div>
          <ArrowRight size={16} color="var(--text-muted)" />
        </Link>

        <Link to="/pipelines" className="ui-card ui-card-interactive" style={{ padding: '1rem 1.25rem', textDecoration: 'none', display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: '0.75rem' }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: '0.75rem' }}>
            <div style={{ width: '36px', height: '36px', borderRadius: '8px', backgroundColor: '#eef2ff', color: '#4f46e5', display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
              <Layers size={18} />
            </div>
            <div>
              <div style={{ fontSize: '0.875rem', fontWeight: 600, color: 'var(--text-primary)' }}>Configure Pipelines</div>
              <div style={{ fontSize: '0.75rem', color: 'var(--text-muted)' }}>Inspect configs &amp; trigger Jenkins builds</div>
            </div>
          </div>
          <ArrowRight size={16} color="var(--text-muted)" />
        </Link>

        <Link to="/deployments" className="ui-card ui-card-interactive" style={{ padding: '1rem 1.25rem', textDecoration: 'none', display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: '0.75rem' }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: '0.75rem' }}>
            <div style={{ width: '36px', height: '36px', borderRadius: '8px', backgroundColor: '#f5f3ff', color: '#7c3aed', display: 'flex', alignItems: 'center', justifyContent: 'center' }}>
              <Rocket size={18} />
            </div>
            <div>
              <div style={{ display: 'flex', alignItems: 'center', gap: '0.45rem' }}>
                <span style={{ fontSize: '0.875rem', fontWeight: 600, color: 'var(--text-primary)' }}>Preview Deployments</span>
                <span className="ui-badge" style={{ backgroundColor: '#f5f3ff', color: '#7c3aed', borderColor: '#ddd6fe', fontSize: '0.6875rem', padding: '0.1rem 0.45rem' }}>Preview</span>
              </div>
              <div style={{ fontSize: '0.75rem', color: 'var(--text-muted)' }}>Check container health, logs &amp; live URLs</div>
            </div>
          </div>
          <ArrowRight size={16} color="var(--text-muted)" />
        </Link>
      </div>
    </div>
  );
}
