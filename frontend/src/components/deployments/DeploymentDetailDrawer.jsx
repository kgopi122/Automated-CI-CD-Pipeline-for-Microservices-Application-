import { useEffect, useState, useCallback } from 'react';
import { X, ExternalLink, Copy, Check, RefreshCw, Square, RotateCcw, Trash2, Terminal } from 'lucide-react';
import { deploymentService } from '../../services/deploymentService.js';
import { useDeploymentEventStream } from '../../hooks/useDeploymentEventStream.js';

export default function DeploymentDetailDrawer({ deployment: initialDeployment, onClose, onUpdated }) {
  const [deployment, setDeployment] = useState(initialDeployment);
  const [platformLogs, setPlatformLogs] = useState([]);
  const [containerLogs, setContainerLogs] = useState('');
  const [copied, setCopied] = useState(false);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState(null);
  const [previewDiag, setPreviewDiag] = useState(null);

  useEffect(() => {
    setDeployment(initialDeployment);
  }, [initialDeployment]);

  const loadLogs = useCallback(async () => {
    if (!deployment?.id) return;
    try {
      const data = await deploymentService.getDeploymentLogs(deployment.id);
      setPlatformLogs(data.platformLogs || []);
      setContainerLogs(data.containerLogs || '');
    } catch {
      // ignore transient log fetch errors
    }
  }, [deployment?.id]);

  useEffect(() => {
    loadLogs();
  }, [loadLogs]);

  useDeploymentEventStream(
    deployment?.id,
    {
      onStatus: (updated) => {
        setDeployment(updated);
        if (onUpdated) onUpdated(updated);
      },
      onLog: (entry) => {
        if (entry?.line) {
          setPlatformLogs((prev) => [...prev.slice(-199), entry.line]);
        }
      },
    },
    Boolean(deployment?.id)
  );

  if (!deployment) return null;

  const handleCopy = () => {
    if (!deployment.previewUrl) return;
    navigator.clipboard.writeText(deployment.previewUrl);
    setCopied(true);
    setTimeout(() => setCopied(false), 1800);
  };

  const handleOpenPreview = async () => {
    if (!deployment?.id) return;
    setBusy(true);
    setError(null);
    try {
      const diag = await deploymentService.getPreviewStatus(deployment.id);
      setPreviewDiag(diag);
      if (diag.previewAvailable && diag.previewUrl) {
        window.open(diag.previewUrl, '_blank', 'noopener,noreferrer');
      } else {
        setError(diag.diagnosticMessage || 'Preview is not reachable.');
      }
    } catch (err) {
      setError(err.response?.data?.message || 'Failed to verify preview');
    } finally {
      setBusy(false);
    }
  };

  const runAction = async (fn) => {
    setBusy(true);
    setError(null);
    try {
      const updated = await fn();
      setDeployment(updated);
      if (onUpdated) onUpdated(updated);
      await loadLogs();
    } catch (err) {
      setError(err.response?.data?.message || err.message || 'Action failed');
    } finally {
      setBusy(false);
    }
  };

  return (
    <div
      style={{
        position: 'fixed',
        inset: 0,
        backgroundColor: 'rgba(15, 23, 42, 0.45)',
        display: 'flex',
        justifyContent: 'flex-end',
        zIndex: 1000,
      }}
    >
      <div
        style={{
          width: '100%',
          maxWidth: '640px',
          height: '100%',
          backgroundColor: '#ffffff',
          boxShadow: '-8px 0 24px rgba(0,0,0,0.12)',
          display: 'flex',
          flexDirection: 'column',
          padding: '24px',
          overflowY: 'auto',
        }}
      >
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: '16px' }}>
          <div>
            <h2 style={{ margin: 0, fontSize: '1.15rem', fontWeight: 700, color: '#0f172a' }}>
              {deployment.containerName || `Deployment #${deployment.id}`}
            </h2>
            <div style={{ fontSize: '0.8125rem', color: '#64748b' }}>
              {deployment.repositoryFullName} • Build #{deployment.buildNumber} • {deployment.lifecycleStageLabel}
            </div>
          </div>
          <button type="button" onClick={onClose} style={{ background: 'none', border: 'none', cursor: 'pointer', color: '#64748b' }}>
            <X size={20} />
          </button>
        </div>

        {error && (
          <div style={{ marginBottom: '12px', padding: '10px', borderRadius: '6px', backgroundColor: '#fef2f2', color: '#b91c1c', fontSize: '0.85rem' }}>
            {error}
          </div>
        )}

        <div style={{ padding: '14px', borderRadius: '8px', backgroundColor: '#f8fafc', border: '1px solid #e2e8f0', marginBottom: '16px' }}>
          <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '8px', fontSize: '0.85rem' }}>
            <div>Status: <strong>{deployment.status}</strong></div>
            <div>Health: <strong>{deployment.healthStatus}</strong></div>
            <div>Image: <strong style={{ fontFamily: 'monospace' }}>{deployment.imageTag}</strong></div>
            <div>Port: <strong>{deployment.allocatedPort} → {deployment.containerPort || deployment.allocatedPort}</strong></div>
            <div style={{ gridColumn: '1 / -1' }}>
              Preview URL:{' '}
              <a href={deployment.previewUrl} target="_blank" rel="noreferrer" style={{ color: '#2563eb', fontFamily: 'monospace' }}>
                {deployment.previewUrl}
              </a>
            </div>
          </div>

          <div style={{ display: 'flex', flexWrap: 'wrap', gap: '8px', marginTop: '12px' }}>
            {deployment.status === 'RUNNING' && (
              <button
                type="button"
                disabled={busy}
                onClick={handleOpenPreview}
                style={{
                  display: 'inline-flex',
                  alignItems: 'center',
                  gap: '6px',
                  padding: '6px 12px',
                  borderRadius: '6px',
                  border: 'none',
                  backgroundColor: '#2563eb',
                  color: '#fff',
                  cursor: 'pointer',
                  fontSize: '0.8125rem',
                  fontWeight: 600,
                }}
              >
                <ExternalLink size={14} /> Open Preview
              </button>
            )}
            <button
              type="button"
              onClick={handleCopy}
              style={{ display: 'inline-flex', alignItems: 'center', gap: '5px', padding: '6px 10px', borderRadius: '6px', border: '1px solid #cbd5e1', backgroundColor: '#fff', cursor: 'pointer', fontSize: '0.8125rem' }}
            >
              {copied ? <Check size={14} color="#16a34a" /> : <Copy size={14} />}
              {copied ? 'Copied' : 'Copy URL'}
            </button>
            <button
              type="button"
              disabled={busy}
              onClick={() => runAction(() => deploymentService.restartDeployment(deployment.id))}
              style={{ display: 'inline-flex', alignItems: 'center', gap: '5px', padding: '6px 10px', borderRadius: '6px', border: '1px solid #cbd5e1', backgroundColor: '#fff', cursor: 'pointer', fontSize: '0.8125rem' }}
            >
              <RotateCcw size={14} /> Restart
            </button>
            <button
              type="button"
              disabled={busy || deployment.status === 'STOPPED' || deployment.status === 'TERMINATED'}
              onClick={() => runAction(() => deploymentService.stopDeployment(deployment.id))}
              style={{ display: 'inline-flex', alignItems: 'center', gap: '5px', padding: '6px 10px', borderRadius: '6px', border: '1px solid #cbd5e1', backgroundColor: '#fff', cursor: 'pointer', fontSize: '0.8125rem' }}
            >
              <Square size={14} /> Stop
            </button>
            <button
              type="button"
              disabled={busy}
              onClick={() => runAction(() => deploymentService.redeployDeployment(deployment.id, deployment.buildId))}
              style={{ display: 'inline-flex', alignItems: 'center', gap: '5px', padding: '6px 10px', borderRadius: '6px', border: '1px solid #cbd5e1', backgroundColor: '#fff', cursor: 'pointer', fontSize: '0.8125rem' }}
            >
              <RefreshCw size={14} /> Redeploy
            </button>
            <button
              type="button"
              disabled={busy}
              onClick={() => runAction(() => deploymentService.removeDeployment(deployment.id))}
              style={{ display: 'inline-flex', alignItems: 'center', gap: '5px', padding: '6px 10px', borderRadius: '6px', border: '1px solid #fecaca', backgroundColor: '#fef2f2', color: '#dc2626', cursor: 'pointer', fontSize: '0.8125rem' }}
            >
              <Trash2 size={14} /> Remove
            </button>
          </div>
        </div>

        {previewDiag && (
          <div style={{ marginBottom: '12px', padding: '10px 12px', borderRadius: '6px', backgroundColor: previewDiag.previewAvailable ? '#f0fdf4' : '#fffbeb', border: `1px solid ${previewDiag.previewAvailable ? '#bbf7d0' : '#fde68a'}`, fontSize: '0.8rem', display: 'flex', flexWrap: 'wrap', gap: '10px' }}>
            <span>Container: <strong>{previewDiag.containerStatus}</strong></span>
            {previewDiag.restartCount != null && <span>Restarts: <strong>{previewDiag.restartCount}</strong></span>}
            {previewDiag.exitCode != null && <span>Exit Code: <strong>{previewDiag.exitCode}</strong></span>}
            {previewDiag.nginxStatus && <span>Nginx: <strong>{previewDiag.nginxStatus}</strong></span>}
            <span>Health: <strong>{previewDiag.internalHealth}</strong></span>
            <span>Port: <strong>{previewDiag.hostPortPublished ? `Published (${previewDiag.publishedHostPort})` : 'Not Published'}</strong></span>
            <span>TCP: <strong>{previewDiag.tcpReachable ? 'Connected' : 'Refused'}</strong></span>
            <span>HTTP: <strong>{previewDiag.externalHttpReachable ? `OK (${previewDiag.httpStatusCode || 200})` : 'Empty/Unreachable'}</strong></span>
          </div>
        )}

        {deployment.errorMessage && (
          <div style={{ marginBottom: '16px', padding: '10px 12px', borderRadius: '6px', backgroundColor: '#fef2f2', border: '1px solid #fecaca', color: '#991b1b', fontSize: '0.8125rem', whiteSpace: 'pre-wrap' }}>
            {deployment.errorMessage}
          </div>
        )}

        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: '8px' }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: '6px', fontWeight: 600, fontSize: '0.875rem' }}>
            <Terminal size={16} /> Live Deployment & Container Logs
          </div>
          <button
            type="button"
            onClick={loadLogs}
            style={{ fontSize: '0.75rem', padding: '4px 8px', borderRadius: '6px', border: '1px solid #cbd5e1', backgroundColor: '#fff', cursor: 'pointer' }}
          >
            Refresh Logs
          </button>
        </div>

        <pre
          style={{
            flex: 1,
            minHeight: '260px',
            backgroundColor: '#0f172a',
            color: '#e2e8f0',
            padding: '12px',
            borderRadius: '8px',
            fontSize: '0.75rem',
            overflow: 'auto',
            margin: 0,
            whiteSpace: 'pre-wrap',
          }}
        >
          {[...platformLogs, containerLogs ? '\n--- Container stdout/stderr ---\n' + containerLogs : '']
            .filter(Boolean)
            .join('\n') || 'Waiting for deployment logs...'}
        </pre>
      </div>
    </div>
  );
}
