import { useState, useEffect, useCallback, useMemo } from 'react';
import {
  ExternalLink,
  Copy,
  Check,
  RefreshCw,
  Square,
  RotateCcw,
  Trash2,
  Terminal,
  AlertCircle,
  CheckCircle2,
  XCircle,
  Loader2,
  Search,
} from 'lucide-react';
import { deploymentService } from '../services/deploymentService.js';
import DeploymentDetailDrawer from '../components/deployments/DeploymentDetailDrawer.jsx';

const STATUS_BADGE = {
  RUNNING: { bg: '#dcfce7', color: '#15803d', border: '#bbf7d0' },
  HEALTH_CHECKING: { bg: '#e0f2fe', color: '#0369a1', border: '#bae6fd' },
  STARTING: { bg: '#e0f2fe', color: '#0369a1', border: '#bae6fd' },
  DEPLOYING: { bg: '#e0f2fe', color: '#0369a1', border: '#bae6fd' },
  IMAGE_PREPARATION: { bg: '#fef3c7', color: '#b45309', border: '#fde68a' },
  VALIDATING: { bg: '#fef3c7', color: '#b45309', border: '#fde68a' },
  FAILED: { bg: '#fee2e2', color: '#b91c1c', border: '#fecaca' },
  STOPPED: { bg: '#f1f5f9', color: '#475569', border: '#cbd5e1' },
  TERMINATED: { bg: '#f1f5f9', color: '#64748b', border: '#cbd5e1' },
};

export default function DeploymentsPage() {
  const [deployments, setDeployments] = useState([]);
  const [loading, setLoading] = useState(true);
  const [actionError, setActionError] = useState(null);
  const [busyId, setBusyId] = useState(null);
  const [selectedDeployment, setSelectedDeployment] = useState(null);
  const [copiedId, setCopiedId] = useState(null);
  const [statusFilter, setStatusFilter] = useState('ALL');
  const [searchQuery, setSearchQuery] = useState('');
  const [previewDiagnostics, setPreviewDiagnostics] = useState({});

  const loadDeployments = useCallback(async (silent = false) => {
    if (!silent) setLoadingDeploymentsAndError();
    try {
      const data = await deploymentService.listDeployments();
      setDeployments(Array.isArray(data) ? data : []);
    } catch (err) {
      if (!silent) {
        setActionError(err.response?.data?.message || 'Failed to load deployments');
        setDeployments([]);
      }
    } finally {
      if (!silent) setLoading(false);
    }
  }, []);

  const setLoadingDeploymentsAndError = () => {
    setLoading(true);
    setActionError(null);
  };

  useEffect(() => {
    loadDeployments(false);
  }, [loadDeployments]);

  useEffect(() => {
    const inFlightStates = new Set([
      'PENDING',
      'VALIDATING',
      'IMAGE_PREPARATION',
      'DEPLOYING',
      'STARTING',
      'HEALTH_CHECKING',
      'RESTARTING',
    ]);
    const hasInFlight = deployments.some((d) => inFlightStates.has(d.status));
    if (!hasInFlight) return undefined;
    const timer = setInterval(() => {
      loadDeployments(true);
    }, 3000);
    return () => clearInterval(timer);
  }, [deployments, loadDeployments]);

  const filteredDeployments = useMemo(() => {
    return deployments.filter((d) => {
      if (statusFilter !== 'ALL' && d.status !== statusFilter) return false;
      if (searchQuery.trim()) {
        const q = searchQuery.trim().toLowerCase();
        const hay = `${d.containerName || ''} ${d.repositoryFullName || ''} ${d.pipelineName || ''} ${d.imageTag || ''}`.toLowerCase();
        if (!hay.includes(q)) return false;
      }
      return true;
    });
  }, [deployments, statusFilter, searchQuery]);

  const handleAction = async (id, fn, fallbackMsg) => {
    setBusyId(id);
    setActionError(null);
    try {
      await fn();
      await loadDeployments();
    } catch (err) {
      setActionError(err.response?.data?.message || fallbackMsg);
    } finally {
      setBusyId(null);
    }
  };

  const handleCopyUrl = (d) => {
    if (!d.previewUrl) return;
    navigator.clipboard.writeText(d.previewUrl);
    setCopiedId(d.id);
    setTimeout(() => setCopiedId(null), 1800);
  };

  const handleOpenPreview = async (d) => {
    setBusyId(d.id);
    setActionError(null);
    try {
      const diag = await deploymentService.getPreviewStatus(d.id);
      setPreviewDiagnostics((prev) => ({ ...prev, [d.id]: diag }));
      if (diag.previewAvailable && diag.previewUrl) {
        window.open(diag.previewUrl, '_blank', 'noopener,noreferrer');
      } else {
        setActionError(diag.diagnosticMessage || 'Preview is not reachable.');
        await loadDeployments(true);
      }
    } catch (err) {
      setActionError(err.response?.data?.message || 'Failed to verify preview availability');
    } finally {
      setBusyId(null);
    }
  };

  const runningCount = deployments.filter((d) => d.status === 'RUNNING').length;
  const healthyCount = deployments.filter((d) => d.healthStatus === 'HEALTHY').length;
  const failedCount = deployments.filter((d) => d.status === 'FAILED').length;

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: '1.25rem' }}>
      <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', flexWrap: 'wrap', gap: '0.75rem' }}>
        <div>
          <h1 style={{ margin: 0, fontSize: '1.375rem', fontWeight: 700, color: 'var(--text-primary)', letterSpacing: '-0.02em' }}>
            Local Docker Deployments
          </h1>
          <p style={{ margin: '0.25rem 0 0', color: 'var(--text-muted)', fontSize: '0.875rem' }}>
            Manage running containers, verify health checks, inspect logs, and open live local previews.
          </p>
        </div>

        <button
          type="button"
          onClick={() => loadDeployments(false)}
          className="ui-btn ui-btn-secondary"
        >
          <RefreshCw size={14} />
          <span>Refresh</span>
        </button>
      </div>

      {/* Summary Bar */}
      <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(180px, 1fr))', gap: '0.875rem' }}>
        <div className="ui-card" style={{ padding: '1rem 1.15rem' }}>
          <div style={{ fontSize: '0.75rem', color: 'var(--text-muted)', fontWeight: 600, textTransform: 'uppercase', letterSpacing: '0.04em' }}>Total Deployments</div>
          <div style={{ fontSize: '1.5rem', fontWeight: 700, color: 'var(--text-primary)', marginTop: '0.25rem' }}>{deployments.length}</div>
        </div>
        <div className="ui-card" style={{ padding: '1rem 1.15rem' }}>
          <div style={{ fontSize: '0.75rem', color: 'var(--success-text)', fontWeight: 600, textTransform: 'uppercase', letterSpacing: '0.04em' }}>Running</div>
          <div style={{ fontSize: '1.5rem', fontWeight: 700, color: 'var(--text-primary)', marginTop: '0.25rem' }}>{runningCount}</div>
        </div>
        <div className="ui-card" style={{ padding: '1rem 1.15rem' }}>
          <div style={{ fontSize: '0.75rem', color: 'var(--accent-primary)', fontWeight: 600, textTransform: 'uppercase', letterSpacing: '0.04em' }}>Healthy</div>
          <div style={{ fontSize: '1.5rem', fontWeight: 700, color: 'var(--text-primary)', marginTop: '0.25rem' }}>{healthyCount}</div>
        </div>
        <div className="ui-card" style={{ padding: '1rem 1.15rem' }}>
          <div style={{ fontSize: '0.75rem', color: 'var(--danger-text)', fontWeight: 600, textTransform: 'uppercase', letterSpacing: '0.04em' }}>Failed</div>
          <div style={{ fontSize: '1.5rem', fontWeight: 700, color: 'var(--text-primary)', marginTop: '0.25rem' }}>{failedCount}</div>
        </div>
      </div>

      {/* Filters */}
      <div style={{ display: 'flex', gap: '0.75rem', flexWrap: 'wrap' }}>
        <div style={{ position: 'relative', flex: 1, minWidth: '220px' }}>
          <Search size={16} color="#64748b" style={{ position: 'absolute', left: '10px', top: '10px' }} />
          <input
            type="text"
            placeholder="Filter by container, repository, pipeline, or image..."
            value={searchQuery}
            onChange={(e) => setSearchQuery(e.target.value)}
            style={{ width: '100%', padding: '8px 12px 8px 34px', borderRadius: '8px', border: '1px solid #cbd5e1', fontSize: '0.875rem' }}
          />
        </div>
        <select
          value={statusFilter}
          onChange={(e) => setStatusFilter(e.target.value)}
          style={{ padding: '8px 12px', borderRadius: '8px', border: '1px solid #cbd5e1', fontSize: '0.875rem', backgroundColor: '#fff' }}
        >
          <option value="ALL">All Statuses</option>
          <option value="RUNNING">Running</option>
          <option value="STOPPED">Stopped</option>
          <option value="FAILED">Failed</option>
          <option value="TERMINATED">Terminated</option>
        </select>
      </div>

      {actionError && (
        <div style={{ marginBottom: '16px', padding: '12px 14px', borderRadius: '8px', backgroundColor: '#fef2f2', border: '1px solid #fecaca', color: '#b91c1c', display: 'flex', alignItems: 'center', gap: '8px', fontSize: '0.875rem' }}>
          <AlertCircle size={16} />
          <span>{actionError}</span>
        </div>
      )}

      {loading ? (
        <div style={{ padding: '48px', textAlign: 'center', color: '#64748b' }}>
          <Loader2 size={28} />
          <div style={{ marginTop: '8px' }}>Loading deployments...</div>
        </div>
      ) : filteredDeployments.length === 0 ? (
        <div style={{ padding: '48px', textAlign: 'center', backgroundColor: '#ffffff', borderRadius: '12px', border: '1px solid #e2e8f0', color: '#64748b' }}>
          No deployments match the current filter. Open a successful build to deploy a Docker image locally.
        </div>
      ) : (
        <div style={{ display: 'flex', flexDirection: 'column', gap: '12px' }}>
          {filteredDeployments.map((d) => {
            const badge = STATUS_BADGE[d.status] || STATUS_BADGE.STOPPED;
            const isBusy = busyId === d.id;
            const hasNewerForBuild = deployments.some(
              (other) => other.id > d.id && other.buildId === d.buildId && other.containerName === d.containerName
            );
            const isHistoricalFailure =
              d.status === 'FAILED' &&
              (hasNewerForBuild || (d.errorMessage && d.errorMessage.includes('could not initialize proxy')));
            return (
              <div
                key={d.id}
                style={{
                  backgroundColor: '#ffffff',
                  borderRadius: '10px',
                  border: '1px solid #e2e8f0',
                  padding: '16px 20px',
                  display: 'flex',
                  flexDirection: 'column',
                  gap: '10px',
                }}
              >
                <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'flex-start', flexWrap: 'wrap', gap: '12px' }}>
                  <div>
                    <div style={{ display: 'flex', alignItems: 'center', gap: '10px', flexWrap: 'wrap' }}>
                      <span style={{ fontWeight: 700, fontSize: '1rem', color: '#0f172a' }}>
                        {d.containerName || `deployment-${d.id}`}
                      </span>
                      <span
                        style={{
                          padding: '2px 10px',
                          borderRadius: '9999px',
                          fontSize: '0.75rem',
                          fontWeight: 600,
                          backgroundColor: badge.bg,
                          color: badge.color,
                          border: `1px solid ${badge.border}`,
                        }}
                      >
                        {d.lifecycleStageLabel || d.status}
                      </span>
                      {isHistoricalFailure && (
                        <span
                          style={{
                            padding: '2px 8px',
                            borderRadius: '9999px',
                            fontSize: '0.7rem',
                            fontWeight: 600,
                            backgroundColor: '#f1f5f9',
                            color: '#475569',
                            border: '1px solid #cbd5e1',
                          }}
                        >
                          Historical Attempt
                        </span>
                      )}
                      <span
                        style={{
                          fontSize: '0.75rem',
                          color: d.healthStatus === 'HEALTHY' ? '#15803d' : d.healthStatus === 'UNHEALTHY' ? '#b91c1c' : '#64748b',
                          display: 'inline-flex',
                          alignItems: 'center',
                          gap: '4px',
                        }}
                      >
                        {d.healthStatus === 'HEALTHY' ? (
                          <CheckCircle2 size={14} color="#16a34a" />
                        ) : d.healthStatus === 'UNHEALTHY' ? (
                          <XCircle size={14} color="#dc2626" />
                        ) : null}
                        Health: {d.healthStatus || 'UNKNOWN'}
                      </span>
                    </div>
                    <div style={{ marginTop: '4px', fontSize: '0.8125rem', color: '#475569' }}>
                      {d.repositoryFullName} • {d.pipelineName || 'Pipeline'} • Build #{d.buildNumber} ({d.branch || 'main'})
                    </div>
                    <div style={{ marginTop: '4px', fontSize: '0.8125rem', color: '#64748b', fontFamily: 'monospace' }}>
                      Image: {d.imageTag || '—'} • Port: {d.allocatedPort || '—'} → {d.containerPort || d.allocatedPort || '—'}
                    </div>
                  </div>

                  <div style={{ display: 'flex', flexWrap: 'wrap', gap: '8px', alignItems: 'center' }}>
                    {d.status === 'RUNNING' && (
                      <button
                        type="button"
                        disabled={isBusy}
                        onClick={() => handleOpenPreview(d)}
                        style={{
                          display: 'inline-flex',
                          alignItems: 'center',
                          gap: '5px',
                          padding: '6px 12px',
                          borderRadius: '6px',
                          border: 'none',
                          backgroundColor: '#2563eb',
                          color: '#ffffff',
                          cursor: 'pointer',
                          fontSize: '0.8125rem',
                          fontWeight: 600,
                        }}
                      >
                        <ExternalLink size={14} /> Open Preview
                      </button>
                    )}
                    {d.previewUrl && (
                      <button
                        type="button"
                        onClick={() => handleCopyUrl(d)}
                        style={{ display: 'inline-flex', alignItems: 'center', gap: '4px', padding: '6px 10px', borderRadius: '6px', border: '1px solid #cbd5e1', backgroundColor: '#fff', cursor: 'pointer', fontSize: '0.8125rem' }}
                      >
                        {copiedId === d.id ? <Check size={14} color="#16a34a" /> : <Copy size={14} />}
                        {copiedId === d.id ? 'Copied' : 'Copy URL'}
                      </button>
                    )}
                    <button
                      type="button"
                      onClick={() => setSelectedDeployment(d)}
                      style={{ display: 'inline-flex', alignItems: 'center', gap: '4px', padding: '6px 10px', borderRadius: '6px', border: '1px solid #cbd5e1', backgroundColor: '#fff', cursor: 'pointer', fontSize: '0.8125rem' }}
                    >
                      <Terminal size={14} /> Logs
                    </button>
                    {d.status !== 'TERMINATED' && (
                      <>
                        <button
                          type="button"
                          disabled={isBusy}
                          onClick={() => handleAction(d.id, () => deploymentService.restartDeployment(d.id), 'Failed to restart deployment')}
                          style={{ display: 'inline-flex', alignItems: 'center', gap: '4px', padding: '6px 10px', borderRadius: '6px', border: '1px solid #cbd5e1', backgroundColor: '#fff', cursor: 'pointer', fontSize: '0.8125rem' }}
                        >
                          <RotateCcw size={14} /> Restart
                        </button>
                        {d.status === 'RUNNING' && (
                          <button
                            type="button"
                            disabled={isBusy}
                            onClick={() => handleAction(d.id, () => deploymentService.stopDeployment(d.id), 'Failed to stop deployment')}
                            style={{ display: 'inline-flex', alignItems: 'center', gap: '4px', padding: '6px 10px', borderRadius: '6px', border: '1px solid #cbd5e1', backgroundColor: '#fff', cursor: 'pointer', fontSize: '0.8125rem' }}
                          >
                            <Square size={14} /> Stop
                          </button>
                        )}
                        <button
                          type="button"
                          disabled={isBusy}
                          onClick={() => handleAction(d.id, () => deploymentService.redeployDeployment(d.id, d.buildId), 'Failed to redeploy')}
                          style={{ display: 'inline-flex', alignItems: 'center', gap: '4px', padding: '6px 10px', borderRadius: '6px', border: '1px solid #cbd5e1', backgroundColor: '#fff', cursor: 'pointer', fontSize: '0.8125rem' }}
                        >
                          <RefreshCw size={14} /> Redeploy
                        </button>
                        <button
                          type="button"
                          disabled={isBusy}
                          onClick={() => handleAction(d.id, () => deploymentService.removeDeployment(d.id), 'Failed to remove container')}
                          style={{ display: 'inline-flex', alignItems: 'center', gap: '4px', padding: '6px 10px', borderRadius: '6px', border: '1px solid #fecaca', backgroundColor: '#fef2f2', color: '#dc2626', cursor: 'pointer', fontSize: '0.8125rem' }}
                        >
                          <Trash2 size={14} /> Remove
                        </button>
                      </>
                    )}
                  </div>
                </div>

                {previewDiagnostics[d.id] && (
                  <div
                    style={{
                      padding: '8px 10px',
                      borderRadius: '6px',
                      backgroundColor: previewDiagnostics[d.id].previewAvailable ? '#f0fdf4' : '#fffbeb',
                      border: `1px solid ${previewDiagnostics[d.id].previewAvailable ? '#bbf7d0' : '#fde68a'}`,
                      fontSize: '0.78rem',
                      color: '#334155',
                      display: 'flex',
                      flexWrap: 'wrap',
                      gap: '12px',
                    }}
                  >
                    <span>Container: <strong>{previewDiagnostics[d.id].containerStatus}</strong></span>
                    {previewDiagnostics[d.id].restartCount != null && (
                      <span>Restarts: <strong>{previewDiagnostics[d.id].restartCount}</strong></span>
                    )}
                    {previewDiagnostics[d.id].exitCode != null && (
                      <span>Exit Code: <strong>{previewDiagnostics[d.id].exitCode}</strong></span>
                    )}
                    {previewDiagnostics[d.id].nginxStatus && (
                      <span>Nginx: <strong>{previewDiagnostics[d.id].nginxStatus}</strong></span>
                    )}
                    <span>Internal Health: <strong>{previewDiagnostics[d.id].internalHealth}</strong></span>
                    <span>Host Port: <strong>{previewDiagnostics[d.id].hostPortPublished ? `Published (${previewDiagnostics[d.id].publishedHostPort})` : 'Not Published'}</strong></span>
                    <span>TCP: <strong>{previewDiagnostics[d.id].tcpReachable ? 'Connected' : 'Refused'}</strong></span>
                    <span>HTTP: <strong>{previewDiagnostics[d.id].externalHttpReachable ? `OK (${previewDiagnostics[d.id].httpStatusCode || 200})` : 'No / Empty Response'}</strong></span>
                    <span>Preview: <strong>{previewDiagnostics[d.id].previewAvailable ? 'Available' : 'Blocked'}</strong></span>
                  </div>
                )}

                {d.errorMessage && (
                  <div style={{ padding: '8px 10px', borderRadius: '6px', backgroundColor: '#fef2f2', color: '#991b1b', fontSize: '0.8rem' }}>
                    {d.errorMessage}
                  </div>
                )}
              </div>
            );
          })}
        </div>
      )}

      {selectedDeployment && (
        <DeploymentDetailDrawer
          deployment={selectedDeployment}
          onClose={() => setSelectedDeployment(null)}
          onUpdated={(updated) => {
            setDeployments((prev) => prev.map((item) => (item.id === updated.id ? updated : item)));
          }}
        />
      )}
    </div>
  );
}
