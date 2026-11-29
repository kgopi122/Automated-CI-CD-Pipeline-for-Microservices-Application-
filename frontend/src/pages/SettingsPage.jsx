import { useState, useEffect } from 'react';
import { Link } from 'react-router-dom';
import {
  User,
  Shield,
  Github,
  CheckCircle2,
  AlertCircle,
  KeyRound,
  ExternalLink,
  RefreshCw,
} from 'lucide-react';
import { useAuth } from '../hooks/useAuth.js';
import { githubService } from '../services/githubService.js';

export default function SettingsPage() {
  const { user } = useAuth();
  const [githubStatus, setGithubStatus] = useState({ connected: false, account: null });
  const [loadingGithub, setLoadingGithub] = useState(true);

  const loadGithubStatus = async () => {
    setLoadingGithub(true);
    try {
      const status = await githubService.getConnectionStatus();
      setGithubStatus(status || { connected: false, account: null });
    } catch {
      setGithubStatus({ connected: false, account: null });
    } finally {
      setLoadingGithub(false);
    }
  };

  useEffect(() => {
    loadGithubStatus();
  }, []);

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: '1.5rem', maxWidth: '960px' }}>
      {/* Page Header */}
      <div>
        <h1 style={{ fontSize: '1.375rem', fontWeight: 700, color: 'var(--text-primary)', letterSpacing: '-0.02em', margin: 0 }}>
          Settings
        </h1>
        <p style={{ fontSize: '0.875rem', color: 'var(--text-muted)', marginTop: '0.25rem' }}>
          Review your authenticated account profile, role permissions, and connected GitHub integration status.
        </p>
      </div>

      {/* Account Profile Section */}
      <section className="ui-card" style={{ overflow: 'hidden' }}>
        <div style={{
          padding: '1rem 1.25rem',
          borderBottom: '1px solid var(--border-subtle)',
          display: 'flex',
          alignItems: 'center',
          gap: '0.55rem',
        }}>
          <User size={17} color="var(--accent-primary)" />
          <h2 style={{ fontSize: '0.9375rem', fontWeight: 600, margin: 0 }}>Account Profile</h2>
        </div>

        <div style={{
          padding: '1.25rem',
          display: 'grid',
          gridTemplateColumns: 'repeat(auto-fit, minmax(220px, 1fr))',
          gap: '1.25rem',
        }}>
          <div>
            <div style={{ fontSize: '0.75rem', fontWeight: 600, color: 'var(--text-muted)', textTransform: 'uppercase', letterSpacing: '0.04em' }}>
              Full Name
            </div>
            <div style={{ fontSize: '0.9375rem', fontWeight: 500, color: 'var(--text-primary)', marginTop: '0.25rem' }}>
              {user?.fullName || '—'}
            </div>
          </div>

          <div>
            <div style={{ fontSize: '0.75rem', fontWeight: 600, color: 'var(--text-muted)', textTransform: 'uppercase', letterSpacing: '0.04em' }}>
              Username
            </div>
            <div className="ui-mono" style={{ fontSize: '0.875rem', fontWeight: 500, color: 'var(--text-primary)', marginTop: '0.25rem' }}>
              {user?.username || '—'}
            </div>
          </div>

          <div>
            <div style={{ fontSize: '0.75rem', fontWeight: 600, color: 'var(--text-muted)', textTransform: 'uppercase', letterSpacing: '0.04em' }}>
              Email Address
            </div>
            <div style={{ fontSize: '0.9375rem', fontWeight: 500, color: 'var(--text-primary)', marginTop: '0.25rem', wordBreak: 'break-all' }}>
              {user?.email || '—'}
            </div>
          </div>

          <div>
            <div style={{ fontSize: '0.75rem', fontWeight: 600, color: 'var(--text-muted)', textTransform: 'uppercase', letterSpacing: '0.04em' }}>
              Assigned Role
            </div>
            <div style={{ marginTop: '0.3rem' }}>
              <span
                className="ui-badge"
                style={{
                  backgroundColor: 'var(--accent-soft)',
                  color: 'var(--accent-primary)',
                  borderColor: 'var(--accent-border)',
                }}
              >
                <Shield size={12} />
                <span>{user?.role || 'DEVELOPER'}</span>
              </span>
            </div>
          </div>
        </div>
      </section>

      {/* GitHub Integration Section */}
      <section className="ui-card" style={{ overflow: 'hidden' }}>
        <div style={{
          padding: '1rem 1.25rem',
          borderBottom: '1px solid var(--border-subtle)',
          display: 'flex',
          alignItems: 'center',
          justifyContent: 'space-between',
          gap: '0.75rem',
        }}>
          <div style={{ display: 'flex', alignItems: 'center', gap: '0.55rem' }}>
            <Github size={17} color="var(--text-primary)" />
            <h2 style={{ fontSize: '0.9375rem', fontWeight: 600, margin: 0 }}>GitHub OAuth Integration</h2>
          </div>
          <button
            type="button"
            onClick={loadGithubStatus}
            disabled={loadingGithub}
            className="ui-btn ui-btn-secondary"
            style={{ padding: '0.35rem 0.7rem', fontSize: '0.75rem' }}
          >
            <RefreshCw size={13} className={loadingGithub ? 'ui-spin' : ''} />
            <span>Check Status</span>
          </button>
        </div>

        <div style={{ padding: '1.25rem', display: 'flex', alignItems: 'center', justifyContent: 'space-between', flexWrap: 'wrap', gap: '1rem' }}>
          {loadingGithub ? (
            <div style={{ fontSize: '0.875rem', color: 'var(--text-muted)' }}>Checking GitHub connection...</div>
          ) : githubStatus.connected ? (
            <div style={{ display: 'flex', alignItems: 'center', gap: '0.75rem' }}>
              <span
                className="ui-badge"
                style={{
                  backgroundColor: 'var(--success-bg)',
                  color: 'var(--success-text)',
                  borderColor: 'var(--success-border)',
                }}
              >
                <CheckCircle2 size={13} />
                <span>Connected</span>
              </span>
              <span style={{ fontSize: '0.875rem', color: 'var(--text-secondary)' }}>
                Linked GitHub account:{' '}
                <strong style={{ color: 'var(--text-primary)' }}>
                  @{githubStatus.account?.login || githubStatus.account?.username || 'github-user'}
                </strong>
              </span>
            </div>
          ) : (
            <div style={{ display: 'flex', alignItems: 'center', gap: '0.75rem' }}>
              <span
                className="ui-badge"
                style={{
                  backgroundColor: 'var(--warning-bg)',
                  color: 'var(--warning-text)',
                  borderColor: 'var(--warning-border)',
                }}
              >
                <AlertCircle size={13} />
                <span>Not Connected</span>
              </span>
              <span style={{ fontSize: '0.875rem', color: 'var(--text-secondary)' }}>
                Connect your GitHub account on the Repositories page to import and sync repositories.
              </span>
            </div>
          )}

          <Link to="/repositories" className="ui-btn ui-btn-secondary">
            <span>Manage on Repositories</span>
            <ExternalLink size={13} />
          </Link>
        </div>
      </section>

      {/* Security & Token Handling Notice */}
      <section className="ui-card" style={{ overflow: 'hidden' }}>
        <div style={{
          padding: '1rem 1.25rem',
          borderBottom: '1px solid var(--border-subtle)',
          display: 'flex',
          alignItems: 'center',
          gap: '0.55rem',
        }}>
          <KeyRound size={17} color="#059669" />
          <h2 style={{ fontSize: '0.9375rem', fontWeight: 600, margin: 0 }}>Security &amp; Session Policy</h2>
        </div>

        <div style={{ padding: '1.25rem', fontSize: '0.875rem', color: 'var(--text-secondary)', lineHeight: 1.6 }}>
          OAuth access tokens, Jenkins credentials, and webhook secrets are encrypted and stored exclusively on the backend server. Secret values are never transmitted to or rendered in the browser client.
        </div>
      </section>
    </div>
  );
}

