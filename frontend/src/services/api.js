import axios from 'axios';
import { tokenStorage } from '../utils/tokenStorage.js';

const baseURL = (typeof import.meta !== 'undefined' && import.meta.env?.VITE_API_BASE_URL) || '/api';

const api = axios.create({
  baseURL,
  headers: {
    'Content-Type': 'application/json',
  },
});

let onUnauthorizedHandler = null;

/**
 * Registers a callback invoked when an API request receives a 401 Unauthorized response.
 * @param {Function} handler
 */
export function setOnUnauthorized(handler) {
  onUnauthorizedHandler = handler;
}

/**
 * Determines whether a requested URL is a same-origin or relative endpoint that should
 * receive the Authorization header.
 * @param {string} url
 * @returns {boolean}
 */
export function isSameOriginOrRelative(url) {
  if (!url) {
    return true;
  }
  // Relative paths (e.g. '/api/auth/me', 'builds/1', './status')
  if (!url.startsWith('http://') && !url.startsWith('https://') && !url.startsWith('//')) {
    return true;
  }

  // Check matching baseURL if configured with absolute origin
  if (baseURL && (baseURL.startsWith('http://') || baseURL.startsWith('https://'))) {
    if (url.startsWith(baseURL)) {
      return true;
    }
  }

  // In browser environments, verify matching origin
  if (typeof window !== 'undefined' && window.location && window.location.origin) {
    try {
      const parsed = new URL(url, window.location.origin);
      return parsed.origin === window.location.origin;
    } catch {
      return false;
    }
  }

  return false;
}

// Request Interceptor: Attach Bearer Token to safe/local requests
api.interceptors.request.use(
  (config) => {
    const token = tokenStorage.getToken();
    if (token && isSameOriginOrRelative(config.url)) {
      config.headers = config.headers || {};
      config.headers.Authorization = `Bearer ${token}`;
    }
    return config;
  },
  (error) => Promise.reject(error)
);

// Response Interceptor: Centralized 401 Handling
api.interceptors.response.use(
  (response) => response,
  (error) => {
    // Only process when a response object is returned with HTTP 401
    if (error.response && error.response.status === 401) {
      const requestUrl = error.config?.url || '';
      const msg = String(error.response?.data?.message || error.response?.data?.error || '').toLowerCase();
      // Do not treat failed login/registration attempts or upstream GitHub/OAuth/Jenkins 401s as invalid platform JWT sessions
      const isAuthAttempt = requestUrl.includes('/auth/login') || requestUrl.includes('/auth/register');
      const isExternalIntegration401 = requestUrl.includes('/github/')
        || msg.includes('github')
        || msg.includes('oauth')
        || msg.includes('jenkins');

      if (!isAuthAttempt && !isExternalIntegration401) {
        tokenStorage.clearToken();
        if (typeof onUnauthorizedHandler === 'function') {
          try {
            onUnauthorizedHandler();
          } catch {
            // Suppress callback exceptions to preserve promise rejection
          }
        }
      }
    }
    return Promise.reject(error);
  }
);

export default api;
