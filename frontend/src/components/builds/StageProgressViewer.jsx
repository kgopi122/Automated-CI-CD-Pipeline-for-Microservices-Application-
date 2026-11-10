import { CheckCircle2, Clock, Loader2, AlertCircle, SkipForward } from 'lucide-react';
import { STAGE_STATUSES, STANDARD_STAGES } from '../../services/buildService.js';

const STAGE_LABELS = {
  VALIDATION: 'Validation',
  WORKSPACE_PREPARATION: 'Workspace Preparation',
  BUILD: 'Build & Test',
  FINALIZATION: 'Finalization',
};

const STAGE_DESCRIPTIONS = {
  VALIDATION: 'Verify pipeline configurations and validate environment admission',
  WORKSPACE_PREPARATION: 'Provision isolated agent and mount project repository',
  BUILD: 'Execute compilation, testing suites, and container image generation',
  FINALIZATION: 'Collect diagnostics, capture artifacts, and release execution resources',
};

export default function StageProgressViewer({ stages = [] }) {
  // Map incoming stages into a deterministic list matching STANDARD_STAGES (order 1..4)
  const orderedStages = STANDARD_STAGES.map((standardName, index) => {
    const stageOrder = index + 1;
    const match = stages.find(
      (s) => s.stageName === standardName || s.stageOrder === stageOrder
    );

    return (
      match || {
        stageName: standardName,
        stageOrder,
        status: STAGE_STATUSES.PENDING,
        startedAt: null,
        completedAt: null,
        durationSeconds: null,
        errorMessage: null,
      }
    );
  });

  const getStatusBadge = (status) => {
    switch (status) {
      case STAGE_STATUSES.SUCCESS:
        return {
          icon: CheckCircle2,
          color: '#16a34a',
          bg: '#f0fdf4',
          border: '#bbf7d0',
          label: 'Completed',
        };
      case STAGE_STATUSES.RUNNING:
        return {
          icon: Loader2,
          color: '#2563eb',
          bg: '#eff6ff',
          border: '#bfdbfe',
          label: 'Running',
          spin: true,
        };
      case STAGE_STATUSES.FAILED:
        return {
          icon: AlertCircle,
          color: '#dc2626',
          bg: '#fef2f2',
          border: '#fecaca',
          label: 'Failed',
        };
      case STAGE_STATUSES.SKIPPED:
        return {
          icon: SkipForward,
          color: '#64748b',
          bg: '#f8fafc',
          border: '#e2e8f0',
          label: 'Skipped',
        };
      case STAGE_STATUSES.PENDING:
      default:
        return {
          icon: Clock,
          color: '#94a3b8',
          bg: '#f8fafc',
          border: '#e2e8f0',
          label: 'Pending',
        };
    }
  };

  return (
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
          alignItems: 'center',
          marginBottom: '20px',
        }}
      >
        <h3 style={{ margin: 0, fontSize: '1.125rem', fontWeight: 600, color: '#0f172a' }}>
          Execution Stages
        </h3>
        <span style={{ fontSize: '0.875rem', color: '#64748b' }}>
          {stages.filter((s) => s.status === STAGE_STATUSES.SUCCESS).length} of 4 stages completed
        </span>
      </div>

      <div
        style={{
          display: 'grid',
          gridTemplateColumns: 'repeat(auto-fit, minmax(220px, 1fr))',
          gap: '16px',
        }}
      >
        {orderedStages.map((stage) => {
          const badge = getStatusBadge(stage.status);
          const Icon = badge.icon;
          const label = STAGE_LABELS[stage.stageName] || stage.stageName;
          const desc = STAGE_DESCRIPTIONS[stage.stageName] || '';

          return (
            <div
              key={stage.stageName}
              data-testid={`stage-card-${stage.stageName}`}
              style={{
                backgroundColor: badge.bg,
                border: `1px solid ${badge.border}`,
                borderRadius: '8px',
                padding: '16px',
                display: 'flex',
                flexDirection: 'column',
                justifyContent: 'space-between',
                transition: 'all 0.2s ease',
              }}
            >
              <div>
                <div
                  style={{
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'space-between',
                    marginBottom: '10px',
                  }}
                >
                  <span
                    style={{
                      fontSize: '0.75rem',
                      fontWeight: 700,
                      color: '#64748b',
                      textTransform: 'uppercase',
                      letterSpacing: '0.05em',
                    }}
                  >
                    Stage {stage.stageOrder}
                  </span>
                  <div
                    style={{
                      display: 'flex',
                      alignItems: 'center',
                      gap: '4px',
                      color: badge.color,
                      fontSize: '0.75rem',
                      fontWeight: 600,
                    }}
                  >
                    <Icon
                      size={14}
                      style={{
                        animation: badge.spin ? 'spin 1s linear infinite' : 'none',
                      }}
                    />
                    <span>{badge.label}</span>
                  </div>
                </div>

                <div
                  style={{
                    fontSize: '0.95rem',
                    fontWeight: 600,
                    color: '#0f172a',
                    marginBottom: '4px',
                  }}
                >
                  {label}
                </div>
                <div
                  style={{
                    fontSize: '0.75rem',
                    color: '#64748b',
                    lineHeight: '1.3',
                    marginBottom: '12px',
                  }}
                >
                  {desc}
                </div>
              </div>

              <div>
                <div
                  style={{
                    fontSize: '0.75rem',
                    color: '#475569',
                    display: 'flex',
                    justifyContent: 'space-between',
                    borderTop: '1px solid rgba(0, 0, 0, 0.05)',
                    paddingTop: '8px',
                  }}
                >
                  <span>Duration:</span>
                  <span style={{ fontWeight: 600 }}>
                    {stage.durationSeconds != null ? `${stage.durationSeconds}s` : '—'}
                  </span>
                </div>

                {stage.errorMessage && (
                  <div
                    style={{
                      marginTop: '8px',
                      padding: '8px',
                      borderRadius: '4px',
                      backgroundColor: 'rgba(239, 68, 68, 0.1)',
                      color: '#b91c1c',
                      fontSize: '0.75rem',
                      wordBreak: 'break-word',
                    }}
                  >
                    {stage.errorMessage}
                  </div>
                )}
              </div>
            </div>
          );
        })}
      </div>
    </div>
  );
}

