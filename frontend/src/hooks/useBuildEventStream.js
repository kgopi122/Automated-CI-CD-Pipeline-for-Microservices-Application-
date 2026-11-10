import { useState, useEffect, useRef, useCallback } from 'react';
import { createBuildEventSource } from '../utils/buildEventStream.js';

/**
 * React hook to manage live SSE updates for a specific build.
 * Connects to GET /api/builds/{buildId}/events using fetch + ReadableStream.
 *
 * @param {number|string} buildId
 * @param {Object} callbacks
 * @param {Function} [callbacks.onEvent] - Handles generic domain events
 * @param {Function} [callbacks.onStatusChange] - Handles BUILD_STATUS_CHANGED, BUILD_COMPLETED, BUILD_FAILED, BUILD_UNCERTAIN
 * @param {Function} [callbacks.onStageUpdate] - Handles STAGE_STARTED, STAGE_COMPLETED, STAGE_FAILED, STAGE_SKIPPED
 * @param {Function} [callbacks.onLogAvailable] - Handles LOG_CHUNK_AVAILABLE
 * @param {Function} [callbacks.onReconcile] - Called on reconnect or disconnect to reconcile with REST
 * @param {boolean} [enabled=true]
 */
export function useBuildEventStream(buildId, callbacks = {}, enabled = true) {
  const [isConnected, setIsConnected] = useState(false);
  const [lastHeartbeat, setLastHeartbeat] = useState(null);
  const [streamError, setStreamError] = useState(null);

  const callbacksRef = useRef(callbacks);
  callbacksRef.current = callbacks;

  const handleEvent = useCallback((eventObj) => {
    const { onEvent, onStatusChange, onStageUpdate, onLogAvailable } = callbacksRef.current;

    if (onEvent) onEvent(eventObj);

    const eventType = eventObj.event || eventObj.data?.eventType;
    const payload = eventObj.data?.data || eventObj.data || {};

    switch (eventType) {
      case 'BUILD_STATUS_CHANGED':
      case 'BUILD_COMPLETED':
      case 'BUILD_FAILED':
      case 'BUILD_UNCERTAIN':
        if (onStatusChange) onStatusChange(payload, eventType);
        break;

      case 'STAGE_STARTED':
      case 'STAGE_COMPLETED':
      case 'STAGE_FAILED':
      case 'STAGE_SKIPPED':
        if (onStageUpdate) onStageUpdate(payload, eventType);
        break;

      case 'LOG_CHUNK_AVAILABLE':
        if (onLogAvailable) onLogAvailable(payload);
        break;

      default:
        break;
    }
  }, []);

  const handleHeartbeat = useCallback((hbObj) => {
    setLastHeartbeat(hbObj.data?.timestamp || new Date().toISOString());
  }, []);

  const handleError = useCallback((err) => {
    setStreamError(err.message || 'SSE connection error');
    setIsConnected(false);
  }, []);

  const handleOpen = useCallback(() => {
    setIsConnected(true);
    setStreamError(null);
  }, []);

  const handleReconcile = useCallback(() => {
    const { onReconcile } = callbacksRef.current;
    if (onReconcile) {
      onReconcile();
    }
  }, []);

  useEffect(() => {
    if (!buildId || !enabled) {
      setIsConnected(false);
      return;
    }

    const source = createBuildEventSource(buildId, {
      onEvent: handleEvent,
      onHeartbeat: handleHeartbeat,
      onError: handleError,
      onOpen: handleOpen,
      onReconcile: handleReconcile,
    });

    return () => {
      source.close();
      setIsConnected(false);
    };
  }, [buildId, enabled, handleEvent, handleHeartbeat, handleError, handleOpen, handleReconcile]);

  return {
    isConnected,
    lastHeartbeat,
    streamError,
  };
}

