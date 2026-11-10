import { useEffect, useState, useRef } from 'react';
import { useNavigate, useSearchParams, Link } from 'react-router-dom';
import { GitBranch, CheckCircle2, AlertCircle, ArrowLeft } from 'lucide-react';
import { githubService } from '../services/githubService.js';

export default function GithubCallbackPage() {
  const [searchParams] = useSearchParams();
  const navigate = useNavigate();

  const [status, setStatus] = useState('processing'); // 'processing' | 'success' | 'error'
  const [errorMessage, setErrorMessage] = useState('');
  const handledRef = useRef(false);

  useEffect(() => {
    if (handledRef.current) return;
    handledRef.current = true;

    const code = searchParams.get('code');
    const state = searchParams.get('state');
    const error = searchParams.get('error');
    const errorDescription = searchParams.get('error_description');

    if (error) {
      setStatus('error');
      setErrorMessage(errorDescription || `GitHub authorization failed (${error})`);
      return;
    }

    if (!code || !state) {
      setStatus('error');
      setErrorMessage('Missing OAuth authorization parameters (code or state).');
      return;
    }

    githubService.handleCallback({ code, state })
      .then(() => {
        setStatus('success');
        setTimeout(() => {
          navigate('/repositories', { replace: true });
        }, 1200);
      })
      .catch((err) => {
        setStatus('error');
        setErrorMessage(
          err.response?.data?.message ||
          'Failed to verify and connect GitHub account. State parameter may be invalid or expired.'
        );
      });
  }, [searchParams, navigate]);

  return (
    <div style={{
      minHeight: '80vh',
      display: 'flex',
      alignItems: 'center',
      justifyContent: 'center',
      padding: '2rem',
      fontFamily: '-apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, sans-serif'
    }}>
      <div style={{
        maxWidth: '480px',
        width: '100%',
        backgroundColor: '#ffffff',
        border: '1px solid #e2e8f0',
        borderRadius: '8px',
        padding: '2.5rem',
        textAlign: 'center',
        boxShadow: '0 4px 6px -1px rgba(0, 0, 0, 0.05)'
      }}>
        {status === 'processing' && (
          <div>
            <div style={{
              display: 'inline-flex',
              alignItems: 'center',
              justifyContent: 'center',
              width: '56px',
              height: '56px',
              borderRadius: '12px',
              backgroundColor: '#f0f9ff',
              color: '#0284c7',
              marginBottom: '1rem'
            }}>
              <GitBranch size={28} />
            </div>
            <h2 style={{ fontSize: '1.25rem', fontWeight: 600, color: '#0f172a', marginBottom: '0.5rem' }}>
              Connecting GitHub Account
            </h2>
            <p style={{ color: '#64748b', fontSize: '0.9375rem', margin: 0 }}>
              Verifying OAuth token and securing webhook permissions with GitHub...
            </p>
          </div>
        )}

        {status === 'success' && (
          <div>
            <div style={{
              display: 'inline-flex',
              alignItems: 'center',
              justifyContent: 'center',
              width: '56px',
              height: '56px',
              borderRadius: '12px',
              backgroundColor: '#ecfdf5',
              color: '#10b981',
              marginBottom: '1rem'
            }}>
              <CheckCircle2 size={28} />
            </div>
            <h2 style={{ fontSize: '1.25rem', fontWeight: 600, color: '#0f172a', marginBottom: '0.5rem' }}>
              Connected Successfully!
            </h2>
            <p style={{ color: '#64748b', fontSize: '0.9375rem', margin: 0 }}>
              Your GitHub account is now linked. Redirecting to Repositories...
            </p>
          </div>
        )}

        {status === 'error' && (
          <div>
            <div style={{
              display: 'inline-flex',
              alignItems: 'center',
              justifyContent: 'center',
              width: '56px',
              height: '56px',
              borderRadius: '12px',
              backgroundColor: '#fef2f2',
              color: '#ef4444',
              marginBottom: '1rem'
            }}>
              <AlertCircle size={28} />
            </div>
            <h2 style={{ fontSize: '1.25rem', fontWeight: 600, color: '#0f172a', marginBottom: '0.5rem' }}>
              Connection Failed
            </h2>
            <p style={{ color: '#991b1b', fontSize: '0.875rem', marginBottom: '1.5rem', backgroundColor: '#fef2f2', padding: '0.75rem', borderRadius: '6px' }}>
              {errorMessage}
            </p>
            <Link
              to="/repositories"
              style={{
                display: 'inline-flex',
                alignItems: 'center',
                gap: '0.5rem',
                padding: '0.625rem 1.25rem',
                backgroundColor: '#0284c7',
                color: '#ffffff',
                borderRadius: '6px',
                textDecoration: 'none',
                fontSize: '0.875rem',
                fontWeight: 500
              }}
            >
              <ArrowLeft size={16} />
              <span>Back to Repositories</span>
            </Link>
          </div>
        )}
      </div>
    </div>
  );
}

