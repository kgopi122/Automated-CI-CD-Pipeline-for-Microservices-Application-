import { Link } from 'react-router-dom';
import { FileQuestion, ArrowLeft } from 'lucide-react';

export default function NotFoundPage() {
  return (
    <div style={{ maxWidth: '600px', margin: '3rem auto', textAlign: 'center', padding: '1rem' }}>
      <div style={{
        backgroundColor: '#ffffff',
        border: '1px solid #e2e8f0',
        borderRadius: '8px',
        padding: '3rem 2rem',
        boxShadow: '0 1px 3px 0 rgba(0, 0, 0, 0.05)'
      }}>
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
          <FileQuestion size={28} />
        </div>
        <h2 style={{ fontSize: '1.5rem', fontWeight: 600, color: '#0f172a', marginBottom: '0.5rem' }}>
          Page Not Found
        </h2>
        <p style={{ color: '#64748b', fontSize: '0.9375rem', marginBottom: '1.75rem' }}>
          The requested page could not be found or you do not have permission to view it.
        </p>
        <Link
          to="/"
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
          <span>Back to Overview</span>
        </Link>
      </div>
    </div>
  );
}

