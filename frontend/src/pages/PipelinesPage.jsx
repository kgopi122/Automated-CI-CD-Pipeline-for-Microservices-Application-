import { useState, useEffect, useCallback, useMemo } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  PlayCircle,
  Play,
  GitBranch,
  Layers,
  AlertTriangle,
  AlertCircle,
  CheckCircle2,
  Loader2,
  RefreshCw,
  ShieldAlert,
  GitCommit,
  User,
  X,
  Info,
  Lock,
} from 'lucide-react';
import {
  pipelineService,
  PIPELINE_STATUSES,
  DISCOVERY_STATUSES,
} from '../services/pipelineService.js';
import { useAuth } from '../hooks/useAuth.js';

export default function PipelinesPage() {
  const { user } = useAuth();
  const navigate = useNavigate();

  const [pipelines, setPipelines] = useState([]);
  const [discoveryMetadata, setDiscoveryMetadata] = useState(null);
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [error, setError] = useState(null);

  // Trigger Build Modal state
  const [triggerModalOpen, setTriggerModalOpen] = useState(false);
  const [selectedPipelineId, setSelectedPipelineId] = useState('');
  const [branch, setBranch] = useState('main');
  const [commitHash, setCommitHash] = useState('');
  const [commitMessage, setCommitMessage] = useState('');
  const [commitAuthor, setCommitAuthor] = useState('');
  const [triggerSubmitting, setTriggerSubmitting] = useState(false);
  const [triggerError, setTriggerError] = useState(null);
  const [triggerSuccessMessage, setTriggerSuccessMessage] = useState(null);

  const loadData = useCallback(async (isRefresh = false) => {
    if (isRefresh) setRefreshing(true);
    else setLoading(true);
    setError(null);

    try {
      const pipelineList = await pipelineService.listPipelines();
      setPipelines(pipelineList || []);
      setDiscoveryMetadata(pipelineList?.discoveryMetadata || null);
    } catch (err) {
      setError(err.message || 'Failed to load pipeline configurations');
    } finally {
      setLoading(false);
      setRefreshing(false);
    }
  }, []);

  useEffect(() => {
    loadData();
  }, [loadData]);

  // Unambiguous pipelines with verified backend Pipeline.id eligible to trigger
  const triggerablePipelines = useMemo(() => {
    return pipelines.filter((p) => p.canTrigger && p.pipelineId != null && !p.isAmbiguous && !p.isDiscoveryIncomplete);
  }, [pipelines]);

  // Open trigger modal with preselected pipeline (must be triggerable)
  const handleOpenTriggerModal = (pipeline) => {
    if (!pipeline || !pipeline.canTrigger || pipeline.pipelineId == null) {
      return;
    }
    setSelectedPipelineId(String(pipeline.pipelineId));
    setBranch(pipeline.defaultBranch || 'main');
    setCommitHash('');
    setCommitMessage('Manual build trigger via platform console');
    setCommitAuthor(user?.fullName || user?.username || 'system');
    setTriggerError(null);
    setTriggerSuccessMessage(null);
    setTriggerModalOpen(true);
  };

  // When pipeline selection changes in trigger modal, update default branch
  const handlePipelineSelectChange = (e) => {
    const pId = e.target.value;
    setSelectedPipelineId(pId);
    const found = pipelines.find((p) => String(p.pipelineId) === String(pId));
    if (found) {
      setBranch(found.defaultBranch || 'main');
    }
  };

  // Submit build trigger to backend API using verified Pipeline.id
  const handleTriggerSubmit = async (e) => {
    e.preventDefault();
    if (!selectedPipelineId) {
      setTriggerError('Please select an unambiguous pipeline with a verified backend pipeline ID.');
      return;
    }
    if (!branch || !branch.trim()) {
      setTriggerError('Branch name is required.');
      return;
    }

    const selectedPipeline = pipelines.find((p) => String(p.pipelineId) === String(selectedPipelineId));
    if (!selectedPipeline || !selectedPipeline.canTrigger) {
      setTriggerError('Cannot trigger build: selected pipeline is ambiguous, incomplete, or lacks a verified backend pipeline ID.');
      return;
    }

    setTriggerSubmitting(true);
    setTriggerError(null);
    setTriggerSuccessMessage(null);

    try {
      const response = await pipelineService.triggerBuild({
        pipelineId: Number(selectedPipelineId),
        hasVerifiedPipeline: true,
        canTrigger: true,
        isAmbiguous: false,
        isDiscoveryIncomplete: false,
        branch: branch.trim(),
        commitHash: commitHash.trim() || undefined,
        commitMessage: commitMessage.trim() || undefined,
        commitAuthor: commitAuthor.trim() || undefined,
      });

      // ONLY navigate when a valid build record with an ID is returned by the backend
      if (response && response.id != null) {
        setTriggerSuccessMessage(`Build #${response.buildNumber || response.id} admitted. Navigating...`);
        setTimeout(() => {
          navigate(`/builds/${response.id}`);
        }, 600);
      } else {
        setTriggerError('Backend returned an unexpected response without a build ID.');
      }
    } catch (err) {
      // Capture actual backend error responses accurately
      if (err.response?.status === 503) {
        const serverMsg = err.response.data?.message || err.message;
        setTriggerError(`Build Admission Rejected (503): ${serverMsg}`);
      } else if (err.response?.status === 409) {
        const conflictMsg = err.response.data?.message || 'Build concurrency limit exceeded or active build conflict.';
        setTriggerError(`Conflict (409): ${conflictMsg}`);
      } else if (err.response?.status === 404) {
        setTriggerError(`Not Found (404): ${err.response.data?.message || 'Pipeline does not exist in backend database or access denied.'}`);
      } else if (err.response?.status === 400) {
        const validation = err.response.data?.validationErrors
          ? Object.entries(err.response.data.validationErrors).map(([k, v]) => `${k}: ${v}`).join(', ')
          : err.response.data?.message || 'Invalid request payload';
        setTriggerError(`Validation Error (400): ${validation}`);
      } else {
        setTriggerError(err.message || 'Failed to trigger build');
      }
    } finally {
      setTriggerSubmitting(false);
    }
  };

  const getStatusBadge = (status) => {
    switch (status) {
      case PIPELINE_STATUSES.SUCCESS:
        return { color: '#16a34a', bg: '#f0fdf4', border: '#bbf7d0', label: 'Idle / Ready' };
      case PIPELINE_STATUSES.RUNNING:
        return { color: '#2563eb', bg: '#eff6ff', border: '#bfdbfe', label: 'Running', spin: true };
      case PIPELINE_STATUSES.FAILED:
        return { color: '#dc2626', bg: '#fef2f2', border: '#fecaca', label: 'Failed' };
      case PIPELINE_STATUSES.IDLE:
      default:
        return { color: '#64748b', bg: '#f8fafc', border: '#e2e8f0', label: 'Idle' };
    }
  };

  return (
    <div style={{ maxWidth: '1200px', margin: '0 auto', padding: '32px 16px' }}>
      {/* Platform Admission Gate Security Notice */}
      <div
        style={{
          backgroundColor: '#fffbeb',
          border: '1px solid #fde68a',
          borderRadius: '8px',
          padding: '14px 18px',
          marginBottom: '16px',
          display: 'flex',
          alignItems: 'flex-start',
          gap: '12px',
        }}
      >
        <ShieldAlert size={20} color="#d97706" style={{ flexShrink: 0, marginTop: '2px' }} />
        <div style={{ fontSize: '0.875rem', color: '#92400e', lineHeight: '1.4' }}>
          <span style={{ fontWeight: 600 }}>Build Admission Gate Status: LOCKED (RECOVERY_REQUIRED)</span>
          <p style={{ margin: '4px 0 0', color: '#b45309', fontSize: '0.8125rem' }}>
            New build execution requests will be safely evaluated against the backend platform admission gate.
            If the cluster gate is locked, the backend will return a 503 rejection without modifying builder state.
          </p>
        </div>
      </div>

      {/* Incomplete Discovery Notice */}
      {discoveryMetadata?.isDiscoveryIncomplete && (
        <div
          style={{
            backgroundColor: '#fff7ed',
            border: '1px solid #fed7aa',
            borderRadius: '8px',
            padding: '14px 18px',
            marginBottom: '16px',
            display: 'flex',
            alignItems: 'flex-start',
            gap: '12px',
          }}
        >
          <AlertTriangle size={18} color="#ea580c" style={{ flexShrink: 0, marginTop: '2px' }} />
          <div style={{ fontSize: '0.8125rem', color: '#9a3412', lineHeight: '1.45' }}>
            <span style={{ fontWeight: 600 }}>Incomplete Historical Discovery Notice</span>
            <p style={{ margin: '4px 0 0' }}>
              Build history discovery is incomplete ({discoveryMetadata.reasonIncomplete || discoveryMetadata.discoveryError || 'additional pages exist'}).
              To prevent false claims of unambiguous pipeline identity or executing the wrong pipeline,
              build triggering is safely disabled for all selections until complete build history can be retrieved.
            </p>
          </div>
        </div>
      )}

      {/* Pipeline Identity & Discovery Scope Notice */}
      <div
        style={{
          backgroundColor: '#eff6ff',
          border: '1px solid #bfdbfe',
          borderRadius: '8px',
          padding: '14px 18px',
          marginBottom: '24px',
          display: 'flex',
          alignItems: 'flex-start',
          gap: '12px',
        }}
      >
        <Info size={18} color="#2563eb" style={{ flexShrink: 0, marginTop: '2px' }} />
        <div style={{ fontSize: '0.8125rem', color: '#1e40af', lineHeight: '1.45' }}>
          <span style={{ fontWeight: 600 }}>Pipeline Discovery Scope & Ambiguity Guardrails</span>
          <p style={{ margin: '4px 0 0', color: '#1e3a8a' }}>
            Pipelines below are extracted from paginated historical build records and linked repositories.
            Each pipeline is deduplicated by its backend <code>Pipeline.id</code>. Where repositories
            have multiple pipelines, each is presented individually. Triggering is enabled only when
            historical discovery is complete and the pipeline identity is unambiguous.
          </p>
        </div>
      </div>

      {/* Header Bar */}
      <div
        style={{
          display: 'flex',
          justifyContent: 'space-between',
          alignItems: 'center',
          flexWrap: 'wrap',
          gap: '16px',
          marginBottom: '24px',
        }}
      >
        <div>
          <h1 style={{ fontSize: '1.75rem', fontWeight: 700, margin: 0, color: '#0f172a' }}>
            Pipelines
          </h1>
          <p style={{ margin: '4px 0 0', color: '#64748b', fontSize: '0.875rem' }}>
            View discovered continuous integration pipelines and trigger verified builds.
          </p>
        </div>

        <div style={{ display: 'flex', alignItems: 'center', gap: '12px' }}>
          {/* Refresh Action */}
          <button
            onClick={() => loadData(true)}
            disabled={refreshing || loading}
            title="Refresh pipeline discovery"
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
              cursor: refreshing || loading ? 'not-allowed' : 'pointer',
            }}
          >
            <RefreshCw size={14} className={refreshing ? 'spin-icon' : ''} />
            <span>Refresh</span>
          </button>

          {/* Trigger Build Action */}
          <button
            onClick={() => {
              if (triggerablePipelines.length > 0) {
                handleOpenTriggerModal(triggerablePipelines[0]);
              }
            }}
            disabled={loading || triggerablePipelines.length === 0}
            title={
              triggerablePipelines.length === 0
                ? 'No unambiguous verified pipelines are available to trigger.'
                : 'Trigger build for an unambiguous verified pipeline'
            }
            style={{
              display: 'flex',
              alignItems: 'center',
              gap: '6px',
              backgroundColor: '#2563eb',
              color: '#ffffff',
              border: 'none',
              borderRadius: '6px',
              padding: '6px 14px',
              fontSize: '0.8125rem',
              fontWeight: 600,
              cursor: loading || triggerablePipelines.length === 0 ? 'not-allowed' : 'pointer',
              opacity: loading || triggerablePipelines.length === 0 ? 0.6 : 1,
            }}
          >
            <Play size={14} />
            <span>Trigger Build</span>
          </button>
        </div>
      </div>

      {/* Error Notice */}
      {error && (
        <div
          style={{
            backgroundColor: '#fef2f2',
            color: '#991b1b',
            border: '1px solid #fecaca',
            borderRadius: '6px',
            padding: '12px 16px',
            marginBottom: '20px',
            display: 'flex',
            alignItems: 'center',
            gap: '8px',
          }}
        >
          <AlertCircle size={18} />
          <span style={{ fontSize: '0.875rem' }}>{error}</span>
        </div>
      )}

      {/* Pipelines List */}
      <div
        style={{
          backgroundColor: '#ffffff',
          borderRadius: '8px',
          border: '1px solid #e2e8f0',
          overflow: 'hidden',
          boxShadow: '0 1px 3px 0 rgba(0, 0, 0, 0.05)',
        }}
      >
        {loading ? (
          <div
            style={{
              padding: '48px 16px',
              textAlign: 'center',
              color: '#64748b',
              display: 'flex',
              flexDirection: 'column',
              alignItems: 'center',
              gap: '12px',
            }}
          >
            <Loader2 size={24} className="spin-icon" color="#2563eb" />
            <span style={{ fontSize: '0.875rem' }}>Evaluating paginated pipeline discovery...</span>
          </div>
        ) : pipelines.length === 0 ? (
          <div
            style={{
              padding: '64px 16px',
              textAlign: 'center',
              color: '#64748b',
              display: 'flex',
              flexDirection: 'column',
              alignItems: 'center',
              gap: '12px',
            }}
          >
            <PlayCircle size={40} color="#94a3b8" />
            <h3 style={{ margin: 0, fontSize: '1rem', fontWeight: 600, color: '#0f172a' }}>
              No pipelines discovered
            </h3>
            <p style={{ margin: 0, fontSize: '0.875rem', maxWidth: '420px', lineHeight: '1.4' }}>
              Link a repository from the <strong>Repositories</strong> tab to register it with the CI/CD platform.
            </p>
          </div>
        ) : (
          <div style={{ overflowX: 'auto' }}>
            <table style={{ width: '100%', borderCollapse: 'collapse', textAlign: 'left' }}>
              <thead>
                <tr
                  style={{
                    backgroundColor: '#f8fafc',
                    borderBottom: '1px solid #e2e8f0',
                    fontSize: '0.75rem',
                    color: '#64748b',
                    textTransform: 'uppercase',
                    letterSpacing: '0.05em',
                  }}
                >
                  <th style={{ padding: '12px 16px' }}>Pipeline</th>
                  <th style={{ padding: '12px 16px' }}>Repository</th>
                  <th style={{ padding: '12px 16px' }}>Pipeline ID</th>
                  <th style={{ padding: '12px 16px' }}>Discovery Status</th>
                  <th style={{ padding: '12px 16px' }}>Default Branch</th>
                  <th style={{ padding: '12px 16px' }}>Status</th>
                  <th style={{ padding: '12px 16px', textAlign: 'right' }}>Actions</th>
                </tr>
              </thead>
              <tbody style={{ fontSize: '0.875rem', color: '#0f172a' }}>
                {pipelines.map((pipeline) => {
                  const badge = getStatusBadge(pipeline.status);

                  return (
                    <tr
                      key={pipeline.id}
                      data-testid={`pipeline-row-${pipeline.id}`}
                      style={{
                        borderBottom: '1px solid #f1f5f9',
                        transition: 'background-color 0.15s ease',
                      }}
                    >
                      {/* Name */}
                      <td style={{ padding: '14px 16px', fontWeight: 600 }}>
                        <div style={{ display: 'flex', alignItems: 'center', gap: '8px' }}>
                          <PlayCircle size={16} color={pipeline.canTrigger ? '#2563eb' : '#94a3b8'} />
                          <div>
                            <div>{pipeline.name}</div>
                            {pipeline.totalBuildsCount > 0 && (
                              <div style={{ fontSize: '0.75rem', color: '#64748b', fontWeight: 400 }}>
                                {pipeline.totalBuildsCount} historical build{pipeline.totalBuildsCount === 1 ? '' : 's'} recorded
                              </div>
                            )}
                          </div>
                        </div>
                      </td>

                      {/* Repository (Repo ID) */}
                      <td style={{ padding: '14px 16px', color: '#334155' }}>
                        <div style={{ display: 'flex', alignItems: 'center', gap: '6px' }}>
                          <Layers size={14} color="#64748b" />
                          <span>{pipeline.repositoryName || 'Repository'}</span>
                          {pipeline.repositoryId != null && (
                            <span style={{ fontSize: '0.75rem', color: '#64748b', fontFamily: 'monospace' }}>
                              (repo #{pipeline.repositoryId})
                            </span>
                          )}
                        </div>
                      </td>

                      {/* Pipeline ID */}
                      <td style={{ padding: '14px 16px' }}>
                        {pipeline.hasVerifiedPipeline && pipeline.pipelineId != null ? (
                          <span
                            style={{
                              display: 'inline-flex',
                              alignItems: 'center',
                              gap: '4px',
                              backgroundColor: '#f0fdf4',
                              color: '#166534',
                              border: '1px solid #bbf7d0',
                              padding: '2px 8px',
                              borderRadius: '12px',
                              fontSize: '0.75rem',
                              fontWeight: 600,
                              fontFamily: 'monospace',
                            }}
                          >
                            <CheckCircle2 size={12} />
                            <span>Pipeline #{pipeline.pipelineId}</span>
                          </span>
                        ) : (
                          <span
                            title={pipeline.statusExplanation}
                            style={{
                              display: 'inline-flex',
                              alignItems: 'center',
                              gap: '4px',
                              backgroundColor: '#f1f5f9',
                              color: '#64748b',
                              border: '1px solid #cbd5e1',
                              padding: '2px 8px',
                              borderRadius: '12px',
                              fontSize: '0.75rem',
                              fontWeight: 500,
                            }}
                          >
                            <Lock size={12} />
                            <span>Unverified</span>
                          </span>
                        )}
                      </td>

                      {/* Discovery Status */}
                      <td style={{ padding: '14px 16px' }}>
                        {pipeline.discoveryStatus === DISCOVERY_STATUSES.AMBIGUOUS_MULTIPLE_PIPELINES && (
                          <span
                            title={pipeline.statusExplanation}
                            style={{
                              display: 'inline-flex',
                              alignItems: 'center',
                              gap: '4px',
                              backgroundColor: '#fffbeb',
                              color: '#b45309',
                              border: '1px solid #fde68a',
                              padding: '2px 8px',
                              borderRadius: '4px',
                              fontSize: '0.75rem',
                              fontWeight: 500,
                            }}
                          >
                            Ambiguous (Multi-Pipeline)
                          </span>
                        )}
                        {pipeline.discoveryStatus === DISCOVERY_STATUSES.VERIFIED_HISTORICAL && (
                          <span
                            title={pipeline.statusExplanation}
                            style={{
                              display: 'inline-flex',
                              alignItems: 'center',
                              gap: '4px',
                              backgroundColor: '#f0fdf4',
                              color: '#15803d',
                              border: '1px solid #bbf7d0',
                              padding: '2px 8px',
                              borderRadius: '4px',
                              fontSize: '0.75rem',
                              fontWeight: 500,
                            }}
                          >
                            Verified Historical
                          </span>
                        )}
                        {pipeline.discoveryStatus === DISCOVERY_STATUSES.INCOMPLETE_DISCOVERY && (
                          <span
                            title={pipeline.statusExplanation}
                            style={{
                              display: 'inline-flex',
                              alignItems: 'center',
                              gap: '4px',
                              backgroundColor: '#fff7ed',
                              color: '#c2410c',
                              border: '1px solid #fed7aa',
                              padding: '2px 8px',
                              borderRadius: '4px',
                              fontSize: '0.75rem',
                              fontWeight: 500,
                            }}
                          >
                            Incomplete Discovery
                          </span>
                        )}
                        {pipeline.discoveryStatus === DISCOVERY_STATUSES.UNVERIFIED_NO_BUILDS && (
                          <span
                            title={pipeline.statusExplanation}
                            style={{
                              display: 'inline-flex',
                              alignItems: 'center',
                              gap: '4px',
                              backgroundColor: '#f8fafc',
                              color: '#64748b',
                              border: '1px solid #e2e8f0',
                              padding: '2px 8px',
                              borderRadius: '4px',
                              fontSize: '0.75rem',
                              fontWeight: 500,
                            }}
                          >
                            No Builds Found
                          </span>
                        )}
                      </td>

                      {/* Default Branch */}
                      <td style={{ padding: '14px 16px' }}>
                        <div style={{ display: 'flex', alignItems: 'center', gap: '6px' }}>
                          <GitBranch size={14} color="#64748b" />
                          <span style={{ fontFamily: 'monospace' }}>{pipeline.defaultBranch || 'main'}</span>
                        </div>
                      </td>

                      {/* Status */}
                      <td style={{ padding: '14px 16px' }}>
                        <span
                          style={{
                            display: 'inline-flex',
                            alignItems: 'center',
                            gap: '4px',
                            backgroundColor: badge.bg,
                            color: badge.color,
                            border: `1px solid ${badge.border}`,
                            padding: '2px 8px',
                            borderRadius: '12px',
                            fontSize: '0.75rem',
                            fontWeight: 600,
                          }}
                        >
                          {badge.label}
                        </span>
                      </td>

                      {/* Actions */}
                      <td style={{ padding: '14px 16px', textAlign: 'right' }}>
                        {pipeline.canTrigger ? (
                          <button
                            onClick={() => handleOpenTriggerModal(pipeline)}
                            style={{
                              display: 'inline-flex',
                              alignItems: 'center',
                              gap: '4px',
                              backgroundColor: '#eff6ff',
                              border: '1px solid #bfdbfe',
                              color: '#1d4ed8',
                              borderRadius: '4px',
                              padding: '4px 10px',
                              fontSize: '0.75rem',
                              fontWeight: 600,
                              cursor: 'pointer',
                            }}
                          >
                            <Play size={12} />
                            <span>Trigger</span>
                          </button>
                        ) : (
                          <button
                            disabled
                            title={pipeline.statusExplanation}
                            style={{
                              display: 'inline-flex',
                              alignItems: 'center',
                              gap: '4px',
                              backgroundColor: '#f1f5f9',
                              border: '1px solid #e2e8f0',
                              color: '#94a3b8',
                              borderRadius: '4px',
                              padding: '4px 10px',
                              fontSize: '0.75rem',
                              fontWeight: 500,
                              cursor: 'not-allowed',
                            }}
                          >
                            <Lock size={12} />
                            <span>Trigger Disabled</span>
                          </button>
                        )}
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </div>

      {/* Trigger Build Modal */}
      {triggerModalOpen && (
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
              maxWidth: '520px',
              width: '100%',
              padding: '24px',
              boxShadow: '0 20px 25px -5px rgba(0, 0, 0, 0.1)',
            }}
          >
            <div
              style={{
                display: 'flex',
                justifyContent: 'space-between',
                alignItems: 'center',
                marginBottom: '16px',
              }}
            >
              <div style={{ display: 'flex', alignItems: 'center', gap: '8px' }}>
                <PlayCircle size={20} color="#2563eb" />
                <h3 style={{ margin: 0, fontSize: '1.125rem', fontWeight: 600, color: '#0f172a' }}>
                  Trigger Pipeline Build
                </h3>
              </div>
              <button
                onClick={() => setTriggerModalOpen(false)}
                style={{
                  background: 'none',
                  border: 'none',
                  cursor: 'pointer',
                  color: '#64748b',
                }}
              >
                <X size={18} />
              </button>
            </div>

            {/* Admission Gate Notice in Modal */}
            <div
              style={{
                backgroundColor: '#fffbeb',
                border: '1px solid #fde68a',
                borderRadius: '6px',
                padding: '10px 12px',
                fontSize: '0.75rem',
                color: '#92400e',
                marginBottom: '16px',
              }}
            >
              <span style={{ fontWeight: 600 }}>Note:</span> Build requests pass directly to the platform
              admission gate. If the gate is locked, the backend will reject execution with a 503 response.
            </div>

            {triggerError && (
              <div
                style={{
                  backgroundColor: '#fef2f2',
                  border: '1px solid #fecaca',
                  color: '#991b1b',
                  borderRadius: '6px',
                  padding: '10px 14px',
                  fontSize: '0.8125rem',
                  marginBottom: '16px',
                  display: 'flex',
                  alignItems: 'flex-start',
                  gap: '8px',
                }}
              >
                <AlertTriangle size={16} style={{ flexShrink: 0, marginTop: '2px' }} />
                <span style={{ wordBreak: 'break-word' }}>{triggerError}</span>
              </div>
            )}

            {triggerSuccessMessage && (
              <div
                style={{
                  backgroundColor: '#f0fdf4',
                  border: '1px solid #bbf7d0',
                  color: '#166534',
                  borderRadius: '6px',
                  padding: '10px 14px',
                  fontSize: '0.8125rem',
                  marginBottom: '16px',
                  display: 'flex',
                  alignItems: 'center',
                  gap: '8px',
                }}
              >
                <CheckCircle2 size={16} />
                <span>{triggerSuccessMessage}</span>
              </div>
            )}

            <form onSubmit={handleTriggerSubmit}>
              {/* Pipeline Selection */}
              <div style={{ marginBottom: '14px' }}>
                <label
                  htmlFor="pipeline-select"
                  style={{ display: 'block', fontSize: '0.8125rem', fontWeight: 600, color: '#334155', marginBottom: '4px' }}
                >
                  Select Pipeline <span style={{ color: '#dc2626' }}>*</span>
                </label>
                <select
                  id="pipeline-select"
                  value={selectedPipelineId}
                  onChange={handlePipelineSelectChange}
                  required
                  style={{
                    width: '100%',
                    padding: '8px 12px',
                    borderRadius: '6px',
                    border: '1px solid #cbd5e1',
                    fontSize: '0.875rem',
                    color: '#0f172a',
                    backgroundColor: '#ffffff',
                  }}
                >
                  <option value="">-- Choose Pipeline --</option>
                  {triggerablePipelines.map((p) => (
                    <option key={p.pipelineId} value={p.pipelineId}>
                      {p.name} (Pipeline #{p.pipelineId} • {p.repositoryName})
                    </option>
                  ))}
                </select>
                {triggerablePipelines.length === 0 && (
                  <p style={{ margin: '4px 0 0', fontSize: '0.75rem', color: '#b45309' }}>
                    No unambiguous verified backend pipeline entities are currently eligible to trigger.
                  </p>
                )}
              </div>

              {/* Branch */}
              <div style={{ marginBottom: '14px' }}>
                <label
                  htmlFor="branch-input"
                  style={{ display: 'block', fontSize: '0.8125rem', fontWeight: 600, color: '#334155', marginBottom: '4px' }}
                >
                  Target Branch <span style={{ color: '#dc2626' }}>*</span>
                </label>
                <div style={{ position: 'relative' }}>
                  <GitBranch
                    size={16}
                    color="#64748b"
                    style={{ position: 'absolute', left: '10px', top: '10px' }}
                  />
                  <input
                    id="branch-input"
                    type="text"
                    value={branch}
                    onChange={(e) => setBranch(e.target.value)}
                    required
                    placeholder="main"
                    style={{
                      width: '100%',
                      padding: '8px 12px 8px 34px',
                      borderRadius: '6px',
                      border: '1px solid #cbd5e1',
                      fontSize: '0.875rem',
                      color: '#0f172a',
                      boxSizing: 'border-box',
                    }}
                  />
                </div>
              </div>

              {/* Commit Hash */}
              <div style={{ marginBottom: '14px' }}>
                <label
                  htmlFor="commit-input"
                  style={{ display: 'block', fontSize: '0.8125rem', fontWeight: 600, color: '#334155', marginBottom: '4px' }}
                >
                  Commit Hash <span style={{ fontSize: '0.75rem', color: '#64748b' }}>(Optional)</span>
                </label>
                <div style={{ position: 'relative' }}>
                  <GitCommit
                    size={16}
                    color="#64748b"
                    style={{ position: 'absolute', left: '10px', top: '10px' }}
                  />
                  <input
                    id="commit-input"
                    type="text"
                    value={commitHash}
                    onChange={(e) => setCommitHash(e.target.value)}
                    placeholder="HEAD (or 40-character SHA)"
                    style={{
                      width: '100%',
                      padding: '8px 12px 8px 34px',
                      borderRadius: '6px',
                      border: '1px solid #cbd5e1',
                      fontSize: '0.875rem',
                      fontFamily: 'monospace',
                      color: '#0f172a',
                      boxSizing: 'border-box',
                    }}
                  />
                </div>
              </div>

              {/* Commit Message */}
              <div style={{ marginBottom: '14px' }}>
                <label
                  htmlFor="message-input"
                  style={{ display: 'block', fontSize: '0.8125rem', fontWeight: 600, color: '#334155', marginBottom: '4px' }}
                >
                  Commit Message <span style={{ fontSize: '0.75rem', color: '#64748b' }}>(Optional)</span>
                </label>
                <input
                  id="message-input"
                  type="text"
                  value={commitMessage}
                  onChange={(e) => setCommitMessage(e.target.value)}
                  placeholder="Manual trigger"
                  style={{
                    width: '100%',
                    padding: '8px 12px',
                    borderRadius: '6px',
                    border: '1px solid #cbd5e1',
                    fontSize: '0.875rem',
                    color: '#0f172a',
                    boxSizing: 'border-box',
                  }}
                />
              </div>

              {/* Commit Author */}
              <div style={{ marginBottom: '20px' }}>
                <label
                  htmlFor="author-input"
                  style={{ display: 'block', fontSize: '0.8125rem', fontWeight: 600, color: '#334155', marginBottom: '4px' }}
                >
                  Trigger Author <span style={{ fontSize: '0.75rem', color: '#64748b' }}>(Optional)</span>
                </label>
                <div style={{ position: 'relative' }}>
                  <User
                    size={16}
                    color="#64748b"
                    style={{ position: 'absolute', left: '10px', top: '10px' }}
                  />
                  <input
                    id="author-input"
                    type="text"
                    value={commitAuthor}
                    onChange={(e) => setCommitAuthor(e.target.value)}
                    placeholder="username"
                    style={{
                      width: '100%',
                      padding: '8px 12px 8px 34px',
                      borderRadius: '6px',
                      border: '1px solid #cbd5e1',
                      fontSize: '0.875rem',
                      color: '#0f172a',
                      boxSizing: 'border-box',
                    }}
                  />
                </div>
              </div>

              {/* Modal Buttons */}
              <div style={{ display: 'flex', justifyContent: 'flex-end', gap: '12px' }}>
                <button
                  type="button"
                  onClick={() => setTriggerModalOpen(false)}
                  disabled={triggerSubmitting}
                  style={{
                    backgroundColor: '#ffffff',
                    border: '1px solid #cbd5e1',
                    color: '#475569',
                    borderRadius: '6px',
                    padding: '8px 16px',
                    fontSize: '0.875rem',
                    cursor: 'pointer',
                  }}
                >
                  Cancel
                </button>
                <button
                  type="submit"
                  disabled={triggerSubmitting || !selectedPipelineId || triggerablePipelines.length === 0}
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    gap: '6px',
                    backgroundColor: '#2563eb',
                    border: 'none',
                    color: '#ffffff',
                    borderRadius: '6px',
                    padding: '8px 18px',
                    fontSize: '0.875rem',
                    fontWeight: 600,
                    cursor: triggerSubmitting || !selectedPipelineId || triggerablePipelines.length === 0 ? 'not-allowed' : 'pointer',
                    opacity: triggerSubmitting || !selectedPipelineId || triggerablePipelines.length === 0 ? 0.6 : 1,
                  }}
                >
                  {triggerSubmitting ? (
                    <>
                      <Loader2 size={16} className="spin-icon" />
                      <span>Submitting...</span>
                    </>
                  ) : (
                    <>
                      <Play size={16} />
                      <span>Request Build</span>
                    </>
                  )}
                </button>
              </div>
            </form>
          </div>
        </div>
      )}
    </div>
  );
}
