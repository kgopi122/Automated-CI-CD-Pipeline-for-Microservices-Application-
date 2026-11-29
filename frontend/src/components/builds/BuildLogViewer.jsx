import { useState, useEffect, useRef, useCallback } from 'react';
import {
  Terminal,
  RefreshCw,
  Play,
  Pause,
  ArrowDown,
  Copy,
  Check,
  AlertTriangle,
} from 'lucide-react';
import { buildService } from '../../services/buildService.js';

const MAX_LOG_LINES = 5000;
const POLL_INTERVAL_MS = 2500;

export default function BuildLogViewer({
  buildId,
  isBuildTerminal = false,
  logAvailableTrigger = 0,
}) {
  const [lines, setLines] = useState([]);
  const [byteOffset, setByteOffset] = useState(0);
  const [isEndOfLog, setIsEndOfLog] = useState(false);
  const [hasLogs, setHasLogs] = useState(false);
  const [isLoading, setIsLoading] = useState(false);
  const [error, setError] = useState(null);
  const [autoRefreshEnabled, setAutoRefreshEnabled] = useState(true);
  const [copied, setCopied] = useState(false);
  const [truncatedCount, setTruncatedCount] = useState(0);

  const containerRef = useRef(null);
  const isNearBottomRef = useRef(true);
  const byteOffsetRef = useRef(0);
  const isEndOfLogRef = useRef(false);

  // Keep refs synchronized with state for callback closures
  byteOffsetRef.current = byteOffset;
  isEndOfLogRef.current = isEndOfLog;

  // Track scroll position to decide whether to auto-scroll
  const handleScroll = () => {
    if (!containerRef.current) return;
    const { scrollTop, scrollHeight, clientHeight } = containerRef.current;
    isNearBottomRef.current = scrollHeight - scrollTop - clientHeight < 60;
  };

  const scrollToBottom = () => {
    if (containerRef.current) {
      containerRef.current.scrollTop = containerRef.current.scrollHeight;
    }
  };

  const fetchNextLogs = useCallback(async (forced = false) => {
    if (!buildId) return;
    if (!forced && isEndOfLogRef.current) return;

    setIsLoading(true);
    setError(null);

    try {
      const currentOffset = byteOffsetRef.current;
      const response = await buildService.getBuildLogs(buildId, currentOffset, 200);

      const incomingHasLogs = response.hasLogs ?? false;
      const endOfLog = response.isEndOfLog ?? response.endOfLog ?? false;
      const nextOffset = response.nextByteOffset ?? currentOffset;
      const newLines = response.lines || [];

      setHasLogs(incomingHasLogs);
      setIsEndOfLog(endOfLog);

      if (newLines.length > 0 && nextOffset > currentOffset) {
        setLines((prev) => {
          const combined = [...prev, ...newLines];
          if (combined.length > MAX_LOG_LINES) {
            const excess = combined.length - MAX_LOG_LINES;
            setTruncatedCount((c) => c + excess);
            return combined.slice(excess);
          }
          return combined;
        });
        setByteOffset(nextOffset);

        // Auto-scroll only if already near bottom
        if (isNearBottomRef.current) {
          setTimeout(scrollToBottom, 50);
        }
      } else if (endOfLog) {
        setByteOffset(nextOffset);
      }
    } catch (err) {
      setError(err.message || 'Failed to fetch build logs');
    } finally {
      setIsLoading(false);
    }
  }, [buildId]);

  // Initial fetch on mount or buildId change
  useEffect(() => {
    setLines([]);
    setByteOffset(0);
    setIsEndOfLog(false);
    setHasLogs(false);
    setTruncatedCount(0);
    byteOffsetRef.current = 0;
    isEndOfLogRef.current = false;
    isNearBottomRef.current = true;

    fetchNextLogs(true);
  }, [buildId, fetchNextLogs]);

  // Fetch when SSE notifies of LOG_CHUNK_AVAILABLE
  useEffect(() => {
    if (logAvailableTrigger > 0 && autoRefreshEnabled) {
      fetchNextLogs();
    }
  }, [logAvailableTrigger, autoRefreshEnabled, fetchNextLogs]);

  // Periodic polling fallback when build is active and not at end-of-log
  useEffect(() => {
    if (!autoRefreshEnabled || isEndOfLog || isBuildTerminal) {
      return;
    }

    const interval = setInterval(() => {
      fetchNextLogs();
    }, POLL_INTERVAL_MS);

    return () => clearInterval(interval);
  }, [autoRefreshEnabled, isEndOfLog, isBuildTerminal, fetchNextLogs]);

  const handleCopy = () => {
    if (lines.length === 0) return;
    navigator.clipboard.writeText(lines.join('\n')).then(() => {
      setCopied(true);
      setTimeout(() => setCopied(false), 2000);
    });
  };

  const handleManualRefresh = () => {
    fetchNextLogs(true);
  };

  return (
    <div
      style={{
        backgroundColor: '#0f172a',
        borderRadius: '8px',
        border: '1px solid #1e293b',
        overflow: 'hidden',
        display: 'flex',
        flexDirection: 'column',
        boxShadow: '0 4px 6px -1px rgba(0, 0, 0, 0.1)',
      }}
    >
      {/* Terminal Toolbar */}
      <div
        style={{
          display: 'flex',
          justifyContent: 'space-between',
          alignItems: 'center',
          backgroundColor: '#1e293b',
          padding: '10px 16px',
          borderBottom: '1px solid #334155',
          color: '#e2e8f0',
        }}
      >
        <div style={{ display: 'flex', alignItems: 'center', gap: '8px' }}>
          <Terminal size={18} color="#38bdf8" />
          <span style={{ fontSize: '0.875rem', fontWeight: 600 }}>Execution Logs</span>
          {isLoading && (
            <span
              style={{
                fontSize: '0.75rem',
                color: '#94a3b8',
                backgroundColor: 'rgba(255, 255, 255, 0.08)',
                padding: '2px 8px',
                borderRadius: '12px',
              }}
            >
              Syncing...
            </span>
          )}
          {isEndOfLog && (
            <span
              style={{
                fontSize: '0.75rem',
                color: '#4ade80',
                backgroundColor: 'rgba(74, 222, 128, 0.1)',
                padding: '2px 8px',
                borderRadius: '12px',
              }}
            >
              Stream Complete
            </span>
          )}
        </div>

        <div style={{ display: 'flex', alignItems: 'center', gap: '8px' }}>
          {/* Pause / Resume Auto-Refresh */}
          {!isBuildTerminal && !isEndOfLog && (
            <button
              onClick={() => setAutoRefreshEnabled((prev) => !prev)}
              title={autoRefreshEnabled ? 'Pause auto-refresh' : 'Resume auto-refresh'}
              style={{
                display: 'flex',
                alignItems: 'center',
                gap: '4px',
                backgroundColor: autoRefreshEnabled ? 'rgba(56, 189, 248, 0.1)' : 'rgba(255, 255, 255, 0.05)',
                color: autoRefreshEnabled ? '#38bdf8' : '#94a3b8',
                border: '1px solid',
                borderColor: autoRefreshEnabled ? '#0284c7' : '#475569',
                borderRadius: '4px',
                padding: '4px 10px',
                fontSize: '0.75rem',
                fontWeight: 500,
                cursor: 'pointer',
              }}
            >
              {autoRefreshEnabled ? <Pause size={14} /> : <Play size={14} />}
              <span>{autoRefreshEnabled ? 'Live Stream On' : 'Paused'}</span>
            </button>
          )}

          {/* Manual Refresh */}
          <button
            onClick={handleManualRefresh}
            title="Fetch latest log lines"
            disabled={isLoading}
            style={{
              backgroundColor: 'transparent',
              color: '#e2e8f0',
              border: '1px solid #475569',
              borderRadius: '4px',
              padding: '4px 8px',
              cursor: isLoading ? 'not-allowed' : 'pointer',
              display: 'flex',
              alignItems: 'center',
              opacity: isLoading ? 0.5 : 1,
            }}
          >
            <RefreshCw size={14} className={isLoading ? 'spin-icon' : ''} />
          </button>

          {/* Scroll to Bottom */}
          <button
            onClick={scrollToBottom}
            title="Scroll to bottom"
            style={{
              backgroundColor: 'transparent',
              color: '#e2e8f0',
              border: '1px solid #475569',
              borderRadius: '4px',
              padding: '4px 8px',
              cursor: 'pointer',
              display: 'flex',
              alignItems: 'center',
            }}
          >
            <ArrowDown size={14} />
          </button>

          {/* Copy Logs */}
          <button
            onClick={handleCopy}
            title="Copy logs to clipboard"
            disabled={lines.length === 0}
            style={{
              display: 'flex',
              alignItems: 'center',
              gap: '4px',
              backgroundColor: copied ? '#15803d' : 'transparent',
              color: '#e2e8f0',
              border: '1px solid',
              borderColor: copied ? '#22c55e' : '#475569',
              borderRadius: '4px',
              padding: '4px 10px',
              fontSize: '0.75rem',
              cursor: lines.length === 0 ? 'not-allowed' : 'pointer',
              opacity: lines.length === 0 ? 0.5 : 1,
            }}
          >
            {copied ? <Check size={14} /> : <Copy size={14} />}
            <span>{copied ? 'Copied' : 'Copy'}</span>
          </button>
        </div>
      </div>

      {/* Truncation warning if memory cap reached */}
      {truncatedCount > 0 && (
        <div
          style={{
            backgroundColor: '#422006',
            color: '#fde047',
            padding: '6px 16px',
            fontSize: '0.75rem',
            display: 'flex',
            alignItems: 'center',
            gap: '6px',
            borderBottom: '1px solid #713f12',
          }}
        >
          <AlertTriangle size={14} />
          <span>Notice: Earliest {truncatedCount} log lines truncated to preserve browser memory.</span>
        </div>
      )}

      {/* Terminal Viewport */}
      <div
        ref={containerRef}
        onScroll={handleScroll}
        data-testid="build-log-viewport"
        style={{
          height: '480px',
          overflowY: 'auto',
          padding: '16px',
          fontFamily: 'ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace',
          fontSize: '0.8125rem',
          lineHeight: '1.5',
          color: '#e2e8f0',
          backgroundColor: '#0f172a',
        }}
      >
        {lines.length > 0 ? (
          <div>
            {lines.map((line, idx) => {
              const upper = typeof line === 'string' ? line.toUpperCase() : '';
              const lineColor =
                upper.includes('ERROR') || upper.includes('FAILURE') || upper.includes('FATAL') || upper.includes('[EMERG]') || upper.includes('EXCEPTION')
                  ? '#fca5a5'
                  : upper.includes('WARN')
                    ? '#fde68a'
                    : upper.includes('FINISHED: SUCCESS') || upper.includes('[PIPELINE] }') || upper.includes('BUILD SUCCESS')
                      ? '#86efac'
                      : upper.includes('[PIPELINE]')
                        ? '#7dd3fc'
                        : '#e2e8f0';
              return (
                <div
                  key={idx}
                  style={{
                    display: 'flex',
                    alignItems: 'flex-start',
                    whiteSpace: 'pre-wrap',
                    wordBreak: 'break-all',
                    color: lineColor,
                  }}
                >
                  <span
                    style={{
                      color: '#64748b',
                      minWidth: '40px',
                      userSelect: 'none',
                      textAlign: 'right',
                      paddingRight: '12px',
                      fontSize: '0.75rem',
                    }}
                  >
                    {idx + 1}
                  </span>
                  <span style={{ flex: 1 }}>{line}</span>
                </div>
              );
            })}

            {isEndOfLog && (
              <div
                style={{
                  color: '#4ade80',
                  padding: '12px 0 4px 52px',
                  fontStyle: 'italic',
                }}
              >
                [Process execution finished — end of log]
              </div>
            )}
          </div>
        ) : (
          <div
            style={{
              height: '100%',
              display: 'flex',
              flexDirection: 'column',
              alignItems: 'center',
              justifyContent: 'center',
              color: '#94a3b8',
              textAlign: 'center',
            }}
          >
            {error ? (
              <div style={{ color: '#f87171' }}>
                <AlertTriangle size={24} style={{ marginBottom: '8px' }} />
                <div>{error}</div>
              </div>
            ) : hasLogs ? (
              <div>Loading build log content...</div>
            ) : isBuildTerminal ? (
              <div>No log output was produced for this build.</div>
            ) : (
              <div>Waiting for log output from orchestration engine...</div>
            )}
          </div>
        )}
      </div>
    </div>
  );
}

