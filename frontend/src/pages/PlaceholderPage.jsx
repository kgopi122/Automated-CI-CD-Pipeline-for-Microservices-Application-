import { Terminal, Clock } from 'lucide-react';

export default function PlaceholderPage({ title, description, icon: Icon = Terminal }) {
  return (
    <div style={{ maxWidth: '1000px', margin: '0 auto' }}>
      <div style={{
        backgroundColor: '#ffffff',
        border: '1px solid #e2e8f0',
        borderRadius: '8px',
        padding: '2.5rem',
        boxShadow: '0 1px 3px 0 rgba(0, 0, 0, 0.05)',
        textAlign: 'center'
      }}>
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
          <Icon size={28} />
        </div>
        <h2 style={{ fontSize: '1.375rem', fontWeight: 600, color: '#0f172a', marginBottom: '0.5rem' }}>
          {title}
        </h2>
        <p style={{ color: '#64748b', fontSize: '0.9375rem', maxWidth: '480px', margin: '0 auto 1.5rem auto' }}>
          {description || `The ${title.toLowerCase()} view is scheduled for module integration in the upcoming phase.`}
        </p>
        <div style={{
          display: 'inline-flex',
          alignItems: 'center',
          gap: '0.5rem',
          padding: '0.375rem 0.875rem',
          backgroundColor: '#f8fafc',
          border: '1px solid #cbd5e1',
          borderRadius: '9999px',
          color: '#475569',
          fontSize: '0.8125rem'
        }}>
          <Clock size={15} />
          <span>Integration Placeholder</span>
        </div>
      </div>
    </div>
  );
}
