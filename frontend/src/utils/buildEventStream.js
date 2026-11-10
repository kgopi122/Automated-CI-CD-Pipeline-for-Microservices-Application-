import { tokenStorage } from './tokenStorage.js';

/**
 * Resolves the absolute or relative SSE events URL for a given build ID.
 * Synchronizes with the application API base URL.
 * @param {number|string} buildId
 * @returns {string}
 */
export function getBuildEventsUrl(buildId) {
  const baseURL = (typeof import.meta !== 'undefined' && import.meta.env?.VITE_API_BASE_URL) || '/api';
  const cleanBase = baseURL.endsWith('/') ? baseURL.slice(0, -1) : baseURL;
  return `${cleanBase}/builds/${buildId}/events`;
}

/**
 * Parses raw SSE text chunk buffer into individual event objects.
 * Handles split chunks, heartbeats, and field mappings (id, event, data).
 *
 * @param {string} buffer
 * @returns {{ events: Array<{ id?: string, event?: string, data?: any }>, remaining: string }}
 */
export function parseSseStreamBuffer(buffer) {
  const events = [];
  // Normalize Windows CRLF to LF
  const normalized = buffer.replace(/\r\n/g, '\n');
  const parts = normalized.split('\n\n');

  // The last part may be an incomplete message
  const remaining = parts.pop() || '';

  for (const block of parts) {
    if (!block.trim()) continue;

    let id = undefined;
    let event = 'message';
    const dataLines = [];

    const lines = block.split('\n');
    for (const line of lines) {
      if (line.startsWith(':')) {
        // SSE comment or keep-alive heartbeat line
        continue;
      }
      if (line.startsWith('id:')) {
        id = line.substring(3).trim();
      } else if (line.startsWith('event:')) {
        event = line.substring(6).trim();
      } else if (line.startsWith('data:')) {
        dataLines.push(line.substring(5).trim());
      }
    }

    if (dataLines.length > 0 || id !== undefined || event !== 'message') {
      const rawData = dataLines.join('\n');
      let parsedData = rawData;
      if (rawData) {
        try {
          parsedData = JSON.parse(rawData);
        } catch {
          parsedData = rawData;
        }
      }

      events.push({ id, event, data: parsedData });
    }
  }

  return { events, remaining };
}

/**
 * Creates an authenticated, resilient SSE connection using fetch and ReadableStream.
 * Supports auto-reconnection with exponential backoff, Last-Event-ID tracking,
 * and event deduplication.
 *
 * @param {number|string} buildId
 * @param {Object} options
 * @param {Function} [options.onEvent] - Called for every non-heartbeat event
 * @param {Function} [options.onHeartbeat] - Called on heartbeat reception
 * @param {Function} [options.onError] - Called on connection/fetch error
 * @param {Function} [options.onOpen] - Called when stream connection opens
 * @param {Function} [options.onReconcile] - Called when reconnecting to trigger REST reconciliation
 * @param {number} [options.maxRetries=10]
 * @returns {{ close: Function }} Connection controller
 */
export function createBuildEventSource(buildId, options = {}) {
  const {
    onEvent,
    onHeartbeat,
    onError,
    onOpen,
    onReconcile,
    maxRetries = 10,
  } = options;

  let isClosed = false;
  let abortController = null;
  let activeReader = null;
  let retryCount = 0;
  let reconnectTimer = null;
  let lastEventId = null;
  const seenEventIds = new Set();

  async function connect() {
    if (isClosed) return;

    abortController = new AbortController();
    const token = tokenStorage.getToken();
    const url = getBuildEventsUrl(buildId);

    const headers = {
      Accept: 'text/event-stream',
    };
    if (token) {
      headers.Authorization = `Bearer ${token}`;
    }
    if (lastEventId) {
      headers['Last-Event-ID'] = lastEventId;
    }

    try {
      const response = await fetch(url, {
        method: 'GET',
        headers,
        signal: abortController.signal,
      });

      if (!response.ok) {
        throw new Error(`SSE connection failed with HTTP status ${response.status}`);
      }

      if (!response.body) {
        throw new Error('ReadableStream not supported by response body');
      }

      retryCount = 0; // Reset retry counter on successful connection
      if (onOpen) onOpen();

      const reader = response.body.getReader();
      activeReader = reader;
      const decoder = new TextDecoder();
      let streamBuffer = '';

      while (!isClosed) {
        const { value, done } = await reader.read();
        if (done) break;

        streamBuffer += decoder.decode(value, { stream: true });
        const { events, remaining } = parseSseStreamBuffer(streamBuffer);
        streamBuffer = remaining;

        for (const evt of events) {
          // Track and persist Last-Event-ID
          if (evt.id) {
            if (seenEventIds.has(evt.id)) {
              // Deduplicate already processed event
              continue;
            }
            seenEventIds.add(evt.id);
            lastEventId = evt.id;

            // Bound seenEventIds set size
            if (seenEventIds.size > 200) {
              const oldest = Array.from(seenEventIds).slice(0, 50);
              oldest.forEach((id) => seenEventIds.delete(id));
            }
          }

          // Handle heartbeats
          if (evt.event === 'HEARTBEAT' || evt.data?.eventType === 'HEARTBEAT') {
            if (onHeartbeat) onHeartbeat(evt);
            continue;
          }

          // Dispatch domain events
          if (onEvent) {
            onEvent(evt);
          }
        }
      }
    } catch (err) {
      if (isClosed || err.name === 'AbortError') {
        return; // Expected closure
      }

      if (onError) onError(err);
      scheduleReconnect();
    } finally {
      activeReader = null;
    }
  }

  function scheduleReconnect() {
    if (isClosed) return;
    if (retryCount >= maxRetries) {
      if (onError) onError(new Error(`Max SSE reconnection attempts (${maxRetries}) reached.`));
      return;
    }

    retryCount++;
    // Exponential backoff with jitter: 1s, 2s, 4s, ... max 10s
    const baseDelay = Math.min(1000 * Math.pow(2, retryCount - 1), 10000);
    const jitter = Math.floor(Math.random() * 500);
    const delay = baseDelay + jitter;

    // Trigger REST reconciliation callback before reconnecting
    if (onReconcile) {
      try {
        onReconcile();
      } catch {
        // Suppress reconciliation callback errors
      }
    }

    reconnectTimer = setTimeout(() => {
      connect();
    }, delay);
  }

  // Initial connection
  connect();

  return {
    close() {
      isClosed = true;
      if (reconnectTimer) {
        clearTimeout(reconnectTimer);
        reconnectTimer = null;
      }
      if (activeReader) {
        try {
          activeReader.cancel();
        } catch {
          // Suppress reader cancel errors
        }
        activeReader = null;
      }
      if (abortController) {
        try {
          abortController.abort();
        } catch {
          // Suppress abort errors
        }
        abortController = null;
      }
    },
    getLastEventId() {
      return lastEventId;
    },
    getRetryCount() {
      return retryCount;
    },
  };
}

