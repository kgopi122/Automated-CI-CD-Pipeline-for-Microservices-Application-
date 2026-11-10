/**
 * Centralized Token Storage Utility
 *
 * Security & XSS Implications:
 * - Tokens stored in browser localStorage are accessible to any script executing in the
 *   same origin (XSS vulnerability surface).
 * - Mitigations enforced by this architecture:
 *   1. Zero HTML string injection: All components use standard React JSX which automatically
 *      escapes user inputs, avoiding innerHTML vulnerabilities.
 *   2. Token redaction: Tokens are NEVER logged, rendered in error messages, or printed to the console.
 *   3. Strict same-origin / proxy boundary: The HTTP client only attaches tokens to configured
 *      relative/same-origin endpoints.
 *   4. Fast revocation: Expired or invalid tokens are immediately purged on 401.
 */

const TOKEN_KEY = 'token';

export const tokenStorage = {
  /**
   * Reads the persisted JWT token from localStorage.
   * @returns {string|null} The token string or null if not found or running in SSR.
   */
  getToken: () => {
    try {
      if (typeof window === 'undefined' || !window.localStorage) {
        return null;
      }
      return localStorage.getItem(TOKEN_KEY) || null;
    } catch {
      return null;
    }
  },

  /**
   * Persists the JWT token in localStorage.
   * @param {string} token
   */
  setToken: (token) => {
    try {
      if (typeof window === 'undefined' || !window.localStorage) {
        return;
      }
      if (token && typeof token === 'string' && token.trim()) {
        localStorage.setItem(TOKEN_KEY, token.trim());
      } else {
        localStorage.removeItem(TOKEN_KEY);
      }
    } catch {
      // Storage unavailable or disabled
    }
  },

  /**
   * Removes the JWT token from localStorage.
   */
  clearToken: () => {
    try {
      if (typeof window !== 'undefined' && window.localStorage) {
        localStorage.removeItem(TOKEN_KEY);
      }
    } catch {
      // Storage unavailable or disabled
    }
  },
};

export default tokenStorage;

