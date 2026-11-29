import { useEffect, useRef, useState } from 'react';
import { tokenStorage } from '../utils/tokenStorage.js';

export function useDeploymentEventStream(deploymentId, { onStatus, onLog } = {}, enabled = true) {
  const [connected, setConnected] = useState(false);
  const callbacksRef = useRef({ onStatus, onLog });
  callbacksRef.current = { onStatus, onLog };

  useEffect(() => {
    if (!deploymentId || !enabled) {
      setConnected(false);
      return;
    }

    const controller = new AbortController();
    const token = tokenStorage.getToken();

    (async () => {
      try {
        const response = await fetch(`/api/deployments/${deploymentId}/stream`, {
          method: 'GET',
          headers: {
            Accept: 'text/event-stream',
            ...(token ? { Authorization: `Bearer ${token}` } : {}),
          },
          signal: controller.signal,
        });

        if (!response.ok || !response.body) {
          setConnected(false);
          return;
        }

        setConnected(true);
        const reader = response.body.getReader();
        const decoder = new TextDecoder();
        let buffer = '';

        while (true) {
          const { done, value } = await reader.read();
          if (done) break;

          buffer += decoder.decode(value, { stream: true });
          const frames = buffer.split('\n\n');
          buffer = frames.pop() || '';

          for (const frame of frames) {
            if (!frame.trim()) continue;
            let eventName = 'message';
            const dataLines = [];
            for (const line of frame.split('\n')) {
              if (line.startsWith('event:')) {
                eventName = line.slice(6).trim();
              } else if (line.startsWith('data:')) {
                dataLines.push(line.slice(5).trim());
              }
            }
            if (dataLines.length === 0) continue;
            try {
              const parsed = JSON.parse(dataLines.join('\n'));
              if (eventName === 'deployment-status' && callbacksRef.current.onStatus) {
                callbacksRef.current.onStatus(parsed);
              } else if (eventName === 'deployment-log' && callbacksRef.current.onLog) {
                callbacksRef.current.onLog(parsed);
              }
            } catch {
              // ignore malformed SSE chunk
            }
          }
        }
      } catch (err) {
        if (err.name !== 'AbortError') {
          setConnected(false);
        }
      } finally {
        setConnected(false);
      }
    })();

    return () => {
      controller.abort();
      setConnected(false);
    };
  }, [deploymentId, enabled]);

  return { connected };
}

export default useDeploymentEventStream;
