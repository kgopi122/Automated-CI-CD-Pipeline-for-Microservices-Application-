import {
  Rocket,
  Server,
  Globe,
  Activity,
  Clock,
  Database,
  Info,
  AlertCircle,
  Cpu,
  Layers,
  Terminal,
  ShieldAlert,
} from 'lucide-react';

export default function DeploymentsPage() {
  const backendLimitations = [
    {
      title: 'Deployment Orchestration',
      status: 'Not Implemented',
      description: 'Container scheduling, runtime execution, and orchestrator dispatch are not active.',
      icon: Layers,
      color: '#dc2626',
      bg: '#fef2f2',
      border: '#fecaca',
    },
    {
      title: 'Deployment REST API',
      status: 'Not Available',
      description: 'No REST controller endpoints are mapped to /api/deployments in the backend.',
      icon: Globe,
      color: '#ea580c',
      bg: '#fff7ed',
      border: '#fed7aa',
    },
    {
      title: 'Container Lifecycle',
      status: 'Not Available',
      description: 'Docker container creation, runtime startup, stopping, and port mapping are not enabled.',
      icon: Cpu,
      color: '#d97706',
      bg: '#fffbeb',
      border: '#fef3c7',
    },
    {
      title: 'Logs & Health Monitoring',
      status: 'Not Available',
      description: 'Telemetry collection, container stdout streaming, and liveness probes are not implemented.',
      icon: Activity,
      color: '#64748b',
      bg: '#f8fafc',
      border: '#e2e8f0',
    },
  ];

  const supportedMetadataFields = [
    {
      field: 'Environment Name',
      column: 'environment_name',
      type: 'VARCHAR(64)',
      description: 'Target environment tier (e.g., preview, staging, production) associated with the deployment.',
      icon: Server,
    },
    {
      field: 'Preview URL & Subdomain',
      column: 'preview_url, preview_subdomain',
      type: 'VARCHAR(255), VARCHAR(100) UNIQUE',
      description: 'Deterministic routing subdomain and URL for public preview access.',
      icon: Globe,
    },
    {
      field: 'Deployment Status',
      column: 'status',
      type: 'VARCHAR(32)',
      description: 'State machine: STARTING, RUNNING, STOPPED, FAILED, TERMINATED.',
      icon: Terminal,
    },
    {
      field: 'Health Status',
      column: 'health_status',
      type: 'VARCHAR(32)',
      description: 'Liveness evaluation state: UNKNOWN, HEALTHY, UNHEALTHY.',
      icon: Activity,
    },
    {
      field: 'Expiration Date',
      column: 'expires_at',
      type: 'TIMESTAMP',
      description: 'Ephemeral environment TTL for automatic cleanup and resource release.',
      icon: Clock,
    },
  ];

  return (
    <div style={{ maxWidth: '1100px', margin: '0 auto', display: 'flex', flexDirection: 'column', gap: '1.5rem' }}>
      {/* Page Header */}
      <div
        style={{
          backgroundColor: '#ffffff',
          border: '1px solid #e2e8f0',
          borderRadius: '8px',
          padding: '1.75rem 2rem',
          boxShadow: '0 1px 3px 0 rgba(0, 0, 0, 0.05)',
        }}
      >
        <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', flexWrap: 'wrap', gap: '1rem' }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: '1rem' }}>
            <div
              style={{
                width: '48px',
                height: '48px',
                borderRadius: '10px',
                backgroundColor: '#f5f3ff',
                color: '#7c3aed',
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'center',
                flexShrink: 0,
              }}
            >
              <Rocket size={26} />
            </div>
            <div>
              <div style={{ display: 'flex', alignItems: 'center', gap: '0.625rem', flexWrap: 'wrap' }}>
                <h1 style={{ fontSize: '1.5rem', fontWeight: 700, color: '#0f172a', margin: 0 }}>
                  Preview Environments
                </h1>
                <span
                  style={{
                    display: 'inline-flex',
                    alignItems: 'center',
                    padding: '0.2rem 0.55rem',
                    backgroundColor: '#ede9fe',
                    color: '#6d28d9',
                    borderRadius: '9999px',
                    fontSize: '0.75rem',
                    fontWeight: 600,
                  }}
                >
                  Phase 12.8: Preview Environments
                </span>
                <span
                  style={{
                    display: 'inline-flex',
                    alignItems: 'center',
                    padding: '0.2rem 0.55rem',
                    backgroundColor: '#f1f5f9',
                    color: '#475569',
                    borderRadius: '9999px',
                    fontSize: '0.75rem',
                    fontWeight: 500,
                  }}
                >
                  Metadata Layer Only
                </span>
              </div>
              <p style={{ color: '#64748b', fontSize: '0.9375rem', marginTop: '0.375rem', marginBottom: 0 }}>
                Isolated ephemeral application environments and preview endpoint lifecycle management.
              </p>
            </div>
          </div>
        </div>
      </div>

      {/* Backend Limitation Alert Box */}
      <div
        style={{
          backgroundColor: '#eff6ff',
          border: '1px solid #bfdbfe',
          borderRadius: '8px',
          padding: '1.25rem 1.5rem',
          display: 'flex',
          alignItems: 'flex-start',
          gap: '1rem',
        }}
      >
        <div style={{ color: '#2563eb', flexShrink: 0, marginTop: '0.125rem' }}>
          <Info size={22} />
        </div>
        <div>
          <h2 style={{ fontSize: '0.9375rem', fontWeight: 600, color: '#1e40af', margin: '0 0 0.375rem 0' }}>
            Backend Orchestration Notice
          </h2>
          <p style={{ fontSize: '0.875rem', color: '#1e3a8a', lineHeight: 1.5, margin: 0 }}>
            The database schema and JPA entity state-machine models exist in the backend (supporting environment metadata,
            preview subdomains, and status lifecycle transitions). However, <strong>deployment REST controller endpoints</strong>,
            <strong> container execution runners</strong>, and <strong>live health monitoring</strong> are currently not implemented.
            Deployment functionality will become available after backend API and container orchestration implementation.
          </p>
        </div>
      </div>

      {/* Current Limitations Matrix */}
      <div>
        <h2 style={{ fontSize: '1.0625rem', fontWeight: 600, color: '#0f172a', marginBottom: '0.875rem' }}>
          Current Backend Limitations
        </h2>
        <div
          style={{
            display: 'grid',
            gridTemplateColumns: 'repeat(auto-fit, minmax(240px, 1fr))',
            gap: '1rem',
          }}
        >
          {backendLimitations.map((item) => {
            const Icon = item.icon;
            return (
              <div
                key={item.title}
                style={{
                  backgroundColor: '#ffffff',
                  border: '1px solid #e2e8f0',
                  borderRadius: '8px',
                  padding: '1.25rem',
                  boxShadow: '0 1px 2px 0 rgba(0, 0, 0, 0.04)',
                  display: 'flex',
                  flexDirection: 'column',
                  justifyContent: 'space-between',
                  gap: '0.75rem',
                }}
              >
                <div>
                  <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: '0.5rem' }}>
                    <div
                      style={{
                        width: '36px',
                        height: '36px',
                        borderRadius: '8px',
                        backgroundColor: item.bg,
                        color: item.color,
                        display: 'flex',
                        alignItems: 'center',
                        justifyContent: 'center',
                      }}
                    >
                      <Icon size={18} />
                    </div>
                    <span
                      style={{
                        padding: '0.2rem 0.5rem',
                        backgroundColor: item.bg,
                        color: item.color,
                        border: `1px solid ${item.border}`,
                        borderRadius: '4px',
                        fontSize: '0.6875rem',
                        fontWeight: 600,
                        textTransform: 'uppercase',
                        letterSpacing: '0.025em',
                      }}
                    >
                      {item.status}
                    </span>
                  </div>
                  <h3 style={{ fontSize: '0.9375rem', fontWeight: 600, color: '#0f172a', margin: '0 0 0.25rem 0' }}>
                    {item.title}
                  </h3>
                  <p style={{ fontSize: '0.8125rem', color: '#64748b', lineHeight: 1.45, margin: 0 }}>
                    {item.description}
                  </p>
                </div>
              </div>
            );
          })}
        </div>
      </div>

      {/* Supported Database Metadata Fields (Informational Capabilities) */}
      <div
        style={{
          backgroundColor: '#ffffff',
          border: '1px solid #e2e8f0',
          borderRadius: '8px',
          padding: '1.5rem',
          boxShadow: '0 1px 3px 0 rgba(0, 0, 0, 0.05)',
        }}
      >
        <div style={{ display: 'flex', alignItems: 'center', gap: '0.625rem', marginBottom: '0.5rem' }}>
          <Database size={20} color="#0284c7" />
          <h2 style={{ fontSize: '1.0625rem', fontWeight: 600, color: '#0f172a', margin: 0 }}>
            Supported Metadata Schema Capabilities
          </h2>
        </div>
        <p style={{ fontSize: '0.875rem', color: '#64748b', margin: '0 0 1.25rem 0' }}>
          The backend database schema (<code>deployments</code> table) defines the following fields for preview environment tracking:
        </p>

        <div style={{ display: 'flex', flexDirection: 'column', gap: '0.75rem' }}>
          {supportedMetadataFields.map((field) => {
            const FieldIcon = field.icon;
            return (
              <div
                key={field.field}
                style={{
                  display: 'flex',
                  alignItems: 'flex-start',
                  gap: '1rem',
                  padding: '0.875rem 1rem',
                  backgroundColor: '#f8fafc',
                  border: '1px solid #f1f5f9',
                  borderRadius: '6px',
                  flexWrap: 'wrap',
                }}
              >
                <div
                  style={{
                    width: '32px',
                    height: '32px',
                    borderRadius: '6px',
                    backgroundColor: '#e0f2fe',
                    color: '#0369a1',
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'center',
                    flexShrink: 0,
                    marginTop: '0.125rem',
                  }}
                >
                  <FieldIcon size={16} />
                </div>
                <div style={{ flex: 1, minWidth: '220px' }}>
                  <div style={{ display: 'flex', alignItems: 'center', gap: '0.5rem', flexWrap: 'wrap', marginBottom: '0.25rem' }}>
                    <span style={{ fontSize: '0.875rem', fontWeight: 600, color: '#1e293b' }}>
                      {field.field}
                    </span>
                    <code
                      style={{
                        fontSize: '0.75rem',
                        backgroundColor: '#e2e8f0',
                        color: '#334155',
                        padding: '0.1rem 0.35rem',
                        borderRadius: '4px',
                        fontFamily: 'monospace',
                      }}
                    >
                      {field.column}
                    </code>
                    <span style={{ fontSize: '0.75rem', color: '#94a3b8' }}>
                      ({field.type})
                    </span>
                  </div>
                  <p style={{ fontSize: '0.8125rem', color: '#64748b', margin: 0, lineHeight: 1.4 }}>
                    {field.description}
                  </p>
                </div>
              </div>
            );
          })}
        </div>
      </div>

      {/* Operational State Notice Card */}
      <div
        style={{
          backgroundColor: '#ffffff',
          border: '1px dashed #cbd5e1',
          borderRadius: '8px',
          padding: '2rem 1.5rem',
          textAlign: 'center',
          boxShadow: '0 1px 2px 0 rgba(0, 0, 0, 0.03)',
        }}
      >
        <div
          style={{
            width: '44px',
            height: '44px',
            borderRadius: '50%',
            backgroundColor: '#fef3c7',
            color: '#b45309',
            display: 'inline-flex',
            alignItems: 'center',
            justifyContent: 'center',
            marginBottom: '0.875rem',
          }}
        >
          <AlertCircle size={22} />
        </div>
        <h3 style={{ fontSize: '1rem', fontWeight: 600, color: '#0f172a', margin: '0 0 0.375rem 0' }}>
          No Active Preview Containers
        </h3>
        <p style={{ color: '#64748b', fontSize: '0.875rem', maxWidth: '520px', margin: '0 auto', lineHeight: 1.5 }}>
          Deployment records and preview endpoints cannot be spawned or modified through the web interface until
          the deployment REST controller and container execution runtime are implemented in the platform backend.
        </p>
        <div
          style={{
            marginTop: '1.25rem',
            display: 'inline-flex',
            alignItems: 'center',
            gap: '0.5rem',
            padding: '0.375rem 0.875rem',
            backgroundColor: '#f8fafc',
            border: '1px solid #e2e8f0',
            borderRadius: '9999px',
            fontSize: '0.8125rem',
            color: '#475569',
          }}
        >
          <ShieldAlert size={15} color="#64748b" />
          <span>Zero Network Calls Initiated &bull; Read-Only Preview Specification</span>
        </div>
      </div>
    </div>
  );
}

