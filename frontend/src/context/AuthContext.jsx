import { useState, useEffect, useRef, useCallback } from 'react';
import { AuthContext } from './AuthContextInstance.js';
import api, { setOnUnauthorized } from '../services/api.js';
import { tokenStorage } from '../utils/tokenStorage.js';

export { AuthContext };

export function AuthProvider({ children }) {
  const [user, setUser] = useState(null);
  const [token, setToken] = useState(tokenStorage.getToken());
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState(null);
  const isInitializingRef = useRef(false);

  const logout = useCallback(() => {
    tokenStorage.clearToken();
    setUser(null);
    setToken(null);
    setError(null);
  }, []);

  const refreshUser = useCallback(async () => {
    const currentToken = tokenStorage.getToken();
    if (!currentToken) {
      setUser(null);
      setToken(null);
      return null;
    }
    try {
      const response = await api.get('/auth/me');
      setUser(response.data);
      return response.data;
    } catch (err) {
      if (err.response && err.response.status === 401) {
        logout();
      }
      throw err;
    }
  }, [logout]);

  const login = useCallback(async ({ username, usernameOrEmail, password }) => {
    setError(null);
    try {
      const identifier = usernameOrEmail || username;
      const response = await api.post('/auth/login', { usernameOrEmail: identifier, password });
      const authData = response.data; // AuthResponse: { token, tokenType, user }
      tokenStorage.setToken(authData.token);
      setToken(authData.token);
      setUser(authData.user);
      return authData;
    } catch (err) {
      const message =
        err.response?.data?.message ||
        (err.response?.status === 401
          ? 'Invalid username or password'
          : 'Login failed. Please try again.');
      setError(message);
      const customErr = new Error(message);
      if (err.response?.data?.validationErrors) {
        customErr.validationErrors = err.response.data.validationErrors;
      }
      throw customErr;
    }
  }, []);

  const register = useCallback(async ({ username, email, password, fullName }) => {
    setError(null);
    try {
      const payload = { username, email, password };
      if (fullName && fullName.trim()) {
        payload.fullName = fullName.trim();
      }
      const response = await api.post('/auth/register', payload);
      const authData = response.data; // AuthResponse: { token, tokenType, user }
      tokenStorage.setToken(authData.token);
      setToken(authData.token);
      setUser(authData.user);
      return authData;
    } catch (err) {
      const message =
        err.response?.data?.message ||
        (err.response?.status === 409
          ? 'Username or email already in use'
          : 'Registration failed. Please try again.');
      setError(message);
      const customErr = new Error(message);
      if (err.response?.data?.validationErrors) {
        customErr.validationErrors = err.response.data.validationErrors;
      }
      throw customErr;
    }
  }, []);

  // Initialize session on mount
  useEffect(() => {
    // Connect api 401 handler to sync context state
    setOnUnauthorized(logout);

    if (isInitializingRef.current) {
      return;
    }
    isInitializingRef.current = true;

    const savedToken = tokenStorage.getToken();
    if (!savedToken) {
      setLoading(false);
      return;
    }

    // Validate saved token against backend
    api.get('/auth/me')
      .then((res) => {
        setUser(res.data);
        setToken(savedToken);
      })
      .catch((err) => {
        // If 401 or invalid, clear token
        if (err.response && err.response.status === 401) {
          tokenStorage.clearToken();
          setUser(null);
          setToken(null);
        }
      })
      .finally(() => {
        setLoading(false);
      });
  }, [logout]);

  const value = {
    user,
    token,
    loading,
    error,
    isAuthenticated: Boolean(user && token),
    login,
    register,
    logout,
    refreshUser,
  };

  if (loading) {
    return (
      <div style={{
        display: 'flex',
        alignItems: 'center',
        justifyContent: 'center',
        minHeight: '100vh',
        color: '#64748b',
        fontFamily: 'sans-serif',
        fontSize: '0.95rem'
      }}>
        Initializing session...
      </div>
    );
  }

  return (
    <AuthContext.Provider value={value}>
      {children}
    </AuthContext.Provider>
  );
}

export default AuthContext;
