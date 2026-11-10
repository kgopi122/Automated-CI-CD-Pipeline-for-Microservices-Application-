import { useContext } from 'react';
import { AuthContext } from '../context/AuthContextInstance.js';

/**
 * Custom hook to access the current authentication state and actions.
 * @throws {Error} if invoked outside of an AuthProvider.
 */
export function useAuth() {
  const context = useContext(AuthContext);
  if (!context) {
    throw new Error('useAuth must be used within an AuthProvider');
  }
  return context;
}

export default useAuth;
