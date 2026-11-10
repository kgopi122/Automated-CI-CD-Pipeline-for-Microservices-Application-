import { Link } from 'react-router-dom';
import { Terminal, GitBranch, PlayCircle, Rocket, ShieldCheck, ArrowRight } from 'lucide-react';
import { useAuth } from '../hooks/useAuth.js';

export default function HomePage() {
  const { user } = useAuth();

  const cards = [
    {
      title: 'Repositories',
      description: 'Connect GitHub repositories, configure automated webhook events, and manage pipeline triggers.',
      icon: GitBranch,
      to: '/repositories',
      badge: 'Phase 12.5',
      color: '#0284c7',
      bg: '#f0f9ff'
    },
    {
      title: 'Pipelines & Builds',
      description: 'Trigger multi-stage builds, inspect real-time progress, and stream progressive console output.',
      icon: PlayCircle,
      to: '/builds',
      badge: 'Phase 12.6',
      color: '#059669',
      bg: '#f0fdf4'
    },
    {
      title: 'Preview Deployments',
      description: 'Deploy isolated environments, manage container images, and inspect live preview endpoints.',
      icon: Rocket,
      to: '/deployments',
      badge: 'Preview',
      color: '#7c3aed',
      bg: '#f5f3ff'
    }
  ];

  return (
    <div style={{ maxWidth: '1100px', margin: '0 auto' }}>
      {/* Welcome Banner */}
      <div style={{
        backgroundColor: '#ffffff',
        border: '1px solid #e2e8f0',
        borderRadius: '8px',
        padding: '2rem',
        marginBottom: '2rem',
        boxShadow: '0 1px 3px 0 rgba(0, 0, 0, 0.05)'
      }}>
        <div style={{ display: 'flex', alignItems: 'flex-start', justifyContent: 'space-between', flexWrap: 'wrap', gap: '1rem' }}>
          <div>
            <div style={{
              display: 'inline-flex',
              alignItems: 'center',
              gap: '0.375rem',
              padding: '0.25rem 0.625rem',
              backgroundColor: '#ecfdf5',
              border: '1px solid #a7f3d0',
              borderRadius: '9999px',
              color: '#065f46',
              fontSize: '0.75rem',
              fontWeight: 500,
              marginBottom: '0.75rem'
            }}>
              <ShieldCheck size={14} />
              <span>Platform Core Online &bull; Single-Tenant Secure</span>
            </div>
            <h1 style={{ fontSize: '1.75rem', fontWeight: 600, color: '#0f172a', margin: '0 0 0.5rem 0' }}>
              Welcome back, {user?.fullName || user?.username || 'Developer'}!
            </h1>
            <p style={{ color: '#64748b', fontSize: '0.9375rem', margin: 0, maxWidth: '640px' }}>
              Automated CI/CD Platform is operational. The authenticated session is active and verified against the backend.
            </p>
          </div>
          <div style={{
            display: 'inline-flex',
            alignItems: 'center',
            gap: '0.5rem',
            padding: '0.5rem 0.875rem',
            backgroundColor: '#f8fafc',
            border: '1px solid #e2e8f0',
            borderRadius: '6px',
            fontSize: '0.8125rem',
            color: '#475569'
          }}>
            <Terminal size={16} color="#0284c7" />
            <span>Role: <strong>{user?.role || 'DEVELOPER'}</strong></span>
          </div>
        </div>
      </div>

      {/* Feature Cards Grid */}
      <div style={{
        display: 'grid',
        gridTemplateColumns: 'repeat(auto-fit, minmax(300px, 1fr))',
        gap: '1.5rem',
        marginBottom: '2rem'
      }}>
        {cards.map((c) => {
          const Icon = c.icon;
          return (
            <div
              key={c.title}
              style={{
                backgroundColor: '#ffffff',
                border: '1px solid #e2e8f0',
                borderRadius: '8px',
                padding: '1.5rem',
                display: 'flex',
                flexDirection: 'column',
                justifyContent: 'space-between',
                boxShadow: '0 1px 3px 0 rgba(0, 0, 0, 0.05)'
              }}
            >
              <div>
                <div style={{ display: 'flex', alignItems: 'center', justifyContent: 'space-between', marginBottom: '1rem' }}>
                  <div style={{
                    display: 'flex',
                    alignItems: 'center',
                    justifyContent: 'center',
                    width: '42px',
                    height: '42px',
                    borderRadius: '8px',
                    backgroundColor: c.bg,
                    color: c.color
                  }}>
                    <Icon size={22} />
                  </div>
                  <span style={{
                    fontSize: '0.6875rem',
                    fontWeight: 600,
                    textTransform: 'uppercase',
                    letterSpacing: '0.05em',
                    padding: '0.2rem 0.5rem',
                    backgroundColor: '#f1f5f9',
                    borderRadius: '4px',
                    color: '#64748b'
                  }}>
                    {c.badge}
                  </span>
                </div>
                <h3 style={{ fontSize: '1.125rem', fontWeight: 600, color: '#0f172a', margin: '0 0 0.5rem 0' }}>
                  {c.title}
                </h3>
                <p style={{ fontSize: '0.875rem', color: '#64748b', lineHeight: 1.5, margin: '0 0 1.25rem 0' }}>
                  {c.description}
                </p>
              </div>

              <Link
                to={c.to}
                style={{
                  display: 'inline-flex',
                  alignItems: 'center',
                  gap: '0.375rem',
                  fontSize: '0.875rem',
                  fontWeight: 500,
                  color: c.color,
                  textDecoration: 'none'
                }}
              >
                <span>Explore</span>
                <ArrowRight size={16} />
              </Link>
            </div>
          );
        })}
      </div>
    </div>
  );
}
