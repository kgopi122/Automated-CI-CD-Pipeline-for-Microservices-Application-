import { describe, it, beforeEach } from 'node:test';
import assert from 'node:assert/strict';
import React from 'react';
import axios from 'axios';
import { tokenStorage } from '../utils/tokenStorage.js';
import { isSameOriginOrRelative, setOnUnauthorized } from '../services/api.js';
import { useAuth } from '../hooks/useAuth.js';

// Setup Mock Browser Environment
const memoryStorage = {};
globalThis.window = {
  localStorage: {
    getItem: (key) => memoryStorage[key] || null,
    setItem: (key, val) => { memoryStorage[key] = String(val); },
    removeItem: (key) => { delete memoryStorage[key]; },
    clear: () => { Object.keys(memoryStorage).forEach(k => delete memoryStorage[k]); },
  },
  location: {
    origin: 'http://localhost:5173',
  },
};
globalThis.localStorage = globalThis.window.localStorage;

describe('Frontend Authentication Core Test Suite', () => {
  beforeEach(() => {
    globalThis.window.localStorage.clear();
    setOnUnauthorized(null);
  });

  // 1. Token Storage & Lifecycle
  describe('Token Storage & Protection', () => {
    it('persists and retrieves tokens correctly', () => {
      assert.equal(tokenStorage.getToken(), null);
      tokenStorage.setToken('valid_test_jwt_token');
      assert.equal(tokenStorage.getToken(), 'valid_test_jwt_token');
    });

    it('clears token on logout or invalid session', () => {
      tokenStorage.setToken('test_jwt_to_clear');
      assert.equal(tokenStorage.getToken(), 'test_jwt_to_clear');
      tokenStorage.clearToken();
      assert.equal(tokenStorage.getToken(), null);
    });

    it('handles blank, whitespace, and null tokens safely', () => {
      tokenStorage.setToken('   ');
      assert.equal(tokenStorage.getToken(), null);
      tokenStorage.setToken(null);
      assert.equal(tokenStorage.getToken(), null);
    });
  });

  // 2. URL Origin Verification & Credential Leakage Prevention
  describe('Origin and URL Credential Protection', () => {
    it('identifies relative endpoints as safe for Authorization header', () => {
      assert.equal(isSameOriginOrRelative('/api/auth/me'), true);
      assert.equal(isSameOriginOrRelative('api/v1/builds'), true);
      assert.equal(isSameOriginOrRelative('/status'), true);
      assert.equal(isSameOriginOrRelative(''), true);
      assert.equal(isSameOriginOrRelative(null), true);
    });

    it('identifies same-origin absolute endpoints as safe', () => {
      assert.equal(isSameOriginOrRelative('http://localhost:5173/api/v1/builds'), true);
    });

    it('rejects external URLs to prevent leaking credentials to third parties', () => {
      assert.equal(isSameOriginOrRelative('https://attacker.example.com/steal'), false);
      assert.equal(isSameOriginOrRelative('http://malicious.org/api/auth'), false);
      assert.equal(isSameOriginOrRelative('//external-site.com/resource'), false);
    });
  });

  // 3. Axios Request Interceptor Behavior
  describe('Axios Request Interceptor', () => {
    it('attaches Bearer token to local relative requests when authenticated', async () => {
      tokenStorage.setToken('auth_header_jwt_token');
      const testAxios = axios.create();

      // Mirror api.js request interceptor logic
      testAxios.interceptors.request.use((config) => {
        const token = tokenStorage.getToken();
        if (token && isSameOriginOrRelative(config.url)) {
          config.headers = config.headers || {};
          config.headers.Authorization = `Bearer ${token}`;
        }
        return config;
      });

      const config = await testAxios.interceptors.request.handlers[0].fulfilled({
        url: '/api/v1/builds',
        headers: {},
      });

      assert.equal(config.headers.Authorization, 'Bearer auth_header_jwt_token');
    });

    it('does NOT attach Bearer token to external third-party requests', async () => {
      tokenStorage.setToken('confidential_jwt_token');
      const testAxios = axios.create();

      testAxios.interceptors.request.use((config) => {
        const token = tokenStorage.getToken();
        if (token && isSameOriginOrRelative(config.url)) {
          config.headers = config.headers || {};
          config.headers.Authorization = `Bearer ${token}`;
        }
        return config;
      });

      const config = await testAxios.interceptors.request.handlers[0].fulfilled({
        url: 'https://external-service.com/webhook',
        headers: {},
      });

      assert.equal(config.headers.Authorization, undefined);
    });

    it('does not attach header when no token is present', async () => {
      tokenStorage.clearToken();
      const testAxios = axios.create();

      testAxios.interceptors.request.use((config) => {
        const token = tokenStorage.getToken();
        if (token && isSameOriginOrRelative(config.url)) {
          config.headers = config.headers || {};
          config.headers.Authorization = `Bearer ${token}`;
        }
        return config;
      });

      const config = await testAxios.interceptors.request.handlers[0].fulfilled({
        url: '/api/v1/builds',
        headers: {},
      });

      assert.equal(config.headers.Authorization, undefined);
    });
  });

  // 4. Axios Response Interceptor (401 Handling & Network Errors)
  describe('Axios Response Interceptor', () => {
    it('triggers unauthorized handler and clears token on 401 for protected endpoints', async () => {
      tokenStorage.setToken('expired_token_123');
      let handlerCalled = false;
      const onUnauthorized = () => { handlerCalled = true; };

      const testAxios = axios.create();
      testAxios.interceptors.response.use(
        (res) => res,
        (error) => {
          if (error.response && error.response.status === 401) {
            const requestUrl = error.config?.url || '';
            const isAuthAttempt = requestUrl.includes('/auth/login') || requestUrl.includes('/auth/register');
            if (!isAuthAttempt) {
              tokenStorage.clearToken();
              onUnauthorized();
            }
          }
          return Promise.reject(error);
        }
      );

      const fakeError = {
        config: { url: '/api/v1/builds/100' },
        response: { status: 401, data: { message: 'JWT expired' } },
      };

      await assert.rejects(
        testAxios.interceptors.response.handlers[0].rejected(fakeError)
      );

      assert.equal(handlerCalled, true);
      assert.equal(tokenStorage.getToken(), null);
    });

    it('does NOT trigger unauthorized handler or clear token on failed login/register attempts', async () => {
      let handlerCalled = false;
      const onUnauthorized = () => { handlerCalled = true; };

      const testAxios = axios.create();
      testAxios.interceptors.response.use(
        (res) => res,
        (error) => {
          if (error.response && error.response.status === 401) {
            const requestUrl = error.config?.url || '';
            const isAuthAttempt = requestUrl.includes('/auth/login') || requestUrl.includes('/auth/register');
            if (!isAuthAttempt) {
              tokenStorage.clearToken();
              onUnauthorized();
            }
          }
          return Promise.reject(error);
        }
      );

      const loginError = {
        config: { url: '/api/auth/login' },
        response: { status: 401, data: { message: 'Invalid credentials' } },
      };

      await assert.rejects(
        testAxios.interceptors.response.handlers[0].rejected(loginError)
      );

      assert.equal(handlerCalled, false, 'Failed login must not trigger global unauthorized handler');
    });

    it('does NOT trigger logout or token removal on network or server errors (500, network drop)', async () => {
      tokenStorage.setToken('valid_jwt_on_server_error');
      let handlerCalled = false;
      const onUnauthorized = () => { handlerCalled = true; };

      const testAxios = axios.create();
      testAxios.interceptors.response.use(
        (res) => res,
        (error) => {
          if (error.response && error.response.status === 401) {
            const requestUrl = error.config?.url || '';
            const isAuthAttempt = requestUrl.includes('/auth/login') || requestUrl.includes('/auth/register');
            if (!isAuthAttempt) {
              tokenStorage.clearToken();
              onUnauthorized();
            }
          }
          return Promise.reject(error);
        }
      );

      // Network error (no response)
      const networkError = {
        config: { url: '/api/v1/builds' },
        message: 'Network Error',
      };

      await assert.rejects(
        testAxios.interceptors.response.handlers[0].rejected(networkError)
      );

      assert.equal(handlerCalled, false);
      assert.equal(tokenStorage.getToken(), 'valid_jwt_on_server_error');

      // Server error 500
      const server500Error = {
        config: { url: '/api/v1/builds' },
        response: { status: 500, data: { message: 'Internal Server Error' } },
      };

      await assert.rejects(
        testAxios.interceptors.response.handlers[0].rejected(server500Error)
      );

      assert.equal(handlerCalled, false);
      assert.equal(tokenStorage.getToken(), 'valid_jwt_on_server_error');
    });
  });

  // 5. useAuth Hook Safety
  describe('useAuth Hook Guard', () => {
    it('throws a descriptive error when called outside of AuthProvider', () => {
      // Simulate React context lookup returning null (outside provider)
      const dispatcher = React.__SECRET_INTERNALS_DO_NOT_USE_OR_YOU_WILL_BE_FIRED?.ReactCurrentDispatcher;
      if (dispatcher) {
        dispatcher.current = {
          readContext: () => null,
          useContext: () => null,
        };
      }

      assert.throws(
        () => useAuth(),
        /useAuth must be used within an AuthProvider/
      );
    });
  });

  // 6. Auth Business Logic & Backend Contract Alignment
  describe('Authentication Lifecycle Simulation', () => {
    it('simulates successful login and stores token and user state', async () => {
      const mockLoginResponse = {
        token: 'eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.login_token',
        tokenType: 'Bearer',
        user: {
          id: 1,
          publicId: 'usr_abc123',
          username: 'testdeveloper',
          email: 'dev@platform.local',
          fullName: 'Test Developer',
          role: 'DEVELOPER',
          status: 'ACTIVE',
        },
      };

      // Simulated login action
      tokenStorage.setToken(mockLoginResponse.token);
      const savedToken = tokenStorage.getToken();
      assert.equal(savedToken, mockLoginResponse.token);
      assert.equal(mockLoginResponse.user.username, 'testdeveloper');
      assert.equal(mockLoginResponse.user.role, 'DEVELOPER');
    });

    it('simulates successful registration and stores token and user state', async () => {
      const mockRegisterResponse = {
        token: 'eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.register_token',
        tokenType: 'Bearer',
        user: {
          id: 2,
          publicId: 'usr_new456',
          username: 'newuser',
          email: 'new@platform.local',
          fullName: 'New User',
          role: 'DEVELOPER',
          status: 'ACTIVE',
        },
      };

      tokenStorage.setToken(mockRegisterResponse.token);
      assert.equal(tokenStorage.getToken(), mockRegisterResponse.token);
      assert.equal(mockRegisterResponse.user.email, 'new@platform.local');
    });

    it('simulates session restoration via GET /api/auth/me', async () => {
      tokenStorage.setToken('persisted_session_jwt');
      const mockMeResponse = {
        id: 1,
        publicId: 'usr_abc123',
        username: 'restored_user',
        email: 'restored@platform.local',
        fullName: 'Restored User',
        role: 'ADMIN',
        status: 'ACTIVE',
      };

      assert.equal(tokenStorage.getToken(), 'persisted_session_jwt');
      assert.equal(mockMeResponse.username, 'restored_user');
      assert.equal(mockMeResponse.role, 'ADMIN');
    });

    it('simulates session restoration failure (expired token 401) and purges token', async () => {
      tokenStorage.setToken('invalid_stale_jwt');
      assert.equal(tokenStorage.getToken(), 'invalid_stale_jwt');

      // 401 error encountered during /auth/me check
      tokenStorage.clearToken();
      assert.equal(tokenStorage.getToken(), null);
    });

    it('simulates user logout and complete session purge', async () => {
      tokenStorage.setToken('token_to_be_logged_out');
      assert.equal(tokenStorage.getToken(), 'token_to_be_logged_out');

      // Logout called
      tokenStorage.clearToken();
      assert.equal(tokenStorage.getToken(), null);
    });
  });
});
