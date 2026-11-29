import { useState, useEffect, useCallback } from 'react';
import { useNavigate } from 'react-router-dom';
import {
  Terminal,
  RefreshCw,
  Clock,
  GitBranch,
  GitCommit,
  User,
  CheckCircle2,
  Loader2,
  AlertCircle,
  XCircle,
  StopCircle,
  HelpCircle,
  ChevronLeft,
  ChevronRight,
  Filter,
} from 'lucide-react';
import {
  buildService,
  BUILD_STATUSES,
} from '../services/buildService.js';

export default function BuildsPage() {
  const navigate = useNavigate();

  const [builds, setBuilds] = useState([]);
  const [page, setPage] = useState(0);
  const [totalPages, setTotalPages] = useState(0);
  const [totalElements, setTotalElements] = useState(0);
  const [pageSize] = useState(15);
  const [statusFilter, setStatusFilter] = useState('');
  const [loading, setLoading] = useState(true);
  const [refreshing, setRefreshing] = useState(false);
  const [error, setError] = useState(null);

  const fetchBuilds = useCallback(
    async (currentPage = 0, currentStatus = statusFilter, isRefresh = false) => {
      if (isRefresh) setRefreshing(true);
      else setLoading(true);
      setError(null);

      try {
        const response = await buildService.listBuilds({
          page: currentPage,
          size: pageSize,
          status: currentStatus || undefined,
        });

        setBuilds(response.content || []);
        setPage(response.page ?? 0);
        setTotalPages(response.totalPages ?? 0);
        setTotalElements(response.totalElements ?? 0);
      } catch (err) {
        setError(err.message || 'Failed to fetch build history');
      } finally {
        setLoading(false);
        setRefreshing(false);
      }
    },
    [pageSize, statusFilter]
  );

  useEffect(() => {
    fetchBuilds(0, statusFilter);
  }, [fetchBuilds, statusFilter]);

  const handlePageChange = (newPage) => {
    if (newPage >= 0 && newPage < totalPages) {
      fetchBuilds(newPage, statusFilter);
    }
  };

  const handleFilterChange = (e) => {
    const val = e.target.value;
    setStatusFilter(val);
    setPage(0);
  };

  const getStatusBadge = (status) => {
    switch (status) {
      case BUILD_STATUSES.SUCCESS:
        return {
          icon: CheckCircle2,
          color: '#16a34a',
          bg: '#f0fdf4',
          border: '#bbf7d0',
          label: 'Success',
        };
      case BUILD_STATUSES.BUILDING:
        return {
          icon: Loader2,
          color: '#2563eb',
          bg: '#eff6ff',
          border: '#bfdbfe',
          label: 'Building',
          spin: true,
        };
      case BUILD_STATUSES.QUEUED:
        return {
          icon: Clock,
          color: '#d97706',
          bg: '#fffbeb',
          border: '#fde68a',
          label: 'Queued',
        };
      case BUILD_STATUSES.TRIGGERING:
        return {
          icon: Loader2,
          color: '#0284c7',
          bg: '#f0f9ff',
          border: '#bae6fd',
          label: 'Triggering',
          spin: true,
        };
      case BUILD_STATUSES.PENDING:
        return {
          icon: Clock,
          color: '#64748b',
          bg: '#f8fafc',
          border: '#e2e8f0',
          label: 'Pending',
        };
      case BUILD_STATUSES.CANCELLATION_REQUESTED:
        return {
          icon: StopCircle,
          color: '#ea580c',
          bg: '#fff7ed',
          border: '#fed7aa',
          label: 'Cancelling...',
          spin: true,
        };
      case BUILD_STATUSES.ABORTED:
        return {
          icon: StopCircle,
          color: '#dc2626',
          bg: '#fef2f2',
          border: '#fecaca',
          label: 'Aborted',
        };
      case BUILD_STATUSES.FAILED:
        return {
          icon: XCircle,
          color: '#dc2626',
          bg: '#fef2f2',
          border: '#fecaca',
          label: 'Failed',
        };
      case BUILD_STATUSES.UNCERTAIN:
        return {
          icon: HelpCircle,
          color: '#d97706',
          bg: '#fffbeb',
          border: '#fde68a',
          label: 'Uncertain',
        };
      default:
        return {
          icon: Clock,
          color: '#64748b',
          bg: '#f8fafc',
          border: '#e2e8f0',
          label: status || 'Unknown',
        };
    }
  };

  return (
    <div style={{ display: 'flex', flexDirection: 'column', gap: '1.25rem' }}>
      {/* Header Bar */}
      <div
        style={{
          display: 'flex',
          justifyContent: 'space-between',
          alignItems: 'center',
          flexWrap: 'wrap',
          gap: '1rem',
        }}
      >
        <div>
          <h1 style={{ fontSize: '1.375rem', fontWeight: 700, margin: 0, color: 'var(--text-primary)', letterSpacing: '-0.02em' }}>
            Build History
          </h1>
          <p style={{ margin: '4px 0 0', color: '#64748b', fontSize: '0.875rem' }}>
            Monitor execution status, inspect discrete stages, and view progressive build logs.
          </p>
        </div>

        <div style={{ display: 'flex', alignItems: 'center', gap: '12px' }}>
          {/* Status Filter */}
          <div
            style={{
              display: 'flex',
              alignItems: 'center',
              gap: '6px',
              backgroundColor: '#ffffff',
              border: '1px solid #cbd5e1',
              borderRadius: '6px',
              padding: '4px 10px',
            }}
          >
            <Filter size={14} color="#64748b" />
            <select
              value={statusFilter}
              onChange={handleFilterChange}
              aria-label="Filter builds by status"
              style={{
                border: 'none',
                outline: 'none',
                backgroundColor: 'transparent',
                fontSize: '0.8125rem',
                color: '#334155',
                cursor: 'pointer',
              }}
            >
              <option value="">All Statuses</option>
              {Object.values(BUILD_STATUSES).map((st) => (
                <option key={st} value={st}>
                  {st}
                </option>
              ))}
            </select>
          </div>

          {/* Refresh Action */}
          <button
            onClick={() => fetchBuilds(page, statusFilter, true)}
            disabled={refreshing || loading}
            title="Refresh build list"
            style={{
              display: 'flex',
              alignItems: 'center',
              gap: '6px',
              backgroundColor: '#ffffff',
              border: '1px solid #cbd5e1',
              borderRadius: '6px',
              padding: '6px 12px',
              fontSize: '0.8125rem',
              color: '#334155',
              cursor: refreshing || loading ? 'not-allowed' : 'pointer',
            }}
          >
            <RefreshCw size={14} className={refreshing ? 'spin-icon' : ''} />
            <span>Refresh</span>
          </button>
        </div>
      </div>

      {/* Error Notice */}
      {error && (
        <div
          style={{
            backgroundColor: '#fef2f2',
            color: '#991b1b',
            border: '1px solid #fecaca',
            borderRadius: '6px',
            padding: '12px 16px',
            marginBottom: '20px',
            display: 'flex',
            alignItems: 'center',
            gap: '8px',
          }}
        >
          <AlertCircle size={18} />
          <span style={{ fontSize: '0.875rem' }}>{error}</span>
        </div>
      )}

      {/* Builds Table / Card List */}
      <div
        style={{
          backgroundColor: '#ffffff',
          borderRadius: '8px',
          border: '1px solid #e2e8f0',
          overflow: 'hidden',
          boxShadow: '0 1px 3px 0 rgba(0, 0, 0, 0.05)',
        }}
      >
        {loading ? (
          <div
            style={{
              padding: '48px 16px',
              textAlign: 'center',
              color: '#64748b',
              display: 'flex',
              flexDirection: 'column',
              alignItems: 'center',
              gap: '12px',
            }}
          >
            <Loader2 size={24} className="spin-icon" color="#2563eb" />
            <span style={{ fontSize: '0.875rem' }}>Loading builds...</span>
          </div>
        ) : builds.length === 0 ? (
          <div
            style={{
              padding: '64px 16px',
              textAlign: 'center',
              color: '#64748b',
              display: 'flex',
              flexDirection: 'column',
              alignItems: 'center',
              gap: '12px',
            }}
          >
            <Terminal size={40} color="#94a3b8" />
            <h3 style={{ margin: 0, fontSize: '1rem', fontWeight: 600, color: '#0f172a' }}>
              No builds found
            </h3>
            <p style={{ margin: 0, fontSize: '0.875rem', maxWidth: '420px', lineHeight: '1.4' }}>
              {statusFilter
                ? `No builds match the status filter "${statusFilter}".`
                : 'Trigger a build from linked repositories to view execution history and logs.'}
            </p>
          </div>
        ) : (
          <div style={{ overflowX: 'auto' }}>
            <table style={{ width: '100%', borderCollapse: 'collapse', textAlign: 'left' }}>
              <thead>
                <tr
                  style={{
                    backgroundColor: '#f8fafc',
                    borderBottom: '1px solid #e2e8f0',
                    fontSize: '0.75rem',
                    color: '#64748b',
                    textTransform: 'uppercase',
                    letterSpacing: '0.05em',
                  }}
                >
                  <th style={{ padding: '12px 16px' }}>Build</th>
                  <th style={{ padding: '12px 16px' }}>Repository</th>
                  <th style={{ padding: '12px 16px' }}>Branch / Commit</th>
                  <th style={{ padding: '12px 16px' }}>Status</th>
                  <th style={{ padding: '12px 16px' }}>Duration</th>
                  <th style={{ padding: '12px 16px' }}>Triggered By</th>
                  <th style={{ padding: '12px 16px', textAlign: 'right' }}>Action</th>
                </tr>
              </thead>
              <tbody style={{ fontSize: '0.875rem', color: '#0f172a' }}>
                {builds.map((build) => {
                  const badge = getStatusBadge(build.status);
                  const Icon = badge.icon;

                  return (
                    <tr
                      key={build.id}
                      data-testid={`build-row-${build.id}`}
                      style={{
                        borderBottom: '1px solid #f1f5f9',
                        transition: 'background-color 0.15s ease',
                        cursor: 'pointer',
                      }}
                      onClick={() => navigate(`/builds/${build.id}`)}
                    >
                      {/* Build Number */}
                      <td style={{ padding: '14px 16px', fontWeight: 600 }}>
                        #{build.buildNumber || build.id}
                      </td>

                      {/* Repository */}
                      <td style={{ padding: '14px 16px', color: '#334155' }}>
                        <div>{build.repositoryName || 'Platform Build'}</div>
                        {build.pipelineName && (
                          <div style={{ fontSize: '0.75rem', color: '#64748b' }}>
                            {build.pipelineName}
                          </div>
                        )}
                      </td>

                      {/* Branch & Commit */}
                      <td style={{ padding: '14px 16px' }}>
                        <div style={{ display: 'flex', alignItems: 'center', gap: '6px' }}>
                          <GitBranch size={14} color="#64748b" />
                          <span>{build.branch || 'main'}</span>
                        </div>
                        {build.commitHash && (
                          <div
                            style={{
                              display: 'flex',
                              alignItems: 'center',
                              gap: '4px',
                              fontSize: '0.75rem',
                              fontFamily: 'monospace',
                              color: '#64748b',
                              marginTop: '2px',
                            }}
                          >
                            <GitCommit size={12} />
                            <span>{build.commitHash.substring(0, 7)}</span>
                          </div>
                        )}
                      </td>

                      {/* Status */}
                      <td style={{ padding: '14px 16px' }}>
                        <div
                          style={{
                            display: 'inline-flex',
                            alignItems: 'center',
                            gap: '6px',
                            backgroundColor: badge.bg,
                            color: badge.color,
                            border: `1px solid ${badge.border}`,
                            padding: '3px 8px',
                            borderRadius: '12px',
                            fontSize: '0.75rem',
                            fontWeight: 600,
                          }}
                        >
                          <Icon size={12} className={badge.spin ? 'spin-icon' : ''} />
                          <span>{badge.label}</span>
                        </div>
                      </td>

                      {/* Duration & Started Time */}
                      <td style={{ padding: '14px 16px', color: '#475569' }}>
                        <div style={{ fontWeight: 500 }}>
                          {build.durationSeconds != null ? `${build.durationSeconds}s` : '—'}
                        </div>
                        <div style={{ fontSize: '0.75rem', color: '#94a3b8' }}>
                          {build.startedAt ? new Date(build.startedAt).toLocaleDateString() : 'Pending'}
                        </div>
                      </td>

                      {/* Triggered By */}
                      <td style={{ padding: '14px 16px', color: '#64748b' }}>
                        <div style={{ display: 'flex', alignItems: 'center', gap: '6px' }}>
                          <User size={14} />
                          <span>{build.commitAuthor || 'system'}</span>
                        </div>
                      </td>

                      {/* Actions */}
                      <td style={{ padding: '14px 16px', textAlign: 'right' }}>
                        <button
                          onClick={(e) => {
                            e.stopPropagation();
                            navigate(`/builds/${build.id}`);
                          }}
                          style={{
                            backgroundColor: '#f8fafc',
                            border: '1px solid #cbd5e1',
                            borderRadius: '4px',
                            padding: '4px 10px',
                            fontSize: '0.75rem',
                            fontWeight: 500,
                            color: '#0f172a',
                            cursor: 'pointer',
                          }}
                        >
                          Details
                        </button>
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}

        {/* Pagination Footer */}
        {totalPages > 1 && (
          <div
            style={{
              display: 'flex',
              justifyContent: 'space-between',
              alignItems: 'center',
              padding: '12px 16px',
              borderTop: '1px solid #e2e8f0',
              backgroundColor: '#f8fafc',
              fontSize: '0.8125rem',
              color: '#64748b',
            }}
          >
            <div>
              Showing page {page + 1} of {totalPages} ({totalElements} total builds)
            </div>

            <div style={{ display: 'flex', gap: '8px' }}>
              <button
                onClick={() => handlePageChange(page - 1)}
                disabled={page === 0}
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  gap: '4px',
                  backgroundColor: '#ffffff',
                  border: '1px solid #cbd5e1',
                  borderRadius: '4px',
                  padding: '4px 10px',
                  cursor: page === 0 ? 'not-allowed' : 'pointer',
                  opacity: page === 0 ? 0.5 : 1,
                  fontSize: '0.75rem',
                }}
              >
                <ChevronLeft size={14} />
                <span>Previous</span>
              </button>

              <button
                onClick={() => handlePageChange(page + 1)}
                disabled={page >= totalPages - 1}
                style={{
                  display: 'flex',
                  alignItems: 'center',
                  gap: '4px',
                  backgroundColor: '#ffffff',
                  border: '1px solid #cbd5e1',
                  borderRadius: '4px',
                  padding: '4px 10px',
                  cursor: page >= totalPages - 1 ? 'not-allowed' : 'pointer',
                  opacity: page >= totalPages - 1 ? 0.5 : 1,
                  fontSize: '0.75rem',
                }}
              >
                <span>Next</span>
                <ChevronRight size={14} />
              </button>
            </div>
          </div>
        )}
      </div>
    </div>
  );
}
