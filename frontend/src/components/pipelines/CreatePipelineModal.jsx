import { useState, useEffect, useRef } from 'react';
import {
  X,
  GitBranch,
  Cpu,
  Terminal,
  Box,
  CheckCircle2,
  AlertCircle,
  Loader2,
  Play,
  Plus,
  Trash2,
  Lock,
  Globe,
  ExternalLink,
  ShieldCheck,
  Sparkles,
} from 'lucide-react';
import { githubService } from '../../services/githubService.js';
import { pipelineApiService } from '../../services/pipelineApiService.js';
import { buildService } from '../../services/buildService.js';
import ConfigCodeEditor from './ConfigCodeEditor.jsx';

const ANALYSIS_STEPS = [
  'Fetching repository metadata',
  'Inspecting repository files',
  'Detecting programming languages and frameworks',
  'Detecting build and test commands',
  'Detecting Docker configuration',
  'Preparing pipeline configuration',
];

export default function CreatePipelineModal({
  isOpen,
  repository,
  onClose,
  onCreated,
}) {
  const [detecting, setDetecting] = useState(false);
  const [analysisStep, setAnalysisStep] = useState(0);
  const [detectionError, setDetectionError] = useState(null);
  const [detection, setDetection] = useState(null);

  const [pipelineName, setPipelineName] = useState('');
  const [triggerType, setTriggerType] = useState('PUSH');
  const [selectedBranch, setSelectedBranch] = useState('main');
  const [detectedTechnology, setDetectedTechnology] = useState('GENERIC');
  const [installCommand, setInstallCommand] = useState('');
  const [buildCommand, setBuildCommand] = useState('');
  const [testCommand, setTestCommand] = useState('');
  const [dockerfilePath, setDockerfilePath] = useState('');
  const [dockerImageName, setDockerImageName] = useState('');
  const [dockerImageTag, setDockerImageTag] = useState('latest');
  const [requireApproval, setRequireApproval] = useState(true);
  const [autoDeployEnabled, setAutoDeployEnabled] = useState(false);
  const [envPairs, setEnvPairs] = useState([]);

  const [jenkinsfiles, setJenkinsfiles] = useState([]);
  const [selectedJfIdx, setSelectedJfIdx] = useState(0);
  const [dockerfiles, setDockerfiles] = useState([]);
  const [selectedDfIdx, setSelectedDfIdx] = useState(0);
  const [composeFiles, setComposeFiles] = useState([]);
  const [selectedCfIdx, setSelectedCfIdx] = useState(0);
  const [activeConfigTab, setActiveConfigTab] = useState('JENKINSFILE');
  const [selectedServiceName, setSelectedServiceName] = useState(null);
  const [reconnecting, setReconnecting] = useState(false);
  const [refreshingBranches, setRefreshingBranches] = useState(false);
  const [validationMap, setValidationMap] = useState({});
  const [busyAction, setBusyAction] = useState(null);
  const [executionEnvironment, setExecutionEnvironment] = useState('UNKNOWN');
  const [windowsShell, setWindowsShell] = useState('BAT');
  const requestSeqRef = useRef(0);

  const [submitting, setSubmitting] = useState(false);
  const [submitError, setSubmitError] = useState(null);

  const githubRepoId = repository?.githubRepoId || repository?.id;
  const linkedRepositoryId = repository?.githubRepoId ? repository.id : null;

  const applyDetection = (res, defaultBranch) => {
    setDetection(res);
    setSelectedBranch(res.selectedBranch !== undefined && res.selectedBranch !== null ? res.selectedBranch : (defaultBranch || ''));
    setDetectedTechnology(res.detectedTechnology || 'GENERIC');
    setInstallCommand(res.suggestedInstallCommand || '');
    setBuildCommand(res.suggestedBuildCommand || '');
    setTestCommand(res.suggestedTestCommand || '');
    setDockerfilePath(res.hasDockerfile ? (res.suggestedDockerfilePath || 'Dockerfile') : '');
    setDockerImageName(res.suggestedDockerImageName || '');
    setDockerImageTag(res.suggestedDockerImageTag || 'latest');
    if (res.hasWebhookConfigured) {
      setTriggerType('PUSH');
    }
    setJenkinsfiles(res.jenkinsfiles || []);
    setSelectedJfIdx(0);
    setDockerfiles(res.dockerfiles || []);
    setSelectedDfIdx(0);
    setComposeFiles(res.composeFiles || []);
    setSelectedCfIdx(0);
    setActiveConfigTab('JENKINSFILE');
    setSelectedServiceName(res.services?.length ? res.services[0].serviceName : null);
    setExecutionEnvironment(res.executionEnvironment || 'UNKNOWN');
    setWindowsShell(res.windowsShell || 'BAT');
    setValidationMap({});
    if (res.detectionWarning) {
      setDetectionError(res.detectionWarning);
    } else if (res.branchValidationMessage) {
      setDetectionError(res.branchValidationMessage);
    }
  };

  const handleRefreshBranches = async () => {
    if (!githubRepoId) return;
    const seq = ++requestSeqRef.current;
    setRefreshingBranches(true);
    setDetectionError(null);
    try {
      const liveBranches = await githubService.getRepositoryBranches(githubRepoId);
      if (seq !== requestSeqRef.current) return;
      const nextList = Array.isArray(liveBranches) ? liveBranches : [];
      setDetection((prev) => ({
        ...(prev || {}),
        branches: nextList,
        branchesLive: true,
        branchStatus: nextList.length === 0 ? 'EMPTY_REPOSITORY' : 'SUCCESS',
        analysisState: nextList.length === 0 ? 'EMPTY_REPOSITORY' : 'SUCCESS',
        branchValidationMessage: nextList.length === 0
          ? 'Repository is empty (no branches or commits on GitHub). Push a branch before triggering a build.'
          : null,
      }));
      if (nextList.length === 0) {
        setSelectedBranch('');
        setDetectionError('Repository is empty (no branches or commits on GitHub). Push a branch before triggering a build.');
      } else if (!nextList.includes(selectedBranch)) {
        const nextBranch = (detection?.defaultBranch && nextList.includes(detection.defaultBranch))
          ? detection.defaultBranch
          : nextList[0];
        await handleBranchChange(nextBranch);
      }
    } catch (err) {
      if (seq !== requestSeqRef.current) return;
      const msg = err.response?.data?.message || 'GitHub API unavailable while retrieving branches.';
      const lower = msg.toLowerCase();
      const status = (err.response?.status === 401 || lower.includes('reconnect') || lower.includes('authorization'))
        ? 'AUTHENTICATION_REQUIRED'
        : lower.includes('rate limit')
          ? 'RATE_LIMITED'
          : lower.includes('forbidden')
            ? 'PERMISSION_DENIED'
            : err.response?.status === 404
              ? 'NOT_FOUND'
              : 'API_UNAVAILABLE';
      setDetection((prev) => ({
        ...(prev || {}),
        branchesLive: false,
        branchStatus: status,
        analysisState: status,
        branchValidationMessage: msg,
      }));
      setDetectionError(msg);
    } finally {
      if (seq === requestSeqRef.current) setRefreshingBranches(false);
    }
  };

  const handleReconnectGithub = async () => {
    setReconnecting(true);
    try {
      sessionStorage.setItem('cicd_pending_pipeline_repo', JSON.stringify({
        githubRepoId,
        selectedBranch,
        repository,
      }));
      const { authorizationUrl } = await githubService.initiateConnection();
      const parsed = new URL(authorizationUrl);
      if (parsed.protocol !== 'https:' || parsed.hostname !== 'github.com' || parsed.pathname !== '/login/oauth/authorize') {
        throw new Error('Untrusted GitHub authorization URL received from server.');
      }
      window.location.href = authorizationUrl;
    } catch (err) {
      setDetectionError(err.response?.data?.message || err.message || 'Failed to initiate GitHub reconnection.');
      setReconnecting(false);
    }
  };

  const handleSelectService = (svc) => {
    if (!svc) return;
    setSelectedServiceName(svc.serviceName);
    if (svc.technology && svc.technology !== 'GENERIC') {
      setDetectedTechnology(svc.technology);
    }
    setInstallCommand(svc.installCommand || '');
    setBuildCommand(svc.buildCommand || '');
    setTestCommand(svc.testCommand || '');
    if (svc.dockerfilePath) {
      setDockerfilePath(svc.dockerfilePath);
      const idx = dockerfiles.findIndex((d) => d.path === svc.dockerfilePath);
      if (idx >= 0) setSelectedDfIdx(idx);
    }
  };

  useEffect(() => {
    if (!isOpen || !githubRepoId) return;

    const repoShortName = repository.name || repository.repoName || 'pipeline';
    const defaultBranch = repository.defaultBranch || '';
    const seq = ++requestSeqRef.current;
    setPipelineName(`${repoShortName}-ci`);
    setSelectedBranch('');
    setDetection(null);
    setJenkinsfiles([]);
    setDockerfiles([]);
    setComposeFiles([]);
    setTriggerType(repository.webhookId ? 'PUSH' : 'MANUAL');
    setSubmitError(null);
    setDetectionError(null);
    setEnvPairs([]);
    setAnalysisStep(0);

    let cancelled = false;
    const stepTimer = setInterval(() => {
      setAnalysisStep((prev) => (prev < ANALYSIS_STEPS.length - 1 ? prev + 1 : prev));
    }, 220);

    async function runDetection() {
      setDetecting(true);
      try {
        const res = await githubService.detectProjectStack(githubRepoId, defaultBranch || undefined);
        if (cancelled || seq !== requestSeqRef.current) return;
        setAnalysisStep(ANALYSIS_STEPS.length);
        applyDetection(res, defaultBranch);
      } catch (err) {
        if (cancelled || seq !== requestSeqRef.current) return;
        setDetectionError(err.response?.data?.message || 'Could not auto-detect repository stack. You can still configure commands manually.');
        setDockerImageName((repository.fullName || repoShortName).toLowerCase().replace(/[^a-z0-9._/-]/g, '-'));
        setDockerfilePath('');
      } finally {
        clearInterval(stepTimer);
        if (!cancelled && seq === requestSeqRef.current) setDetecting(false);
      }
    }
    runDetection();

    return () => {
      cancelled = true;
      clearInterval(stepTimer);
    };
  }, [isOpen, githubRepoId, repository]);

  const handleBranchChange = async (newBranch) => {
    setSelectedBranch(newBranch);
    if (!githubRepoId) return;
    const seq = ++requestSeqRef.current;
    setDetecting(true);
    setDetectionError(null);
    try {
      const res = await githubService.detectProjectStack(githubRepoId, newBranch);
      if (seq !== requestSeqRef.current) return;
      applyDetection(res, newBranch);
    } catch {
      // Keep current manual values
    } finally {
      if (seq === requestSeqRef.current) setDetecting(false);
    }
  };

  const addEnvRow = () => setEnvPairs((prev) => [...prev, { key: '', value: '' }]);
  const updateEnvRow = (idx, field, val) => {
    setEnvPairs((prev) => prev.map((row, i) => (i === idx ? { ...row, [field]: val } : row)));
  };
  const removeEnvRow = (idx) => setEnvPairs((prev) => prev.filter((_, i) => i !== idx));

  const updateConfigContent = (setter, index, newContent) => {
    setter((prev) => prev.map((item, idx) => (idx === index ? { ...item, content: newContent } : item)));
  };

  const handleValidateConfig = async (fileType, fileObj) => {
    if (!fileObj) return;
    setBusyAction(`validate:${fileType}`);
    try {
      const res = await pipelineApiService.validateConfig(fileType, fileObj.content || '');
      setValidationMap((prev) => ({ ...prev, [fileType]: res }));
    } catch (err) {
      setValidationMap((prev) => ({
        ...prev,
        [fileType]: {
          valid: false,
          fileType,
          errors: [{ line: 1, severity: 'ERROR', message: err.response?.data?.message || 'Validation failed' }],
          warnings: [],
        },
      }));
    } finally {
      setBusyAction(null);
    }
  };

  const handleRegenerateConfig = async (fileType) => {
    if (!detection) return;
    setBusyAction(`regen:${fileType}`);
    try {
      const updatedContext = {
        ...detection,
        detectedTechnology,
        suggestedInstallCommand: installCommand,
        suggestedBuildCommand: buildCommand,
        suggestedTestCommand: testCommand,
        suggestedDockerImageName: dockerImageName,
        suggestedDockerImageTag: dockerImageTag,
        executionEnvironment,
        windowsShell,
      };
      const generated = await pipelineApiService.generateConfig(fileType, updatedContext, dockerfiles);
      if (fileType === 'JENKINSFILE') {
        setJenkinsfiles([generated]);
        setSelectedJfIdx(0);
      } else if (fileType === 'DOCKERFILE') {
        setDockerfiles([generated]);
        setSelectedDfIdx(0);
      } else if (fileType === 'DOCKER_COMPOSE') {
        setComposeFiles([generated]);
        setSelectedCfIdx(0);
      }
      setValidationMap((prev) => ({ ...prev, [fileType]: null }));
    } catch (err) {
      setSubmitError(err.response?.data?.message || `Failed to regenerate ${fileType}`);
    } finally {
      setBusyAction(null);
    }
  };

  const handleSubmit = async (startImmediately) => {
    if (!pipelineName.trim()) {
      setSubmitError('Pipeline name is required.');
      return;
    }
    if (startImmediately && (!selectedBranch || branches.length === 0)) {
      const status = detection?.branchStatus || detection?.analysisState;
      if (status === 'AUTHENTICATION_REQUIRED' || status === 'AUTH_REQUIRED') {
        setSubmitError('Cannot start build: GitHub authentication failed or expired. Reconnect GitHub and refresh branches.');
      } else if (status === 'PERMISSION_DENIED') {
        setSubmitError('Cannot start build: GitHub permission denied for this repository.');
      } else if (status === 'NOT_FOUND') {
        setSubmitError('Cannot start build: repository was not found or is inaccessible on GitHub.');
      } else if (status === 'RATE_LIMITED' || status === 'API_UNAVAILABLE') {
        setSubmitError(detection?.branchValidationMessage || 'Cannot start build: GitHub API is currently unavailable or rate-limited.');
      } else if (status === 'EMPTY_REPOSITORY') {
        setSubmitError('Cannot start build: repository is empty (0 branches on GitHub). Push an initial commit/branch and click Refresh.');
      } else {
        setSubmitError('Cannot start build: no valid GitHub branch is selected or available. Click Refresh to retry.');
      }
      return;
    }

    const effectiveBranch = selectedBranch || detection?.defaultBranch || repository.defaultBranch || 'main';

    setSubmitting(true);
    setSubmitError(null);

    const envVariables = {};
    for (const pair of envPairs) {
      if (pair.key && pair.key.trim()) {
        envVariables[pair.key.trim()] = pair.value ?? '';
      }
    }

    const activeJf = jenkinsfiles[selectedJfIdx] || jenkinsfiles[0] || null;
    const activeDf = dockerfiles[selectedDfIdx] || dockerfiles[0] || null;
    const activeCf = composeFiles[selectedCfIdx] || composeFiles[0] || null;

    try {
      const createdPipeline = await pipelineApiService.createPipeline({
        repositoryId: linkedRepositoryId || detection?.linkedRepositoryId || undefined,
        githubRepoId: (!linkedRepositoryId && !detection?.linkedRepositoryId) ? githubRepoId : undefined,
        name: pipelineName.trim(),
        triggerType,
        branch: effectiveBranch,
        detectedTechnology,
        installCommand: installCommand.trim() || null,
        buildCommand: buildCommand.trim() || null,
        testCommand: testCommand.trim() || null,
        dockerfilePath: activeDf?.path || dockerfilePath.trim() || 'Dockerfile',
        dockerImageName: dockerImageName.trim() || null,
        dockerImageTag: dockerImageTag.trim() || 'latest',
        envVariables: Object.keys(envVariables).length > 0 ? envVariables : undefined,
        autoDeployEnabled,
        requireApproval,
        jenkinsfilePath: activeJf?.path || null,
        jenkinsfileSource: activeJf?.source || null,
        jenkinsfileContent: activeJf?.content || null,
        dockerfileSource: activeDf?.source || null,
        dockerfileContent: activeDf?.content || null,
        dockerBuildContext: activeDf?.buildContext || '.',
        composePath: activeCf?.path || null,
        composeSource: activeCf?.source || null,
        composeContent: activeCf?.content || null,
      });

      let triggeredBuild = null;
      let triggerWarning = null;

      if (startImmediately && createdPipeline?.id) {
        try {
          triggeredBuild = await buildService.triggerBuild({
            pipelineId: createdPipeline.id,
            branch: effectiveBranch,
            commitMessage: `Initial pipeline execution for ${pipelineName.trim()}`,
          });
        } catch (triggerErr) {
          triggerWarning = triggerErr.response?.data?.message || triggerErr.message || 'Pipeline created, but build execution was blocked by admission gate.';
        }
      }

      if (onCreated) {
        await onCreated({ pipeline: createdPipeline, build: triggeredBuild, triggerWarning });
      }
      onClose();
    } catch (err) {
      setSubmitError(err.response?.data?.message || 'Failed to create CI/CD pipeline.');
    } finally {
      setSubmitting(false);
    }
  };

  if (!isOpen || !repository) return null;

  const branches = Array.isArray(detection?.branches) ? detection.branches : [];
  const ownerName = detection?.ownerName || repository.ownerName || repository.owner?.login || '';
  const fullName = detection?.fullName || repository.fullName || `${ownerName}/${repository.name || repository.repoName}`;
  const cloneUrl = detection?.cloneUrl || repository.cloneUrl || repository.htmlUrl || '';
  const isPrivate = detection?.isPrivate ?? repository.isPrivate ?? true;
  const sources = detection?.commandSources || {};
  const confidenceColor = detection?.confidence === 'HIGH' ? '#059669' : detection?.confidence === 'MEDIUM' ? '#d97706' : '#64748b';

  return (
    <div style={{
      position: 'fixed',
      inset: 0,
      backgroundColor: 'rgba(15, 23, 42, 0.55)',
      display: 'flex',
      alignItems: 'center',
      justifyContent: 'center',
      zIndex: 1000,
      padding: '1rem',
    }}>
      <div style={{
        backgroundColor: '#ffffff',
        borderRadius: '10px',
        maxWidth: '840px',
        width: '100%',
        maxHeight: '90vh',
        overflowY: 'auto',
        boxShadow: '0 25px 50px -12px rgba(0, 0, 0, 0.25)',
      }}>
        {/* Header */}
        <div style={{
          display: 'flex',
          alignItems: 'center',
          justifyContent: 'space-between',
          padding: '1.25rem 1.5rem',
          borderBottom: '1px solid #e2e8f0',
          position: 'sticky',
          top: 0,
          backgroundColor: '#ffffff',
          zIndex: 10,
        }}>
          <div>
            <h2 style={{ margin: 0, fontSize: '1.125rem', fontWeight: 700, color: '#0f172a', display: 'flex', alignItems: 'center', gap: '0.5rem' }}>
              <Sparkles size={18} color="#0284c7" />
              <span>Create CI/CD Pipeline</span>
            </h2>
            <p style={{ margin: '0.25rem 0 0 0', fontSize: '0.8125rem', color: '#64748b' }}>
              Automatic repository analysis &amp; pipeline configuration for {fullName}
            </p>
          </div>
          <button
            type="button"
            onClick={onClose}
            disabled={submitting}
            aria-label="Close"
            style={{ background: 'none', border: 'none', cursor: 'pointer', color: '#64748b', padding: '0.25rem' }}
          >
            <X size={20} />
          </button>
        </div>

        <div style={{ padding: '1.5rem', display: 'flex', flexDirection: 'column', gap: '1.25rem' }}>
          {/* 6-Step Analysis Progress Screen */}
          {detecting && !detection ? (
            <div style={{ border: '1px solid #bae6fd', borderRadius: '8px', padding: '1.5rem', backgroundColor: '#f0f9ff' }}>
              <div style={{ display: 'flex', alignItems: 'center', gap: '0.625rem', marginBottom: '1rem', fontWeight: 700, color: '#0369a1', fontSize: '1rem' }}>
                <Loader2 size={18} className="animate-spin" />
                <span>Analyzing repository...</span>
              </div>
              <div style={{ display: 'flex', flexDirection: 'column', gap: '0.5rem' }}>
                {ANALYSIS_STEPS.map((stepLabel, idx) => {
                  const done = idx < analysisStep;
                  const active = idx === analysisStep;
                  return (
                    <div key={stepLabel} style={{ display: 'flex', alignItems: 'center', gap: '0.5rem', fontSize: '0.875rem', color: done ? '#059669' : active ? '#0369a1' : '#64748b' }}>
                      {done ? <CheckCircle2 size={15} color="#059669" /> : active ? <Loader2 size={15} className="animate-spin" /> : <span style={{ width: 15, display: 'inline-block', textAlign: 'center' }}>&bull;</span>}
                      <span>{stepLabel}</span>
                    </div>
                  );
                })}
              </div>
            </div>
          ) : (
            <>
              {submitError && (
                <div style={{
                  padding: '0.75rem 1rem',
                  borderRadius: '6px',
                  backgroundColor: '#fef2f2',
                  border: '1px solid #fecaca',
                  color: '#991b1b',
                  fontSize: '0.875rem',
                  display: 'flex',
                  alignItems: 'center',
                  gap: '0.5rem',
                }}>
                  <AlertCircle size={16} />
                  <span>{submitError}</span>
                </div>
              )}

              {detectionError && (
                <div style={{
                  padding: '0.75rem 1rem',
                  borderRadius: '6px',
                  backgroundColor: '#fffbeb',
                  border: '1px solid #fde68a',
                  color: '#92400e',
                  fontSize: '0.8125rem',
                  display: 'flex',
                  alignItems: 'center',
                  justifyContent: 'space-between',
                  flexWrap: 'wrap',
                  gap: '0.5rem',
                }}>
                  <div style={{ display: 'flex', alignItems: 'center', gap: '0.5rem', flex: 1 }}>
                    <AlertCircle size={15} style={{ flexShrink: 0 }} />
                    <span>{detectionError}</span>
                  </div>
                  {(detection?.githubTokenExpired || detection?.liveInspectionSucceeded === false) && (
                    <button
                      type="button"
                      onClick={handleReconnectGithub}
                      disabled={reconnecting}
                      style={{
                        padding: '0.35rem 0.75rem',
                        borderRadius: '6px',
                        border: '1px solid #d97706',
                        backgroundColor: '#ffffff',
                        color: '#92400e',
                        fontSize: '0.75rem',
                        fontWeight: 600,
                        cursor: reconnecting ? 'not-allowed' : 'pointer',
                      }}
                    >
                      {reconnecting ? 'Redirecting...' : 'Reconnect GitHub'}
                    </button>
                  )}
                </div>
              )}

              {/* Analysis Summary */}
              {detection && (
                <div style={{ border: '1px solid #bae6fd', borderRadius: '8px', padding: '1rem 1.25rem', backgroundColor: '#f0f9ff', fontSize: '0.8125rem' }}>
                  <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: '0.5rem', flexWrap: 'wrap', gap: '0.5rem' }}>
                    <span style={{ fontWeight: 700, color: '#0369a1', display: 'flex', alignItems: 'center', gap: '0.4rem' }}>
                      <ShieldCheck size={16} />
                      Repository Analysis Summary
                    </span>
                    <span style={{ fontSize: '0.75rem', fontWeight: 700, color: confidenceColor }}>
                      Confidence: {detection.confidence || 'MEDIUM'}
                    </span>
                  </div>
                  <div style={{ color: '#0c4a6e', display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(240px, 1fr))', gap: '0.4rem' }}>
                    <span>Repository: <strong>{fullName}</strong></span>
                    <span>Branch: <strong>{selectedBranch}</strong></span>
                    <span>Technology: <strong>{detection.technologyLabel || detectedTechnology}</strong></span>
                    <span>Dependency install: <code>{installCommand || 'None'}</code></span>
                    <span>Build command: <code>{buildCommand || 'None'}</code></span>
                    <span>Test command: <code>{testCommand || 'No test command detected'}</code></span>
                    <span>Dockerfile: <code>{detection?.liveInspectionSucceeded === false ? 'Inspection unavailable' : (dockerfilePath || 'Not found')}</code></span>
                  </div>
                  {detection.ambiguous && detection.ambiguityReason && (
                    <div style={{ marginTop: '0.5rem', padding: '0.5rem 0.75rem', borderRadius: '6px', backgroundColor: '#fef3c7', color: '#92400e' }}>
                      {detection.ambiguityReason}
                    </div>
                  )}
                </div>
              )}

              {/* Service-Wise Technology Analysis */}
              {detection?.services?.length > 0 && (
                <div style={{ border: '1px solid #e2e8f0', borderRadius: '8px', padding: '1rem 1.25rem', backgroundColor: '#f8fafc', fontSize: '0.8125rem' }}>
                  <div style={{ fontWeight: 700, color: '#0f172a', marginBottom: '0.6rem', display: 'flex', alignItems: 'center', justifyContent: 'space-between' }}>
                    <span>Service-Wise Technology Analysis ({detection.services.length})</span>
                    <span style={{ fontSize: '0.75rem', fontWeight: 500, color: '#64748b' }}>Select a service to apply its build &amp; Dockerfile settings</span>
                  </div>
                  <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(230px, 1fr))', gap: '0.6rem' }}>
                    {detection.services.map((svc) => {
                      const active = selectedServiceName === svc.serviceName;
                      return (
                        <div
                          key={svc.servicePath || svc.serviceName}
                          style={{
                            border: active ? '1.5px solid #0284c7' : '1px solid #cbd5e1',
                            borderRadius: '6px',
                            padding: '0.65rem 0.75rem',
                            backgroundColor: active ? '#f0f9ff' : '#ffffff',
                            display: 'flex',
                            flexDirection: 'column',
                            gap: '0.25rem',
                          }}
                        >
                          <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', gap: '0.4rem' }}>
                            <strong style={{ color: '#0f172a' }}>{svc.serviceName}</strong>
                            <span style={{
                              fontSize: '0.6875rem',
                              fontWeight: 600,
                              padding: '0.1rem 0.4rem',
                              borderRadius: '4px',
                              backgroundColor: svc.status === 'DETECTED' ? '#ecfdf5' : '#fef3c7',
                              color: svc.status === 'DETECTED' ? '#047857' : '#92400e',
                            }}>
                              {svc.status === 'DETECTED' ? 'Detected' : svc.status === 'INFERRED' ? 'Inferred' : 'Needs Config'}
                            </span>
                          </div>
                          <div style={{ color: '#334155' }}>Technology: <strong>{svc.technologyLabel}</strong></div>
                          <div style={{ color: '#475569' }}>Build: {svc.dependencyManager} {svc.buildCommand ? `(<code>${svc.buildCommand}</code>)` : ''}</div>
                          <div style={{ color: '#475569' }}>Dockerfile: <code>{svc.dockerfilePath || 'Not found'}</code></div>
                          {svc.composeServiceName && (
                            <div style={{ color: '#475569' }}>Compose service: <code>{svc.composeServiceName}</code></div>
                          )}
                          <button
                            type="button"
                            onClick={() => handleSelectService(svc)}
                            style={{
                              marginTop: '0.25rem',
                              alignSelf: 'flex-start',
                              padding: '0.25rem 0.55rem',
                              borderRadius: '4px',
                              border: '1px solid #0284c7',
                              backgroundColor: active ? '#0284c7' : '#ffffff',
                              color: active ? '#ffffff' : '#0284c7',
                              fontSize: '0.75rem',
                              fontWeight: 600,
                              cursor: 'pointer',
                            }}
                          >
                            {active ? 'Selected Target' : 'Use Service Target'}
                          </button>
                        </div>
                      );
                    })}
                  </div>
                </div>
              )}

              {/* 1. Repository Information */}
              <div style={{ border: '1px solid #e2e8f0', borderRadius: '8px', padding: '1rem 1.25rem', backgroundColor: '#f8fafc' }}>
                <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', flexWrap: 'wrap', gap: '0.5rem', marginBottom: '0.75rem' }}>
                  <span style={{ fontSize: '0.875rem', fontWeight: 600, color: '#0f172a', display: 'flex', alignItems: 'center', gap: '0.4rem' }}>
                    <GitBranch size={16} color="#0284c7" />
                    Repository Information
                  </span>
                  <span style={{
                    display: 'inline-flex',
                    alignItems: 'center',
                    gap: '0.25rem',
                    fontSize: '0.75rem',
                    fontWeight: 600,
                    padding: '0.15rem 0.5rem',
                    borderRadius: '4px',
                    backgroundColor: isPrivate ? '#fef2f2' : '#e0f2fe',
                    color: isPrivate ? '#991b1b' : '#0369a1',
                  }}>
                    {isPrivate ? <Lock size={11} /> : <Globe size={11} />}
                    {isPrivate ? 'Private' : 'Public'}
                  </span>
                </div>
                <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(220px, 1fr))', gap: '0.75rem', fontSize: '0.8125rem' }}>
                  <div>
                    <div style={{ color: '#64748b' }}>Repository</div>
                    <div style={{ fontWeight: 600, color: '#0f172a' }}>{fullName}</div>
                  </div>
                  <div>
                    <div style={{ color: '#64748b' }}>Owner</div>
                    <div style={{ fontWeight: 600, color: '#0f172a' }}>{ownerName || 'GitHub User'}</div>
                  </div>
                  <div>
                    <div style={{ color: '#64748b' }}>Repository URL</div>
                    <div style={{ fontWeight: 500, color: '#0284c7', wordBreak: 'break-all', display: 'flex', alignItems: 'center', gap: '0.25rem' }}>
                      <span>{cloneUrl || `https://github.com/${fullName}.git`}</span>
                      <ExternalLink size={11} />
                    </div>
                  </div>
                  <div>
                    <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: '0.25rem' }}>
                      <label style={{ color: '#64748b' }}>
                        Target Branch{' '}
                        {detection?.branchesLive === true ? (
                          <span style={{ fontSize: '0.7rem', color: '#047857', fontWeight: 600 }}>(Live)</span>
                        ) : detection?.branchesLive === false ? (
                          <span style={{ fontSize: '0.7rem', color: '#b45309', fontWeight: 600 }}>(Cached / Unavailable)</span>
                        ) : null}
                      </label>
                      <button
                        type="button"
                        onClick={handleRefreshBranches}
                        disabled={refreshingBranches || detecting || submitting}
                        style={{
                          padding: '0.15rem 0.45rem',
                          borderRadius: '4px',
                          border: '1px solid #cbd5e1',
                          backgroundColor: '#ffffff',
                          color: '#0369a1',
                          fontSize: '0.7rem',
                          fontWeight: 600,
                          cursor: refreshingBranches ? 'not-allowed' : 'pointer',
                        }}
                      >
                        {refreshingBranches ? 'Refreshing...' : 'Refresh'}
                      </button>
                    </div>
                    <select
                      value={selectedBranch}
                      onChange={(e) => handleBranchChange(e.target.value)}
                      disabled={detecting || submitting || refreshingBranches || branches.length === 0}
                      style={{ width: '100%', padding: '0.375rem 0.5rem', borderRadius: '6px', border: '1px solid #cbd5e1', backgroundColor: '#ffffff', fontSize: '0.8125rem' }}
                    >
                      {branches.length === 0 ? (
                        <option value="">
                          {(detecting || refreshingBranches)
                            ? 'Loading branches...'
                            : detection?.branchStatus === 'AUTHENTICATION_REQUIRED'
                              ? 'Authentication required — reconnect GitHub'
                              : detection?.branchStatus === 'RATE_LIMITED' || detection?.branchStatus === 'API_UNAVAILABLE'
                                ? 'GitHub API unavailable — click Refresh'
                                : 'No branches found on GitHub'}
                        </option>
                      ) : (
                        branches.map((b) => (
                          <option key={b} value={b}>
                            {b}{detection?.defaultBranch === b ? ' (default)' : ''}
                          </option>
                        ))
                      )}
                    </select>
                  </div>
                  {(detection?.primaryLanguage || detection?.latestCommitSha) && (
                    <div>
                      <div style={{ color: '#64748b' }}>Latest Commit / Language</div>
                      <div style={{ fontSize: '0.75rem', color: '#334155' }}>
                        {detection.primaryLanguage ? <strong>{detection.primaryLanguage}</strong> : null}
                        {detection.primaryLanguage && detection.latestCommitSha ? ' • ' : null}
                        {detection.latestCommitSha ? <code>{detection.latestCommitSha.slice(0, 7)}</code> : null}
                        {detection.latestCommitMessage ? ` — ${detection.latestCommitMessage}` : null}
                      </div>
                    </div>
                  )}
                </div>
              </div>

              {/* 2. Technology Detection */}
              <div style={{ border: '1px solid #e2e8f0', borderRadius: '8px', padding: '1rem 1.25rem' }}>
                <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: '0.5rem' }}>
                  <span style={{ fontSize: '0.875rem', fontWeight: 600, color: '#0f172a', display: 'flex', alignItems: 'center', gap: '0.4rem' }}>
                    <Cpu size={16} color="#7c3aed" />
                    Technology Stack
                    {sources.technology && (
                      <span style={{ fontSize: '0.75rem', fontWeight: 400, color: '#64748b' }}>
                        (Source: {sources.technology})
                      </span>
                    )}
                  </span>
                  {detecting && (
                    <span style={{ fontSize: '0.75rem', color: '#0284c7', display: 'inline-flex', alignItems: 'center', gap: '0.35rem' }}>
                      <Loader2 size={13} className="animate-spin" /> Re-analyzing branch...
                    </span>
                  )}
                </div>
                <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', flexWrap: 'wrap', gap: '0.75rem' }}>
                  <div style={{ display: 'flex', alignItems: 'center', gap: '0.5rem', flexWrap: 'wrap' }}>
                    <span style={{ padding: '0.25rem 0.625rem', borderRadius: '9999px', backgroundColor: '#f5f3ff', color: '#6d28d9', fontWeight: 600, fontSize: '0.8125rem' }}>
                      {detection?.technologyLabel || detectedTechnology}
                    </span>
                    {detection?.detectedFiles?.slice(0, 8).map((f) => (
                      <span key={f} style={{ padding: '0.15rem 0.5rem', borderRadius: '4px', backgroundColor: '#f1f5f9', color: '#334155', fontSize: '0.75rem', fontFamily: 'monospace' }}>
                        {f}
                      </span>
                    ))}
                  </div>
                  <select
                    value={detectedTechnology}
                    onChange={(e) => setDetectedTechnology(e.target.value)}
                    style={{ padding: '0.35rem 0.5rem', borderRadius: '6px', border: '1px solid #cbd5e1', fontSize: '0.8125rem' }}
                  >
                    <option value="JAVA_SPRING_MAVEN">Java / Spring Boot (Maven)</option>
                    <option value="JAVA_MAVEN">Java (Maven)</option>
                    <option value="JAVA_GRADLE">Java (Gradle)</option>
                    <option value="NODE_NEXT">Next.js / Node.js</option>
                    <option value="NODE_REACT">React / Vite / Node.js</option>
                    <option value="NODE_JS">Node.js</option>
                    <option value="PYTHON">Python</option>
                    <option value="GO">Go</option>
                    <option value="RUST">Rust</option>
                    <option value="DOCKER">Docker Application</option>
                    <option value="GENERIC">Custom / Generic</option>
                  </select>
                </div>
              </div>

              {/* 3. Pipeline & Build Configuration */}
              <div style={{ border: '1px solid #e2e8f0', borderRadius: '8px', padding: '1rem 1.25rem', display: 'flex', flexDirection: 'column', gap: '0.875rem' }}>
                <span style={{ fontSize: '0.875rem', fontWeight: 600, color: '#0f172a', display: 'flex', alignItems: 'center', gap: '0.4rem' }}>
                  <Terminal size={16} color="#059669" />
                  Build &amp; Test Configuration (Auto-Populated, Editable)
                </span>

                <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(240px, 1fr))', gap: '0.75rem' }}>
                  <div>
                    <label style={{ display: 'block', fontSize: '0.75rem', fontWeight: 600, color: '#475569', marginBottom: '0.25rem' }}>
                      Pipeline Name *
                    </label>
                    <input
                      type="text"
                      value={pipelineName}
                      onChange={(e) => setPipelineName(e.target.value)}
                      style={{ width: '100%', padding: '0.45rem 0.625rem', borderRadius: '6px', border: '1px solid #cbd5e1', fontSize: '0.8125rem', boxSizing: 'border-box' }}
                    />
                  </div>
                  <div>
                    <label style={{ display: 'block', fontSize: '0.75rem', fontWeight: 600, color: '#475569', marginBottom: '0.25rem' }}>
                      Trigger Mode
                    </label>
                    <select
                      value={triggerType}
                      onChange={(e) => setTriggerType(e.target.value)}
                      style={{ width: '100%', padding: '0.45rem 0.625rem', borderRadius: '6px', border: '1px solid #cbd5e1', fontSize: '0.8125rem' }}
                    >
                      <option value="PUSH">GitHub Push (Webhook)</option>
                      <option value="MANUAL">Manual Trigger Only</option>
                      <option value="PULL_REQUEST">Pull Request</option>
                    </select>
                  </div>
                </div>

                <div>
                  <label style={{ display: 'block', fontSize: '0.75rem', fontWeight: 600, color: '#475569', marginBottom: '0.25rem' }}>
                    Dependency Installation Command {sources.install ? `(${sources.install})` : ''}
                  </label>
                  <input
                    type="text"
                    value={installCommand}
                    onChange={(e) => setInstallCommand(e.target.value)}
                    placeholder="No dependency installation command detected"
                    style={{ width: '100%', padding: '0.45rem 0.625rem', borderRadius: '6px', border: '1px solid #cbd5e1', fontSize: '0.8125rem', fontFamily: 'monospace', boxSizing: 'border-box' }}
                  />
                </div>

                <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(240px, 1fr))', gap: '0.75rem' }}>
                  <div>
                    <label style={{ display: 'block', fontSize: '0.75rem', fontWeight: 600, color: '#475569', marginBottom: '0.25rem' }}>
                      Build Command {sources.build ? `(${sources.build})` : ''}
                    </label>
                    <input
                      type="text"
                      value={buildCommand}
                      onChange={(e) => setBuildCommand(e.target.value)}
                      placeholder="No build command detected"
                      style={{ width: '100%', padding: '0.45rem 0.625rem', borderRadius: '6px', border: '1px solid #cbd5e1', fontSize: '0.8125rem', fontFamily: 'monospace', boxSizing: 'border-box' }}
                    />
                  </div>
                  <div>
                    <label style={{ display: 'block', fontSize: '0.75rem', fontWeight: 600, color: '#475569', marginBottom: '0.25rem' }}>
                      Test Command {sources.test ? `(${sources.test})` : ''}
                    </label>
                    <input
                      type="text"
                      value={testCommand}
                      onChange={(e) => setTestCommand(e.target.value)}
                      placeholder="No test command detected"
                      style={{ width: '100%', padding: '0.45rem 0.625rem', borderRadius: '6px', border: '1px solid #cbd5e1', fontSize: '0.8125rem', fontFamily: 'monospace', boxSizing: 'border-box' }}
                    />
                  </div>
                </div>
              </div>

              {/* 4. Docker & Deployment Governance */}
              <div style={{ border: '1px solid #e2e8f0', borderRadius: '8px', padding: '1rem 1.25rem', display: 'flex', flexDirection: 'column', gap: '0.75rem' }}>
                <span style={{ fontSize: '0.875rem', fontWeight: 600, color: '#0f172a', display: 'flex', alignItems: 'center', gap: '0.4rem' }}>
                  <Box size={16} color="#0284c7" />
                  Docker &amp; Deployment Governance
                  {sources.docker && (
                    <span style={{ fontSize: '0.75rem', fontWeight: 400, color: '#64748b' }}>
                      ({sources.docker})
                    </span>
                  )}
                </span>
                <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(180px, 1fr))', gap: '0.75rem' }}>
                  <div>
                    <label style={{ display: 'block', fontSize: '0.75rem', fontWeight: 600, color: '#475569', marginBottom: '0.25rem' }}>
                      Dockerfile Path
                    </label>
                    <input
                      type="text"
                      value={dockerfilePath}
                      onChange={(e) => setDockerfilePath(e.target.value)}
                      placeholder="No Dockerfile detected"
                      style={{ width: '100%', padding: '0.45rem 0.625rem', borderRadius: '6px', border: '1px solid #cbd5e1', fontSize: '0.8125rem', fontFamily: 'monospace', boxSizing: 'border-box' }}
                    />
                  </div>
                  <div>
                    <label style={{ display: 'block', fontSize: '0.75rem', fontWeight: 600, color: '#475569', marginBottom: '0.25rem' }}>
                      Docker Image Name
                    </label>
                    <input
                      type="text"
                      value={dockerImageName}
                      onChange={(e) => setDockerImageName(e.target.value)}
                      style={{ width: '100%', padding: '0.45rem 0.625rem', borderRadius: '6px', border: '1px solid #cbd5e1', fontSize: '0.8125rem', fontFamily: 'monospace', boxSizing: 'border-box' }}
                    />
                  </div>
                  <div>
                    <label style={{ display: 'block', fontSize: '0.75rem', fontWeight: 600, color: '#475569', marginBottom: '0.25rem' }}>
                      Docker Image Tag
                    </label>
                    <input
                      type="text"
                      value={dockerImageTag}
                      onChange={(e) => setDockerImageTag(e.target.value)}
                      style={{ width: '100%', padding: '0.45rem 0.625rem', borderRadius: '6px', border: '1px solid #cbd5e1', fontSize: '0.8125rem', fontFamily: 'monospace', boxSizing: 'border-box' }}
                    />
                  </div>
                </div>

                {/* Environment Variables */}
                <div>
                  <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: '0.35rem' }}>
                    <span style={{ fontSize: '0.75rem', fontWeight: 600, color: '#475569' }}>
                      Build Environment Variables (AES-256-GCM encrypted at rest)
                    </span>
                    <button
                      type="button"
                      onClick={addEnvRow}
                      style={{ display: 'inline-flex', alignItems: 'center', gap: '0.25rem', fontSize: '0.75rem', color: '#0284c7', background: 'none', border: 'none', cursor: 'pointer', fontWeight: 600 }}
                    >
                      <Plus size={13} /> Add Variable
                    </button>
                  </div>
                  {envPairs.map((pair, idx) => (
                    <div key={idx} style={{ display: 'flex', gap: '0.5rem', marginBottom: '0.4rem' }}>
                      <input
                        type="text"
                        placeholder="KEY"
                        value={pair.key}
                        onChange={(e) => updateEnvRow(idx, 'key', e.target.value)}
                        style={{ flex: 1, padding: '0.35rem 0.5rem', borderRadius: '6px', border: '1px solid #cbd5e1', fontSize: '0.8125rem', fontFamily: 'monospace' }}
                      />
                      <input
                        type="text"
                        placeholder="VALUE"
                        value={pair.value}
                        onChange={(e) => updateEnvRow(idx, 'value', e.target.value)}
                        style={{ flex: 1, padding: '0.35rem 0.5rem', borderRadius: '6px', border: '1px solid #cbd5e1', fontSize: '0.8125rem', fontFamily: 'monospace' }}
                      />
                      <button
                        type="button"
                        onClick={() => removeEnvRow(idx)}
                        style={{ background: 'none', border: 'none', color: '#dc2626', cursor: 'pointer' }}
                      >
                        <Trash2 size={14} />
                      </button>
                    </div>
                  ))}
                </div>

                <div style={{ display: 'flex', gap: '1.5rem', flexWrap: 'wrap', paddingTop: '0.25rem' }}>
                  <label style={{ display: 'inline-flex', alignItems: 'center', gap: '0.4rem', fontSize: '0.8125rem', color: '#334155', cursor: 'pointer' }}>
                    <input type="checkbox" checked={requireApproval} onChange={(e) => setRequireApproval(e.target.checked)} />
                    Require explicit deployment approval
                  </label>
                  <label style={{ display: 'inline-flex', alignItems: 'center', gap: '0.4rem', fontSize: '0.8125rem', color: '#334155', cursor: 'pointer' }}>
                    <input type="checkbox" checked={autoDeployEnabled} onChange={(e) => setAutoDeployEnabled(e.target.checked)} />
                    Prepare deployment target after image build
                  </label>
                </div>
              </div>

              {/* 5. Configuration Relationship Analysis */}
              {detection?.relationshipReport && (detection.relationshipReport.relationships?.length > 0 || detection.relationshipReport.findings?.length > 0) && (
                <div style={{ border: '1px solid #e2e8f0', borderRadius: '8px', padding: '1rem 1.25rem', backgroundColor: '#f8fafc', fontSize: '0.8125rem' }}>
                  <div style={{ fontWeight: 700, color: '#0f172a', marginBottom: '0.4rem' }}>
                    Configuration Relationship Analysis
                  </div>
                  {detection.relationshipReport.relationships?.map((rel, idx) => (
                    <div key={`rel-${idx}`} style={{ color: '#334155', marginBottom: '0.2rem' }}>&bull; {rel}</div>
                  ))}
                  {detection.relationshipReport.findings?.map((finding, idx) => (
                    <div key={`find-${idx}`} style={{ color: '#b45309', marginTop: '0.25rem', fontWeight: 500 }}>
                      &#9888; {finding}
                    </div>
                  ))}
                </div>
              )}

              {/* 6. Repository Configuration Files (Jenkinsfile, Dockerfile, Docker Compose) */}
              <div style={{ border: '1px solid #cbd5e1', borderRadius: '8px', padding: '1rem 1.25rem', backgroundColor: '#ffffff' }}>
                <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', flexWrap: 'wrap', gap: '0.5rem', marginBottom: '0.75rem' }}>
                  <h3 style={{ margin: 0, fontSize: '0.9375rem', fontWeight: 700, color: '#0f172a' }}>
                    Repository Configuration Files
                  </h3>
                  {detection?.liveInspectionSucceeded === false && (
                    <button
                      type="button"
                      onClick={handleReconnectGithub}
                      disabled={reconnecting}
                      style={{
                        padding: '0.35rem 0.75rem',
                        borderRadius: '6px',
                        border: '1px solid #0284c7',
                        backgroundColor: '#f0f9ff',
                        color: '#0369a1',
                        fontSize: '0.75rem',
                        fontWeight: 600,
                        cursor: reconnecting ? 'not-allowed' : 'pointer',
                      }}
                    >
                      {reconnecting ? 'Redirecting...' : 'Reconnect GitHub'}
                    </button>
                  )}
                </div>

                {/* 3 Independent Tabs */}
                {(() => {
                  const jfDetectedCount = jenkinsfiles.filter((f) => f.source === 'DETECTED').length;
                  const dfDetectedCount = dockerfiles.filter((f) => f.source === 'DETECTED').length;
                  const cfDetectedCount = composeFiles.filter((f) => f.source === 'DETECTED').length;
                  const tabs = [
                    {
                      key: 'JENKINSFILE',
                      label: `Jenkinsfile — ${detection?.liveInspectionSucceeded === false ? 'unavailable' : `${jfDetectedCount} detected`}`,
                    },
                    {
                      key: 'DOCKERFILE',
                      label: `Dockerfile — ${detection?.liveInspectionSucceeded === false ? 'unavailable' : `${dfDetectedCount} detected`}`,
                    },
                    {
                      key: 'DOCKER_COMPOSE',
                      label: `Docker Compose — ${detection?.liveInspectionSucceeded === false ? 'unavailable' : `${cfDetectedCount} detected`}`,
                    },
                  ];

                  const activeCompose = composeFiles[selectedCfIdx] || composeFiles[0];

                  return (
                    <>
                      <div style={{ display: 'flex', gap: '0.5rem', flexWrap: 'wrap', marginBottom: '0.85rem', borderBottom: '1px solid #e2e8f0', paddingBottom: '0.6rem' }}>
                        {tabs.map((tab) => {
                          const isActive = activeConfigTab === tab.key;
                          return (
                            <button
                              key={tab.key}
                              type="button"
                              onClick={() => setActiveConfigTab(tab.key)}
                              style={{
                                padding: '0.45rem 0.85rem',
                                borderRadius: '6px',
                                border: isActive ? '1px solid #0284c7' : '1px solid #cbd5e1',
                                backgroundColor: isActive ? '#0284c7' : '#f8fafc',
                                color: isActive ? '#ffffff' : '#334155',
                                fontSize: '0.8125rem',
                                fontWeight: 600,
                                cursor: 'pointer',
                              }}
                            >
                              {tab.label}
                            </button>
                          );
                        })}
                      </div>

                      {detection?.liveInspectionSucceeded === false ? (
                        <div style={{
                          padding: '1rem',
                          borderRadius: '6px',
                          backgroundColor: '#fffbeb',
                          border: '1px solid #fde68a',
                          color: '#92400e',
                          fontSize: '0.8125rem',
                        }}>
                          Live repository inspection unavailable — reconnect GitHub to retrieve repository files.
                        </div>
                      ) : (
                        <>
                          {activeConfigTab === 'JENKINSFILE' && jenkinsfiles.length > 0 && (
                            <>
                              {detection && (
                                <div
                                  style={{
                                    padding: '10px 12px',
                                    marginBottom: '10px',
                                    borderRadius: '8px',
                                    backgroundColor: detection.buildFilePath ? '#f0fdf4' : '#fef2f2',
                                    border: `1px solid ${detection.buildFilePath ? '#bbf7d0' : '#fecaca'}`,
                                    fontSize: '0.78rem',
                                    color: '#1e293b',
                                  }}
                                >
                                  <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(170px, 1fr))', gap: '6px' }}>
                                    <div><strong>Build System:</strong> {detection.buildSystem || 'None'}</div>
                                    <div><strong>Build File:</strong> <span style={{ fontFamily: 'monospace' }}>{detection.buildFilePath || 'Not found'}</span></div>
                                    <div><strong>Project Root:</strong> <span style={{ fontFamily: 'monospace' }}>{detection.projectRootDirectory || '.'}</span></div>
                                    <div><strong>Structure:</strong> {detection.projectStructure || 'SINGLE_MODULE'}</div>
                                    <div><strong>Wrapper:</strong> {detection.wrapperDetected ? 'Detected' : 'Not found'}</div>
                                  </div>
                                  {detection.selectionReason && (
                                    <div style={{ marginTop: '6px', color: '#475569' }}>
                                      <strong>Selection Reason:</strong> {detection.selectionReason}
                                    </div>
                                  )}
                                </div>
                              )}
                              <div
                                style={{
                                  display: 'flex',
                                  flexWrap: 'wrap',
                                  alignItems: 'center',
                                  justifyContent: 'space-between',
                                  gap: '10px',
                                  padding: '10px 12px',
                                  marginBottom: '10px',
                                  borderRadius: '8px',
                                  backgroundColor: executionEnvironment === 'UNKNOWN' ? '#fffbeb' : '#f8fafc',
                                  border: `1px solid ${executionEnvironment === 'UNKNOWN' ? '#fde68a' : '#e2e8f0'}`,
                                  fontSize: '0.8125rem',
                                }}
                              >
                                <div style={{ display: 'flex', flexDirection: 'column', gap: '2px' }}>
                                  <div style={{ fontWeight: 600, color: '#0f172a' }}>
                                    Execution Environment:{' '}
                                    <span style={{ color: executionEnvironment === 'WINDOWS' ? '#0284c7' : executionEnvironment === 'UNKNOWN' ? '#b45309' : '#15803d' }}>
                                      {executionEnvironment === 'WINDOWS'
                                        ? 'Windows'
                                        : executionEnvironment === 'DOCKER_LINUX'
                                          ? 'Docker Linux'
                                          : executionEnvironment === 'LINUX'
                                            ? 'Linux'
                                            : 'Unknown'}
                                    </span>
                                    {' '}• Syntax:{' '}
                                    <span style={{ fontFamily: 'monospace', color: '#334155' }}>
                                      {executionEnvironment === 'WINDOWS'
                                        ? (windowsShell === 'POWERSHELL' ? 'Windows PowerShell (powershell)' : 'Windows CMD (bat)')
                                        : executionEnvironment === 'UNKNOWN'
                                          ? 'Unresolved'
                                          : 'Linux Shell (sh)'}
                                    </span>
                                  </div>
                                  {detection?.jenkinsNodeName && (
                                    <div style={{ fontSize: '0.75rem', color: '#64748b' }}>
                                      Jenkins Node: {detection.jenkinsNodeName}
                                      {detection.jenkinsOsDescription ? ` (${detection.jenkinsOsDescription})` : ''}
                                    </div>
                                  )}
                                </div>

                                <div style={{ display: 'flex', alignItems: 'center', gap: '8px' }}>
                                  <select
                                    aria-label="Jenkins Execution Environment"
                                    value={executionEnvironment}
                                    onChange={(e) => setExecutionEnvironment(e.target.value)}
                                    style={{ padding: '5px 8px', borderRadius: '6px', border: '1px solid #cbd5e1', fontSize: '0.75rem', backgroundColor: '#fff' }}
                                  >
                                    <option value="WINDOWS">Windows</option>
                                    <option value="LINUX">Linux</option>
                                    <option value="DOCKER_LINUX">Docker Linux</option>
                                    <option value="UNKNOWN">Unknown</option>
                                  </select>
                                  {executionEnvironment === 'WINDOWS' && (
                                    <select
                                      aria-label="Windows Shell"
                                      value={windowsShell}
                                      onChange={(e) => setWindowsShell(e.target.value)}
                                      style={{ padding: '5px 8px', borderRadius: '6px', border: '1px solid #cbd5e1', fontSize: '0.75rem', backgroundColor: '#fff' }}
                                    >
                                      <option value="BAT">Windows CMD (bat)</option>
                                      <option value="POWERSHELL">PowerShell</option>
                                    </select>
                                  )}
                                  <button
                                    type="button"
                                    onClick={() => handleRegenerateConfig('JENKINSFILE')}
                                    disabled={busyAction === 'regen:JENKINSFILE'}
                                    style={{
                                      padding: '5px 10px',
                                      borderRadius: '6px',
                                      border: '1px solid #cbd5e1',
                                      backgroundColor: '#fff',
                                      fontSize: '0.75rem',
                                      fontWeight: 600,
                                      cursor: 'pointer',
                                    }}
                                  >
                                    Apply & Regenerate
                                  </button>
                                </div>
                              </div>
                              <ConfigCodeEditor
                                title="1. Jenkinsfile"
                                fileType="JENKINSFILE"
                                files={jenkinsfiles}
                                selectedIndex={selectedJfIdx}
                                onSelectIndex={setSelectedJfIdx}
                                onContentChange={(val) => updateConfigContent(setJenkinsfiles, selectedJfIdx, val)}
                                onValidate={(f) => handleValidateConfig('JENKINSFILE', f)}
                                onRegenerate={() => handleRegenerateConfig('JENKINSFILE')}
                                validationResult={validationMap.JENKINSFILE}
                                validating={busyAction === 'validate:JENKINSFILE'}
                                regenerating={busyAction === 'regen:JENKINSFILE'}
                              />
                            </>
                          )}

                          {activeConfigTab === 'DOCKERFILE' && dockerfiles.length > 0 && (
                            <ConfigCodeEditor
                              title="2. Dockerfile"
                              fileType="DOCKERFILE"
                              files={dockerfiles}
                              selectedIndex={selectedDfIdx}
                              onSelectIndex={setSelectedDfIdx}
                              onContentChange={(val) => updateConfigContent(setDockerfiles, selectedDfIdx, val)}
                              onValidate={(f) => handleValidateConfig('DOCKERFILE', f)}
                              onRegenerate={() => handleRegenerateConfig('DOCKERFILE')}
                              validationResult={validationMap.DOCKERFILE}
                              validating={busyAction === 'validate:DOCKERFILE'}
                              regenerating={busyAction === 'regen:DOCKERFILE'}
                            />
                          )}

                          {activeConfigTab === 'DOCKER_COMPOSE' && composeFiles.length > 0 && (
                            <div style={{ display: 'flex', flexDirection: 'column', gap: '0.65rem' }}>
                              {activeCompose?.parsedServiceDetails?.length > 0 && (
                                <div style={{ border: '1px solid #e2e8f0', borderRadius: '6px', padding: '0.65rem 0.85rem', backgroundColor: '#f8fafc', fontSize: '0.75rem', color: '#334155' }}>
                                  <div style={{ fontWeight: 700, color: '#0f172a', marginBottom: '0.35rem' }}>
                                    Parsed Compose Services ({activeCompose.parsedServiceDetails.length})
                                  </div>
                                  <div style={{ display: 'grid', gridTemplateColumns: 'repeat(auto-fit, minmax(220px, 1fr))', gap: '0.4rem' }}>
                                    {activeCompose.parsedServiceDetails.map((cs) => (
                                      <div key={cs.name} style={{ padding: '0.4rem 0.55rem', borderRadius: '4px', backgroundColor: '#ffffff', border: '1px solid #cbd5e1' }}>
                                        <div><strong>{cs.name}</strong> {cs.image ? `(${cs.image})` : ''}</div>
                                        {cs.buildContext && <div>Build: <code>{cs.buildContext}</code> {cs.dockerfile ? `/ ${cs.dockerfile}` : ''}</div>}
                                        {cs.ports?.length > 0 && <div>Ports: <code>{cs.ports.join(', ')}</code></div>}
                                        {cs.dependsOn?.length > 0 && <div>Depends on: <code>{cs.dependsOn.join(', ')}</code></div>}
                                      </div>
                                    ))}
                                  </div>
                                </div>
                              )}
                              <ConfigCodeEditor
                                title="3. Docker Compose"
                                fileType="DOCKER_COMPOSE"
                                files={composeFiles}
                                selectedIndex={selectedCfIdx}
                                onSelectIndex={setSelectedCfIdx}
                                onContentChange={(val) => updateConfigContent(setComposeFiles, selectedCfIdx, val)}
                                onValidate={(f) => handleValidateConfig('DOCKER_COMPOSE', f)}
                                onRegenerate={() => handleRegenerateConfig('DOCKER_COMPOSE')}
                                validationResult={validationMap.DOCKER_COMPOSE}
                                validating={busyAction === 'validate:DOCKER_COMPOSE'}
                                regenerating={busyAction === 'regen:DOCKER_COMPOSE'}
                              />
                            </div>
                          )}
                        </>
                      )}
                    </>
                  );
                })()}
              </div>
            </>
          )}
        </div>

        {/* Footer */}
        <div style={{
          borderTop: '1px solid #e2e8f0',
          backgroundColor: '#f8fafc',
          padding: '1rem 1.5rem',
          display: 'flex',
          flexDirection: 'column',
          gap: '0.75rem',
        }}>
          {submitError && (
            <div style={{
              padding: '0.65rem 0.9rem',
              borderRadius: '6px',
              backgroundColor: '#fef2f2',
              border: '1px solid #fecaca',
              color: '#991b1b',
              fontSize: '0.8125rem',
              display: 'flex',
              alignItems: 'center',
              gap: '0.5rem',
            }}>
              <AlertCircle size={15} style={{ flexShrink: 0 }} />
              <span>{submitError}</span>
            </div>
          )}
          <div style={{
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'flex-end',
            gap: '0.75rem',
          }}>
          <button
            type="button"
            onClick={onClose}
            disabled={submitting}
            style={{
              padding: '0.5rem 1rem',
              borderRadius: '6px',
              border: '1px solid #cbd5e1',
              backgroundColor: '#ffffff',
              color: '#334155',
              fontSize: '0.875rem',
              fontWeight: 500,
              cursor: 'pointer',
            }}
          >
            Cancel
          </button>
          <button
            type="button"
            onClick={() => handleSubmit(false)}
            disabled={submitting || (detecting && !detection)}
            style={{
              padding: '0.5rem 1rem',
              borderRadius: '6px',
              border: '1px solid #0284c7',
              backgroundColor: '#ffffff',
              color: '#0284c7',
              fontSize: '0.875rem',
              fontWeight: 600,
              cursor: submitting ? 'not-allowed' : 'pointer',
            }}
          >
            Create Pipeline
          </button>
          <button
            type="button"
            onClick={() => handleSubmit(true)}
            disabled={submitting || (detecting && !detection)}
            style={{
              display: 'inline-flex',
              alignItems: 'center',
              gap: '0.4rem',
              padding: '0.5rem 1.125rem',
              borderRadius: '6px',
              border: 'none',
              backgroundColor: submitting ? '#93c5fd' : '#059669',
              color: '#ffffff',
              fontSize: '0.875rem',
              fontWeight: 600,
              cursor: submitting ? 'not-allowed' : 'pointer',
            }}
          >
            {submitting ? <Loader2 size={15} className="animate-spin" /> : <Play size={15} />}
            <span>{submitting ? 'Creating...' : 'Create & Start Pipeline'}</span>
          </button>
          </div>
        </div>
      </div>
    </div>
  );
}
