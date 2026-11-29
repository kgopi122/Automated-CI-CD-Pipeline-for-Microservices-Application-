import { useState, useEffect, useCallback } from 'react';
import { useParams, Link, useNavigate } from 'react-router-dom';
import {
  ArrowLeft,
  Clock,
  GitBranch,
  GitCommit,
  User,
  AlertCircle,
  CheckCircle2,
  Loader2,
  XCircle,
  HelpCircle,
  StopCircle,
  RefreshCw,
  Layers,
  Radio,
  Rocket,
} from 'lucide-react';
import {
  buildService,
  BUILD_STATUSES,
} from '../services/buildService.js';
import { useBuildEventStream } from '../hooks/useBuildEventStream.js';
import StageProgressViewer from '../components/builds/StageProgressViewer.jsx';
import BuildLogViewer from '../components/builds/BuildLogViewer.jsx';
import DeployModal from '../components/deployments/DeployModal.jsx';

export default function BuildDetailPage() {
  const { buildId } = useParams();
  const navigate = useNavigate();

  const [build, setBuild] = useState(null);
  const [stages, setStages] = useState([]);
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [error, setError] = useState(null);
  const [logAvailableTrigger, setLogAvailableTrigger] = useState(0);

  // Cancellation modal & in-flight state
  const [cancelModalOpen, setCancelModalOpen] = useState(false);
  const [cancelling, setCancelling] = useState(false);
  const [cancelError, setCancelError] = useState(null);
  const [deployModalOpen, setDeployModalOpen] = useState(false);

  // Fetch full build details and stages via REST
  const loadBuildData = useCallback(async (isInitial = false) => {
    if (!buildId) return;
    if (isInitial) setLoading(true);
    else setRefreshing(true);
    setError(null);

    try {
      const [buildData, stageData] = await Promise.all([
        buildService.getBuild(buildId),
        buildService.getBuildStages(buildId),
      ]);
      setBuild(buildData);
      setStages(stageData || []);
    } catch (err) {
      if (err.response?.status === 404) {
        setError('Build not found or tenant access denied.');
      } else if (err.response?.status === 403) {
        setError('You do not have permission to view this build.');
      } else {
        setError(err.message || 'Failed to load build details');
      }
    } finally {
      setLoading(false);
      setRefreshing(false);
    }
  }, [buildId]);

  useEffect(() => {
    loadBuildData(true);
  }, [loadBuildData]);

  // SSE Handlers for live updates
  const handleStatusChange = useCallback((payload) => {
    setBuild((prev) => {
      if (!prev) return prev;
      return {
        ...prev,
        status: payload.status || prev.status,
        startedAt: payload.startedAt || prev.startedAt,
        completedAt: payload.completedAt || prev.completedAt,
        durationSeconds: payload.durationSeconds ?? prev.durationSeconds,
        errorMessage: payload.errorMessage || prev.errorMessage,
        imageTag: payload.imageTag || prev.imageTag,
      };
    });
  }, []);

  const handleStageUpdate = useCallback((stagePayload) => {
    setStages((prevStages) => {
      const stageName = stagePayload.stageName;
      const stageOrder = stagePayload.stageOrder;

      const idx = prevStages.findIndex(
        (s) => s.stageName === stageName || s.stageOrder === stageOrder
      );

      const updatedItem = {
        id: stagePayload.stageId,
        stageName: stagePayload.stageName,
        stageOrder: stagePayload.stageOrder,
        status: stagePayload.status,
        startedAt: stagePayload.startedAt,
        completedAt: stagePayload.completedAt,
        durationSeconds: stagePayload.durationSeconds,
        errorMessage: stagePayload.errorMessage,
      };

      if (idx >= 0) {
        const next = [...prevStages];
        next[idx] = { ...next[idx], ...updatedItem };
        return next;
      }
      return [...prevStages, updatedItem];
    });
  }, []);

  const handleLogAvailable = useCallback(() => {
    setLogAvailableTrigger((c) => c + 1);
  }, []);

  const handleReconcile = useCallback(() => {
    loadBuildData(false);
  }, [loadBuildData]);

  const isTerminal = buildService.isTerminal(build?.status);

  // Connect SSE live stream for active builds
  const { isConnected, streamError } = useBuildEventStream(
    buildId,
    {
      onStatusChange: handleStatusChange,
      onStageUpdate: handleStageUpdate,
      onLogAvailable: handleLogAvailable,
      onReconcile: handleReconcile,
    },
    !isTerminal && !loading
  );

  // Cancellation action
  const handleConfirmCancel = async () => {
    setCancelling(true);
    setCancelError(null);

    try {
      const response = await buildService.cancelBuild(buildId);
      setBuild(response);
      setCancelModalOpen(false);
      // Immediately refresh stage and log records
      loadBuildData(false);
    } catch (err) {
      if (err.response?.status === 409) {
        // Build already concluded
        setCancelError('Build could not be cancelled because it was already finished.');
        loadBuildData(false);
      } else {
        setCancelError(err.message || 'Failed to cancel build.');
      }
    } finally {
      setCancelling(false);
    }
  };

  const getStatusBadge = (status) => {
    switch (status) {
      case BUILD_STATUSES.SUCCESS:
        return {
          icon: CheckCircle2,
          color: '#16a34a',
          bg: '#f0fdf4',
          border: '#bbf7d0',
          label: 'Success',
        };
      case BUILD_STATUSES.BUILDING:
        return {
          icon: Loader2,
          color: '#2563eb',
          bg: '#eff6ff',
          border: '#bfdbfe',
          label: 'Building',
          spin: true,
        };
      case BUILD_STATUSES.QUEUED:
        return {
          icon: Clock,
          color: '#d97706',
          bg: '#fffbeb',
          border: '#fde68a',
          label: 'Queued',
        };
      case BUILD_STATUSES.TRIGGERING:
        return {
          icon: Loader2,
          color: '#0284c7',
          bg: '#f0f9ff',
          border: '#bae6fd',
          label: 'Triggering',
          spin: true,
        };
      case BUILD_STATUSES.PENDING:
        return {
          icon: Clock,
          color: '#64748b',
          bg: '#f8fafc',
          border: '#e2e8f0',
          label: 'Pending',
        };
      case BUILD_STATUSES.CANCELLATION_REQUESTED:
        return {
          icon: StopCircle,
          color: '#ea580c',
          bg: '#fff7ed',
          border: '#fed7aa',
          label: 'Cancelling...',
          spin: true,
        };
      case BUILD_STATUSES.ABORTED:
        return {
          icon: StopCircle,
          color: '#dc2626',
          bg: '#fef2f2',
          border: '#fecaca',
          label: 'Aborted',
        };
      case BUILD_STATUSES.FAILED:
        return {
          icon: XCircle,
          color: '#dc2626',
          bg: '#fef2f2',
          border: '#fecaca',
          label: 'Failed',
        };
      case BUILD_STATUSES.UNCERTAIN:
        return {
          icon: HelpCircle,
          color: '#d97706',
          bg: '#fffbeb',
          border: '#fde68a',
          label: 'Uncertain',
        };
      default:
        return {
          icon: Clock,
          color: '#64748b',
          bg: '#f8fafc',
          border: '#e2e8f0',
          label: status || 'Unknown',
        };
    }
  };

  if (loading) {
    return (
      <div style={{ maxWidth: '1200px', margin: '0 auto', padding: '32px 16px' }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: '8px', color: '#64748b' }}>
          <Loader2 size={20} className="spin-icon" />
          <span>Loading build details...</span>
        </div>
      </div>
    );
  }

  if (error || !build) {
    return (
      <div style={{ maxWidth: '1200px', margin: '0 auto', padding: '32px 16px' }}>
        <div
          style={{
            backgroundColor: '#ffffff',
            borderRadius: '8px',
            border: '1px solid #fecaca',
            padding: '32px',
            textAlign: 'center',
          }}
        >
          <AlertCircle size={40} color="#dc2626" style={{ margin: '0 auto 16px' }} />
          <h2 style={{ fontSize: '1.25rem', fontWeight: 600, color: '#0f172a', marginBottom: '8px' }}>
            Build Error
          </h2>
          <p style={{ color: '#64748b', marginBottom: '20px' }}>{error || 'Build record unavailable'}</p>
          <button
            onClick={() => navigate('/builds')}
            style={{
              backgroundColor: '#0f172a',
              color: '#ffffff',
              border: 'none',
              borderRadius: '6px',
              padding: '8px 16px',
              fontSize: '0.875rem',
              fontWeight: 500,
              cursor: 'pointer',
            }}
          >
            Back to Builds
          </button>
        </div>
      </div>
    );
  }

  const badge = getStatusBadge(build.status);
  const StatusIcon = badge.icon;
  const isCancellable = buildService.isCancellable(build.status);

  return (
    <div style={{ maxWidth: '1200px', margin: '0 auto', padding: '32px 16px' }}>
      {/* Top Navigation & Breadcrumb */}
      <div
        style={{
          display: 'flex',
          justifyContent: 'space-between',
          alignItems: 'center',
          marginBottom: '20px',
        }}
      >
        <Link
          to="/builds"
          style={{
            display: 'inline-flex',
            alignItems: 'center',
            gap: '6px',
            color: '#64748b',
            textDecoration: 'none',
            fontSize: '0.875rem',
            fontWeight: 500,
          }}
        >
          <ArrowLeft size={16} />
          <span>Back to Builds</span>
        </Link>

        {/* Live SSE Stream Indicator */}
        <div style={{ display: 'flex', alignItems: 'center', gap: '12px' }}>
          {!isTerminal && (
            <div
              style={{
                display: 'flex',
                alignItems: 'center',
                gap: '6px',
                fontSize: '0.75rem',
                color: isConnected ? '#16a34a' : '#d97706',
                backgroundColor: isConnected ? '#f0fdf4' : '#fffbeb',
                border: `1px solid ${isConnected ? '#bbf7d0' : '#fde68a'}`,
                padding: '4px 10px',
                borderRadius: '12px',
              }}
            >
              <Radio size={14} className={isConnected ? 'pulse-icon' : ''} />
              <span>{isConnected ? 'Live Stream Connected' : 'Connecting to Stream...'}</span>
            </div>
          )}

          {/* Refresh Action */}
          <button
            onClick={() => loadBuildData(false)}
            disabled={refreshing}
            title="Refresh build details"
            style={{
              display: 'flex',
              alignItems: 'center',
              gap: '6px',
              backgroundColor: '#ffffff',
              border: '1px solid #cbd5e1',
              borderRadius: '6px',
              padding: '6px 12px',
              fontSize: '0.8125rem',
              color: '#334155',
              cursor: refreshing ? 'not-allowed' : 'pointer',
            }}
          >
            <RefreshCw size={14} className={refreshing ? 'spin-icon' : ''} />
            <span>Refresh</span>
          </button>

          {/* Cancel Action */}
          {isCancellable && (
            <button
              onClick={() => setCancelModalOpen(true)}
              style={{
                display: 'flex',
                alignItems: 'center',
                gap: '6px',
                backgroundColor: '#fee2e2',
                color: '#dc2626',
                border: '1px solid #fecaca',
                borderRadius: '6px',
                padding: '6px 14px',
                fontSize: '0.8125rem',
                fontWeight: 600,
                cursor: 'pointer',
              }}
            >
              <StopCircle size={14} />
              <span>Cancel Build</span>
            </button>
          )}
        </div>
      </div>

      {/* Stream Error Notice */}
      {streamError && !isTerminal && (
        <div
          style={{
            backgroundColor: '#fffbeb',
            color: '#b45309',
            padding: '8px 16px',
            borderRadius: '6px',
            fontSize: '0.8125rem',
            marginBottom: '16px',
            border: '1px solid #fde68a',
            display: 'flex',
            alignItems: 'center',
            gap: '8px',
          }}
        >
          <AlertCircle size={16} />
          <span>Stream connection interrupted ({streamError}). Reconnecting and reconciling via REST...</span>
        </div>
      )}

      {/* Build Header Card */}
      <div
        style={{
          backgroundColor: '#ffffff',
          borderRadius: '8px',
          border: '1px solid #e2e8f0',
          padding: '24px',
          marginBottom: '24px',
          boxShadow: '0 1px 3px 0 rgba(0, 0, 0, 0.05)',
        }}
      >
        <div
          style={{
            display: 'flex',
            justifyContent: 'space-between',
            alignItems: 'flex-start',
            flexWrap: 'wrap',
            gap: '16px',
            marginBottom: '16px',
          }}
        >
          <div>
            <div style={{ display: 'flex', alignItems: 'center', gap: '10px', marginBottom: '6px' }}>
              <h1 style={{ fontSize: '1.5rem', fontWeight: 700, margin: 0, color: '#0f172a' }}>
                Build #{build.buildNumber || build.id}
              </h1>
              <div
                style={{
                  display: 'inline-flex',
                  alignItems: 'center',
                  gap: '6px',
                  backgroundColor: badge.bg,
                  color: badge.color,
                  border: `1px solid ${badge.border}`,
                  padding: '4px 10px',
                  borderRadius: '16px',
                  fontSize: '0.8125rem',
                  fontWeight: 600,
                }}
              >
                <StatusIcon size={14} className={badge.spin ? 'spin-icon' : ''} />
                <span>{badge.label}</span>
              </div>
            </div>

            <div style={{ fontSize: '0.875rem', color: '#64748b' }}>
              {build.pipelineName ? `${build.pipelineName} • ` : ''}
              {build.repositoryName || 'Platform Build'}
            </div>
          </div>

          {/* Timing details */}
          <div style={{ textAlign: 'right', minWidth: '180px' }}>
            <div style={{ fontSize: '0.8125rem', color: '#64748b', marginBottom: '2px' }}>
              Duration
            </div>
            <div style={{ fontSize: '1.25rem', fontWeight: 700, color: '#0f172a' }}>
              {build.durationSeconds != null ? `${build.durationSeconds}s` : '—'}
            </div>
            <div style={{ fontSize: '0.75rem', color: '#94a3b8' }}>
              Started: {build.startedAt ? new Date(build.startedAt).toLocaleTimeString() : 'Pending'}
            </div>
            {build.status === BUILD_STATUSES.SUCCESS && (
              <button
                type="button"
                onClick={() => setDeployModalOpen(true)}
                style={{
                  marginTop: '10px',
                  display: 'inline-flex',
                  alignItems: 'center',
                  gap: '6px',
                  padding: '8px 14px',
                  borderRadius: '8px',
                  border: 'none',
                  backgroundColor: '#2563eb',
                  color: '#ffffff',
                  fontWeight: 600,
                  fontSize: '0.85rem',
                  cursor: 'pointer',
                }}
              >
                <Rocket size={15} />
                Deploy to Local Docker
              </button>
            )}
          </div>
        </div>

        {/* Metadata Details Grid */}
        <div
          style={{
            display: 'grid',
            gridTemplateColumns: 'repeat(auto-fit, minmax(220px, 1fr))',
            gap: '16px',
            borderTop: '1px solid #f1f5f9',
            paddingTop: '16px',
          }}
        >
          <div style={{ display: 'flex', alignItems: 'center', gap: '8px', fontSize: '0.875rem' }}>
            <GitBranch size={16} color="#64748b" />
            <span style={{ color: '#64748b' }}>Branch:</span>
            <span style={{ fontWeight: 600, color: '#0f172a' }}>{build.branch || 'main'}</span>
          </div>

          <div style={{ display: 'flex', alignItems: 'center', gap: '8px', fontSize: '0.875rem' }}>
            <GitCommit size={16} color="#64748b" />
            <span style={{ color: '#64748b' }}>Commit:</span>
            <span style={{ fontFamily: 'monospace', fontWeight: 600, color: '#0f172a' }}>
              {build.commitHash ? build.commitHash.substring(0, 7) : '—'}
            </span>
          </div>

          <div style={{ display: 'flex', alignItems: 'center', gap: '8px', fontSize: '0.875rem' }}>
            <User size={16} color="#64748b" />
            <span style={{ color: '#64748b' }}>Triggered by:</span>
            <span style={{ fontWeight: 600, color: '#0f172a' }}>{build.commitAuthor || 'system'}</span>
          </div>

          {build.imageTag && (
            <div style={{ display: 'flex', alignItems: 'center', gap: '8px', fontSize: '0.875rem' }}>
              <Layers size={16} color="#64748b" />
              <span style={{ color: '#64748b' }}>Image:</span>
              <span style={{ fontFamily: 'monospace', color: '#0284c7' }}>{build.imageTag}</span>
            </div>
          )}
        </div>

        {/* Commit Message */}
        {build.commitMessage && (
          <div
            style={{
              marginTop: '12px',
              padding: '8px 12px',
              backgroundColor: '#f8fafc',
              borderRadius: '6px',
              fontSize: '0.8125rem',
              color: '#334155',
            }}
          >
            <span style={{ fontWeight: 600, marginRight: '6px' }}>Message:</span>
            <span>{build.commitMessage}</span>
          </div>
        )}

        {/* Diagnostic / Error message banner */}
        {build.errorMessage && (
          <div
            style={{
              marginTop: '16px',
              padding: '12px 16px',
              borderRadius: '6px',
              backgroundColor: '#fef2f2',
              border: '1px solid #fecaca',
              color: '#991b1b',
              fontSize: '0.875rem',
              display: 'flex',
              alignItems: 'flex-start',
              gap: '10px',
            }}
          >
            <AlertCircle size={18} style={{ flexShrink: 0, marginTop: '2px' }} />
            <div>
              <div style={{ fontWeight: 600, marginBottom: '2px' }}>Execution Diagnostic</div>
              <div style={{ wordBreak: 'break-word', fontFamily: 'monospace', fontSize: '0.8125rem' }}>
                {build.errorMessage}
              </div>
            </div>
          </div>
        )}
      </div>

      {/* Stage Progression Visualization */}
      <StageProgressViewer stages={stages} />

      {/* Progressive Log Viewer */}
      <BuildLogViewer
        buildId={buildId}
        isBuildTerminal={isTerminal}
        logAvailableTrigger={logAvailableTrigger}
      />

      {/* Cancellation Confirmation Modal */}
      {cancelModalOpen && (
        <div
          style={{
            position: 'fixed',
            inset: 0,
            backgroundColor: 'rgba(15, 23, 42, 0.6)',
            zIndex: 100,
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'center',
            padding: '16px',
          }}
        >
          <div
            style={{
              backgroundColor: '#ffffff',
              borderRadius: '8px',
              maxWidth: '460px',
              width: '100%',
              padding: '24px',
              boxShadow: '0 20px 25px -5px rgba(0, 0, 0, 0.1)',
            }}
          >
            <div style={{ display: 'flex', alignItems: 'center', gap: '12px', marginBottom: '16px' }}>
              <div
                style={{
                  width: '40px',
                  height: '40px',
                  borderRadius: '20px',
                  backgroundColor: '#fee2e2',
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'center',
                  color: '#dc2626',
                }}
              >
                <StopCircle size={22} />
              </div>
              <h3 style={{ margin: 0, fontSize: '1.125rem', fontWeight: 600, color: '#0f172a' }}>
                Confirm Build Cancellation
              </h3>
            </div>

            <p style={{ color: '#475569', fontSize: '0.875rem', lineHeight: '1.5', margin: '0 0 16px' }}>
              Are you sure you want to cancel Build #{build.buildNumber || build.id}? Active steps on the
              remote builder will be gracefully stopped and concurrency permits will be safely released.
            </p>

            {cancelError && (
              <div
                style={{
                  backgroundColor: '#fef2f2',
                  color: '#991b1b',
                  padding: '8px 12px',
                  borderRadius: '6px',
                  fontSize: '0.8125rem',
                  marginBottom: '16px',
                  border: '1px solid #fecaca',
                }}
              >
                {cancelError}
              </div>
            )}

            <div style={{ display: 'flex', justifyContent: 'flex-end', gap: '12px' }}>
              <button
                type="button"
                onClick={() => setCancelModalOpen(false)}
                disabled={cancelling}
                style={{
                  backgroundColor: '#ffffff',
                  border: '1px solid #cbd5e1',
                  color: '#475569',
                  borderRadius: '6px',
                  padding: '8px 16px',
                  fontSize: '0.875rem',
                  fontWeight: 500,
                  cursor: 'pointer',
                }}
              >
                Keep Running
              </button>
              <button
                type="button"
                onClick={handleConfirmCancel}
                disabled={cancelling}
                style={{
                  backgroundColor: '#dc2626',
                  border: 'none',
                  color: '#ffffff',
                  borderRadius: '6px',
                  padding: '8px 16px',
                  fontSize: '0.875rem',
                  fontWeight: 600,
                  cursor: cancelling ? 'not-allowed' : 'pointer',
                  display: 'flex',
                  alignItems: 'center',
                  gap: '6px',
                }}
              >
                {cancelling ? (
                  <>
                    <Loader2 size={16} className="spin-icon" />
                    <span>Cancelling...</span>
                  </>
                ) : (
                  <span>Yes, Cancel Build</span>
                )}
              </button>
            </div>
          </div>
        </div>
      )}

      <DeployModal
        buildId={build?.id}
        isOpen={deployModalOpen}
        onClose={() => setDeployModalOpen(false)}
        onDeployed={() => navigate('/deployments')}
      />
    </div>
  );
}
