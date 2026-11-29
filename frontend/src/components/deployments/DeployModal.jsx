import { useState, useEffect } from 'react';
import { X, Rocket, AlertCircle, CheckCircle2, Loader2, Server, Plus, Trash2 } from 'lucide-react';
import { deploymentService } from '../../services/deploymentService.js';

export default function DeployModal({ buildId, isOpen, onClose, onDeployed }) {
  const [preflight, setPreflight] = useState(null);
  const [loading, setLoading] = useState(false);
  const [transferring, setTransferring] = useState(false);
  const [submitting, setSubmitting] = useState(false);
  const [error, setError] = useState(null);

  const [containerName, setContainerName] = useState('');
  const [selectedImageTag, setSelectedImageTag] = useState('');
  const [hostPort, setHostPort] = useState('');
  const [containerPort, setContainerPort] = useState('');
  const [environmentName, setEnvironmentName] = useState('local');
  const [restartPolicy, setRestartPolicy] = useState('unless-stopped');
  const [healthCheckPath, setHealthCheckPath] = useState('/');
  const [replaceExisting, setReplaceExisting] = useState(true);
  const [envPairs, setEnvPairs] = useState([]);

  useEffect(() => {
    if (!isOpen || !buildId) return;
    let active = true;
    setLoading(true);
    setError(null);
    deploymentService
      .preflight(buildId)
      .then((data) => {
        if (!active) return;
        setPreflight(data);
        setSelectedImageTag(data.imageTag || '');
        setContainerName(data.suggestedContainerName || '');
        setHostPort(data.suggestedHostPort ? String(data.suggestedHostPort) : '8100');
        setContainerPort(data.detectedContainerPort ? String(data.detectedContainerPort) : '8080');
        setEnvPairs([]);
      })
      .catch((err) => {
        if (!active) return;
        setError(err.response?.data?.message || err.message || 'Failed to inspect build for deployment');
      })
      .finally(() => {
        if (active) setLoading(false);
      });
    return () => {
      active = false;
    };
  }, [isOpen, buildId]);

  if (!isOpen) return null;

  const handleAddEnv = () => setEnvPairs((prev) => [...prev, { key: '', value: '' }]);
  const handleRemoveEnv = (idx) => setEnvPairs((prev) => prev.filter((_, i) => i !== idx));
  const handleEnvChange = (idx, field, val) => {
    setEnvPairs((prev) => prev.map((item, i) => (i === idx ? { ...item, [field]: val } : item)));
  };

  const handleTransferImage = async () => {
    if (!buildId) return;
    setTransferring(true);
    setError(null);
    try {
      await deploymentService.transferImage(buildId, selectedImageTag);
      const updated = await deploymentService.preflight(buildId);
      setPreflight(updated);
      if (updated.imageTag && !selectedImageTag) {
        setSelectedImageTag(updated.imageTag);
      }
    } catch (err) {
      setError(err.response?.data?.message || err.message || 'Failed to transfer image from Jenkins DinD');
    } finally {
      setTransferring(false);
    }
  };

  const activeImageOption =
    preflight?.availableImages?.find((img) => img.imageTag === selectedImageTag) || null;
  const effectiveAvailabilityState =
    activeImageOption?.availabilityState || preflight?.imageAvailabilityState;
  const effectiveImageDigest = activeImageOption?.imageDigest || preflight?.imageDigest;
  const effectiveImageId = activeImageOption?.imageId || preflight?.imageId;
  const effectiveEligible =
    activeImageOption
      ? effectiveAvailabilityState === 'IMAGE_AVAILABLE_LOCAL' || effectiveAvailabilityState === 'IMAGE_IN_JENDIND_ONLY'
      : Boolean(preflight?.eligibleForDeploy);

  const handleSubmit = async (e) => {
    e.preventDefault();
    setSubmitting(true);
    setError(null);
    try {
      const envVariables = {};
      for (const pair of envPairs) {
        if (pair.key && pair.key.trim()) {
          envVariables[pair.key.trim()] = pair.value ?? '';
        }
      }
      const created = await deploymentService.createDeployment({
        buildId,
        imageTag: selectedImageTag || undefined,
        environmentName,
        deploymentMode: 'CONTAINER',
        containerName: containerName.trim(),
        hostPort: Number(hostPort),
        containerPort: Number(containerPort),
        restartPolicy,
        healthCheckPath: healthCheckPath.trim() || '/',
        envVariables,
        replaceExisting,
      });
      if (onDeployed) onDeployed(created);
      onClose();
    } catch (err) {
      setError(err.response?.data?.message || err.message || 'Failed to start deployment');
    } finally {
      setSubmitting(false);
    }
  };

  return (
    <div
      style={{
        position: 'fixed',
        inset: 0,
        backgroundColor: 'rgba(15, 23, 42, 0.55)',
        display: 'flex',
        alignItems: 'center',
        justifyContent: 'center',
        zIndex: 1000,
        padding: '16px',
      }}
    >
      <div
        style={{
          width: '100%',
          maxWidth: '620px',
          maxHeight: '90vh',
          overflowY: 'auto',
          backgroundColor: '#ffffff',
          borderRadius: '12px',
          boxShadow: '0 20px 25px -5px rgba(0,0,0,0.15)',
          padding: '24px',
        }}
      >
        <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: '16px' }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: '10px' }}>
            <Rocket size={20} color="#2563eb" />
            <h2 style={{ margin: 0, fontSize: '1.15rem', fontWeight: 700, color: '#0f172a' }}>
              Deploy to Local Docker
            </h2>
          </div>
          <button
            type="button"
            onClick={onClose}
            style={{ background: 'none', border: 'none', cursor: 'pointer', color: '#64748b' }}
          >
            <X size={20} />
          </button>
        </div>

        {loading && (
          <div style={{ padding: '24px', textAlign: 'center', color: '#475569' }}>
            <Loader2 size={24} style={{ animation: 'spin 1s linear infinite' }} />
            <div style={{ marginTop: '8px', fontSize: '0.875rem' }}>
              Verifying Docker daemon, image availability, and port bindings...
            </div>
          </div>
        )}

        {error && (
          <div
            style={{
              marginBottom: '14px',
              padding: '10px 12px',
              borderRadius: '8px',
              backgroundColor: '#fef2f2',
              border: '1px solid #fecaca',
              color: '#b91c1c',
              display: 'flex',
              alignItems: 'flex-start',
              gap: '8px',
              fontSize: '0.875rem',
            }}
          >
            <AlertCircle size={16} style={{ flexShrink: 0, marginTop: '2px' }} />
            <span>{error}</span>
          </div>
        )}

        {!loading && preflight && (
          <form onSubmit={handleSubmit} style={{ display: 'flex', flexDirection: 'column', gap: '14px' }}>
            <div
              style={{
                padding: '12px 14px',
                borderRadius: '8px',
                backgroundColor:
                  preflight.imageAvailabilityState === 'IMAGE_AVAILABLE_LOCAL'
                    ? '#f0fdf4'
                    : preflight.imageAvailabilityState === 'IMAGE_IN_JENDIND_ONLY' || transferring
                      ? '#eff6ff'
                      : '#fef2f2',
                border: `1px solid ${
                  preflight.imageAvailabilityState === 'IMAGE_AVAILABLE_LOCAL'
                    ? '#bbf7d0'
                    : preflight.imageAvailabilityState === 'IMAGE_IN_JENDIND_ONLY' || transferring
                      ? '#bfdbfe'
                      : '#fecaca'
                }`,
                fontSize: '0.85rem',
              }}
            >
              <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: '8px', flexWrap: 'wrap' }}>
                <div style={{ display: 'flex', alignItems: 'center', gap: '8px', fontWeight: 600, color: '#0f172a' }}>
                  {transferring ? (
                    <Loader2 size={16} color="#2563eb" />
                  ) : effectiveAvailabilityState === 'IMAGE_AVAILABLE_LOCAL' ? (
                    <CheckCircle2 size={16} color="#16a34a" />
                  ) : (
                    <AlertCircle size={16} color={effectiveAvailabilityState === 'IMAGE_IN_JENDIND_ONLY' ? '#2563eb' : '#dc2626'} />
                  )}
                  <span>
                    {transferring
                      ? 'Image transfer in progress (Jenkins DinD → local Docker)...'
                      : effectiveAvailabilityState === 'IMAGE_AVAILABLE_LOCAL'
                        ? 'Image available in local Docker daemon'
                        : effectiveAvailabilityState === 'IMAGE_IN_JENDIND_ONLY'
                          ? 'Image built in Jenkins DinD (not yet in local Docker)'
                          : effectiveAvailabilityState === 'DOCKER_UNAVAILABLE'
                            ? 'Local Docker daemon unavailable'
                            : preflight.ineligibilityReason || 'Image not built'}
                  </span>
                </div>
                {effectiveAvailabilityState === 'IMAGE_IN_JENDIND_ONLY' && !transferring && (
                  <button
                    type="button"
                    onClick={handleTransferImage}
                    style={{
                      padding: '4px 10px',
                      borderRadius: '6px',
                      border: '1px solid #93c5fd',
                      backgroundColor: '#ffffff',
                      color: '#1d4ed8',
                      fontSize: '0.75rem',
                      fontWeight: 600,
                      cursor: 'pointer',
                    }}
                  >
                    Transfer Image Now
                  </button>
                )}
              </div>
              <div style={{ marginTop: '6px', color: '#475569', display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '4px' }}>
                <span>Pipeline: <strong>{preflight.pipelineName || '—'}</strong></span>
                <span>Build Status: <strong>#{preflight.buildNumber} ({preflight.buildStatus || '—'})</strong></span>
                <span>Branch: <strong>{preflight.branch || '—'}</strong></span>
                <span>Docker Stage: <strong>{preflight.dockerBuildStageSucceeded ? 'Succeeded' : 'Not Verified / Failed'}</strong></span>
                {preflight.availableImages?.length > 1 ? (
                  <label style={{ gridColumn: '1 / -1', display: 'flex', flexDirection: 'column', gap: '4px', marginTop: '4px' }}>
                    <span style={{ fontWeight: 600 }}>Built Service Image:</span>
                    <select
                      value={selectedImageTag}
                      onChange={(e) => {
                        const nextTag = e.target.value;
                        setSelectedImageTag(nextTag);
                        const opt = preflight.availableImages.find((i) => i.imageTag === nextTag);
                        if (opt?.detectedContainerPort) {
                          setContainerPort(String(opt.detectedContainerPort));
                        }
                      }}
                      style={{ padding: '6px 8px', borderRadius: '6px', border: '1px solid #cbd5e1', fontFamily: 'monospace', fontSize: '0.8rem', backgroundColor: '#fff' }}
                    >
                      {preflight.availableImages.map((img) => (
                        <option key={img.imageTag} value={img.imageTag}>
                          {img.imageTag} ({img.availabilityState === 'IMAGE_AVAILABLE_LOCAL' ? 'Local' : img.availabilityState === 'IMAGE_IN_JENDIND_ONLY' ? 'Jenkins DinD' : 'Missing'})
                        </option>
                      ))}
                    </select>
                  </label>
                ) : (
                  <span style={{ gridColumn: '1 / -1', fontFamily: 'monospace' }}>
                    Image: <strong>{selectedImageTag || preflight.imageTag || '—'}</strong>
                  </span>
                )}
                {(effectiveImageDigest || effectiveImageId) && (
                  <span style={{ gridColumn: '1 / -1', fontFamily: 'monospace', fontSize: '0.75rem', color: '#64748b' }}>
                    ID/Digest: {effectiveImageDigest || effectiveImageId}
                  </span>
                )}
                {preflight.architectureType && (
                  <span>Architecture: <strong>{preflight.architectureType}</strong></span>
                )}
                {preflight.targetNetwork && (
                  <span>Network: <strong style={{ fontFamily: 'monospace' }}>{preflight.targetNetwork}</strong></span>
                )}
                {preflight.missingUpstreamServices?.length > 0 && (
                  <span style={{ gridColumn: '1 / -1', color: '#b45309', fontSize: '0.78rem' }}>
                    Warning: Upstream service(s) not detected on network: {preflight.missingUpstreamServices.join(', ')}
                  </span>
                )}
              </div>
            </div>

            <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr', gap: '12px' }}>
              <label style={{ display: 'flex', flexDirection: 'column', gap: '4px', fontSize: '0.8125rem', fontWeight: 600 }}>
                Container Name
                <input
                  type="text"
                  required
                  value={containerName}
                  onChange={(e) => setContainerName(e.target.value)}
                  style={{ padding: '8px 10px', borderRadius: '6px', border: '1px solid #cbd5e1', fontFamily: 'monospace' }}
                />
              </label>
              <label style={{ display: 'flex', flexDirection: 'column', gap: '4px', fontSize: '0.8125rem', fontWeight: 600 }}>
                Environment
                <input
                  type="text"
                  value={environmentName}
                  onChange={(e) => setEnvironmentName(e.target.value)}
                  style={{ padding: '8px 10px', borderRadius: '6px', border: '1px solid #cbd5e1' }}
                />
              </label>
            </div>

            <div style={{ display: 'grid', gridTemplateColumns: '1fr 1fr 1fr', gap: '12px' }}>
              <label style={{ display: 'flex', flexDirection: 'column', gap: '4px', fontSize: '0.8125rem', fontWeight: 600 }}>
                Host Port
                <input
                  type="number"
                  min={1}
                  max={65535}
                  required
                  value={hostPort}
                  onChange={(e) => setHostPort(e.target.value)}
                  style={{ padding: '8px 10px', borderRadius: '6px', border: '1px solid #cbd5e1' }}
                />
              </label>
              <label style={{ display: 'flex', flexDirection: 'column', gap: '4px', fontSize: '0.8125rem', fontWeight: 600 }}>
                Container Port
                <input
                  type="number"
                  min={1}
                  max={65535}
                  required
                  value={containerPort}
                  onChange={(e) => setContainerPort(e.target.value)}
                  style={{ padding: '8px 10px', borderRadius: '6px', border: '1px solid #cbd5e1' }}
                />
              </label>
              <label style={{ display: 'flex', flexDirection: 'column', gap: '4px', fontSize: '0.8125rem', fontWeight: 600 }}>
                Restart Policy
                <select
                  value={restartPolicy}
                  onChange={(e) => setRestartPolicy(e.target.value)}
                  style={{ padding: '8px 10px', borderRadius: '6px', border: '1px solid #cbd5e1' }}
                >
                  <option value="unless-stopped">unless-stopped</option>
                  <option value="always">always</option>
                  <option value="on-failure">on-failure</option>
                  <option value="no">no</option>
                </select>
              </label>
            </div>

            <label style={{ display: 'flex', flexDirection: 'column', gap: '4px', fontSize: '0.8125rem', fontWeight: 600 }}>
              Health Check Path
              <input
                type="text"
                value={healthCheckPath}
                onChange={(e) => setHealthCheckPath(e.target.value)}
                placeholder="/actuator/health or /"
                style={{ padding: '8px 10px', borderRadius: '6px', border: '1px solid #cbd5e1', fontFamily: 'monospace' }}
              />
            </label>

            <div style={{ fontSize: '0.8125rem', color: '#334155', backgroundColor: '#f8fafc', padding: '10px 12px', borderRadius: '6px' }}>
              <div style={{ display: 'flex', alignItems: 'center', gap: '6px', fontWeight: 600 }}>
                <Server size={14} /> Preview URL: <span style={{ fontFamily: 'monospace', color: '#2563eb' }}>http://localhost:{hostPort || '...'}</span>
              </div>
              {preflight.pipelineEnvKeys?.length > 0 && (
                <div style={{ marginTop: '4px', color: '#64748b' }}>
                  Inherited pipeline env keys: {preflight.pipelineEnvKeys.join(', ')}
                </div>
              )}
            </div>

            <div>
              <div style={{ display: 'flex', justifyContent: 'space-between', alignItems: 'center', marginBottom: '6px' }}>
                <span style={{ fontSize: '0.8125rem', fontWeight: 600 }}>Runtime Environment Overrides (Optional)</span>
                <button
                  type="button"
                  onClick={handleAddEnv}
                  style={{
                    display: 'inline-flex',
                    alignItems: 'center',
                    gap: '4px',
                    fontSize: '0.75rem',
                    padding: '4px 8px',
                    borderRadius: '6px',
                    border: '1px solid #cbd5e1',
                    backgroundColor: '#fff',
                    cursor: 'pointer',
                  }}
                >
                  <Plus size={12} /> Add Variable
                </button>
              </div>
              {envPairs.map((pair, idx) => (
                <div key={idx} style={{ display: 'flex', gap: '8px', marginBottom: '6px' }}>
                  <input
                    type="text"
                    placeholder="KEY"
                    value={pair.key}
                    onChange={(e) => handleEnvChange(idx, 'key', e.target.value)}
                    style={{ flex: 1, padding: '6px 8px', borderRadius: '6px', border: '1px solid #cbd5e1', fontFamily: 'monospace' }}
                  />
                  <input
                    type="password"
                    placeholder="VALUE"
                    value={pair.value}
                    onChange={(e) => handleEnvChange(idx, 'value', e.target.value)}
                    style={{ flex: 1, padding: '6px 8px', borderRadius: '6px', border: '1px solid #cbd5e1' }}
                  />
                  <button
                    type="button"
                    onClick={() => handleRemoveEnv(idx)}
                    style={{ background: 'none', border: 'none', cursor: 'pointer', color: '#dc2626' }}
                  >
                    <Trash2 size={16} />
                  </button>
                </div>
              ))}
            </div>

            <label style={{ display: 'flex', alignItems: 'center', gap: '8px', fontSize: '0.8125rem', color: '#334155' }}>
              <input
                type="checkbox"
                checked={replaceExisting}
                onChange={(e) => setReplaceExisting(e.target.checked)}
              />
              Replace existing container with the same name if present
            </label>

            <div style={{ display: 'flex', justifyContent: 'flex-end', gap: '10px', marginTop: '8px' }}>
              <button
                type="button"
                onClick={onClose}
                style={{
                  padding: '8px 16px',
                  borderRadius: '8px',
                  border: '1px solid #cbd5e1',
                  backgroundColor: '#fff',
                  cursor: 'pointer',
                }}
              >
                Cancel
              </button>
              <button
                type="submit"
                disabled={!effectiveEligible || submitting}
                style={{
                  padding: '8px 18px',
                  borderRadius: '8px',
                  border: 'none',
                  backgroundColor: effectiveEligible ? '#2563eb' : '#94a3b8',
                  color: '#fff',
                  fontWeight: 600,
                  cursor: effectiveEligible && !submitting ? 'pointer' : 'not-allowed',
                  display: 'inline-flex',
                  alignItems: 'center',
                  gap: '6px',
                }}
              >
                {submitting ? <Loader2 size={16} /> : <Rocket size={16} />}
                {submitting ? 'Deploying...' : 'Deploy Container'}
              </button>
            </div>
          </form>
        )}
      </div>
    </div>
  );
}
