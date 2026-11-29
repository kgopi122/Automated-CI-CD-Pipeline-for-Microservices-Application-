import { useState, useMemo } from 'react';
import CodeMirror from '@uiw/react-codemirror';
import { oneDark } from '@codemirror/theme-one-dark';
import { yaml } from '@codemirror/lang-yaml';
import { StreamLanguage } from '@codemirror/language';
import { groovy } from '@codemirror/legacy-modes/mode/groovy';
import { dockerFile } from '@codemirror/legacy-modes/mode/dockerfile';
import {
  Copy,
  Check,
  Edit3,
  Save,
  ShieldCheck,
  RefreshCw,
  AlertCircle,
  CheckCircle2,
  FileCode2,
} from 'lucide-react';

const SOURCE_BADGES = {
  DETECTED: { label: 'Detected from Repository', bg: '#dcfce7', color: '#166534' },
  AI_GENERATED: { label: 'AI Generated — Not Present in Repository', bg: '#ede9fe', color: '#5b21b6' },
  NOT_REQUIRED: { label: 'Not Required', bg: '#f1f5f9', color: '#475569' },
  NEEDS_CONFIGURATION: { label: 'Needs Configuration', bg: '#fef3c7', color: '#92400e' },
  CUSTOM: { label: 'Edited by User', bg: '#e0f2fe', color: '#0369a1' },
};

export default function ConfigCodeEditor({
  title,
  fileType, // 'JENKINSFILE' | 'DOCKERFILE' | 'DOCKER_COMPOSE'
  files = [],
  selectedIndex = 0,
  onSelectIndex,
  onContentChange,
  onValidate,
  onRegenerate,
  validationResult,
  validating = false,
  regenerating = false,
  helperNote,
}) {
  const [isEditing, setIsEditing] = useState(false);
  const [copied, setCopied] = useState(false);

  const activeFile = files[selectedIndex] || files[0] || null;

  const extensions = useMemo(() => {
    if (fileType === 'DOCKER_COMPOSE') {
      return [yaml()];
    }
    if (fileType === 'DOCKERFILE') {
      return [StreamLanguage.define(dockerFile)];
    }
    return [StreamLanguage.define(groovy)];
  }, [fileType]);

  if (!activeFile) {
    return null;
  }

  const badge = SOURCE_BADGES[activeFile.source] || SOURCE_BADGES.NEEDS_CONFIGURATION;
  const canRegenerate = activeFile.source !== 'DETECTED' && typeof onRegenerate === 'function';

  const handleCopy = async () => {
    try {
      await navigator.clipboard.writeText(activeFile.content || '');
      setCopied(true);
      setTimeout(() => setCopied(false), 1800);
    } catch {
      // Clipboard fallback ignored
    }
  };

  return (
    <div style={{ border: '1px solid #cbd5e1', borderRadius: '8px', overflow: 'hidden', backgroundColor: '#ffffff' }}>
      {/* Section Header */}
      <div style={{
        padding: '0.75rem 1rem',
        backgroundColor: '#f8fafc',
        borderBottom: '1px solid #e2e8f0',
        display: 'flex',
        alignItems: 'center',
        justifyContent: 'space-between',
        flexWrap: 'wrap',
        gap: '0.5rem',
      }}>
        <div style={{ display: 'flex', alignItems: 'center', gap: '0.5rem', flexWrap: 'wrap' }}>
          <FileCode2 size={16} color="#0284c7" />
          <strong style={{ fontSize: '0.875rem', color: '#0f172a' }}>{title}</strong>
          <code style={{ fontSize: '0.75rem', color: '#334155', backgroundColor: '#e2e8f0', padding: '0.1rem 0.45rem', borderRadius: '4px' }}>
            {activeFile.path || activeFile.filename}
          </code>
          <span style={{
            fontSize: '0.7rem',
            fontWeight: 700,
            padding: '0.15rem 0.5rem',
            borderRadius: '9999px',
            backgroundColor: badge.bg,
            color: badge.color,
          }}>
            {badge.label}
          </span>
        </div>

        {/* Actions */}
        <div style={{ display: 'flex', alignItems: 'center', gap: '0.4rem', flexWrap: 'wrap' }}>
          {files.length > 1 && (
            <select
              value={selectedIndex}
              onChange={(e) => onSelectIndex && onSelectIndex(Number(e.target.value))}
              style={{ fontSize: '0.75rem', padding: '0.25rem 0.45rem', borderRadius: '5px', border: '1px solid #cbd5e1', backgroundColor: '#ffffff' }}
            >
              {files.map((f, idx) => (
                <option key={f.path || idx} value={idx}>
                  {f.path} ({f.serviceName || 'root'})
                </option>
              ))}
            </select>
          )}
          <button
            type="button"
            onClick={handleCopy}
            style={{ display: 'inline-flex', alignItems: 'center', gap: '0.25rem', padding: '0.25rem 0.55rem', fontSize: '0.75rem', borderRadius: '5px', border: '1px solid #cbd5e1', backgroundColor: '#ffffff', cursor: 'pointer' }}
          >
            {copied ? <Check size={12} color="#059669" /> : <Copy size={12} />}
            <span>{copied ? 'Copied' : 'Copy'}</span>
          </button>
          <button
            type="button"
            onClick={() => setIsEditing((prev) => !prev)}
            style={{ display: 'inline-flex', alignItems: 'center', gap: '0.25rem', padding: '0.25rem 0.55rem', fontSize: '0.75rem', borderRadius: '5px', border: '1px solid #cbd5e1', backgroundColor: isEditing ? '#0284c7' : '#ffffff', color: isEditing ? '#ffffff' : '#0f172a', cursor: 'pointer' }}
          >
            {isEditing ? <Save size={12} /> : <Edit3 size={12} />}
            <span>{isEditing ? 'Save Changes' : 'Edit'}</span>
          </button>
          <button
            type="button"
            disabled={validating}
            onClick={() => onValidate && onValidate(activeFile)}
            style={{ display: 'inline-flex', alignItems: 'center', gap: '0.25rem', padding: '0.25rem 0.55rem', fontSize: '0.75rem', borderRadius: '5px', border: '1px solid #cbd5e1', backgroundColor: '#ffffff', cursor: 'pointer' }}
          >
            <ShieldCheck size={12} color="#059669" />
            <span>{validating ? 'Validating...' : 'Validate'}</span>
          </button>
          {canRegenerate && (
            <button
              type="button"
              disabled={regenerating}
              onClick={() => onRegenerate()}
              style={{ display: 'inline-flex', alignItems: 'center', gap: '0.25rem', padding: '0.25rem 0.55rem', fontSize: '0.75rem', borderRadius: '5px', border: '1px solid #cbd5e1', backgroundColor: '#ffffff', cursor: 'pointer' }}
            >
              <RefreshCw size={12} />
              <span>{regenerating ? 'Generating...' : 'Regenerate'}</span>
            </button>
          )}
        </div>
      </div>

      {/* Compatibility / Service Helper Note */}
      {(helperNote || activeFile.compatibilityNote) && (
        <div style={{ padding: '0.4rem 1rem', fontSize: '0.75rem', color: '#475569', backgroundColor: '#f1f5f9', borderBottom: '1px solid #e2e8f0' }}>
          {activeFile.compatibilityNote || helperNote}
          {activeFile.buildContext && ` • Context: ${activeFile.buildContext}`}
        </div>
      )}

      {/* IDE CodeMirror Editor (fixed 400px height, independent scroll) */}
      <div style={{ height: '400px', overflow: 'hidden', fontSize: '13px' }}>
        <CodeMirror
          value={activeFile.content || ''}
          height="400px"
          theme={oneDark}
          extensions={extensions}
          editable={isEditing}
          onChange={(val) => onContentChange && onContentChange(val)}
          basicSetup={{
            lineNumbers: true,
            highlightActiveLineGutter: true,
            foldGutter: true,
          }}
        />
      </div>

      {/* Validation Output */}
      {validationResult && (
        <div style={{
          padding: '0.6rem 1rem',
          borderTop: '1px solid #e2e8f0',
          backgroundColor: validationResult.valid ? '#f0fdf4' : '#fef2f2',
          fontSize: '0.75rem',
        }}>
          {validationResult.valid ? (
            <div style={{ display: 'flex', alignItems: 'center', gap: '0.4rem', color: '#166534', fontWeight: 600 }}>
              <CheckCircle2 size={14} />
              <span>Configuration is valid</span>
            </div>
          ) : (
            <div style={{ display: 'flex', flexDirection: 'column', gap: '0.25rem', color: '#991b1b' }}>
              {validationResult.errors?.map((err, i) => (
                <div key={i} style={{ display: 'flex', alignItems: 'center', gap: '0.35rem' }}>
                  <AlertCircle size={13} />
                  <span>Line {err.line}: {err.message}</span>
                </div>
              ))}
            </div>
          )}
          {validationResult.warnings?.length > 0 && (
            <div style={{ marginTop: '0.25rem', color: '#92400e', display: 'flex', flexDirection: 'column', gap: '0.15rem' }}>
              {validationResult.warnings.map((w, i) => (
                <div key={i}>Warning (Line {w.line}): {w.message}</div>
              ))}
            </div>
          )}
        </div>
      )}
    </div>
  );
}
