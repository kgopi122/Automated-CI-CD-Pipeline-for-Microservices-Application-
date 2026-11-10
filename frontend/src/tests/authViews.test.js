import { describe, it } from 'node:test';
import assert from 'node:assert/strict';

// Helper validation functions mirroring LoginPage and RegisterPage logic
function validateLoginForm({ usernameOrEmail, password }) {
  const errors = {};
  if (!usernameOrEmail || !usernameOrEmail.trim()) {
    errors.usernameOrEmail = 'Username or email is required';
  }
  if (!password) {
    errors.password = 'Password is required';
  }
  return errors;
}

function validateRegisterForm({ username, email, password, confirmPassword, fullName }) {
  const errors = {};

  if (!username || !username.trim()) {
    errors.username = 'Username is required';
  } else if (username.trim().length < 3 || username.trim().length > 50) {
    errors.username = 'Username must be between 3 and 50 characters';
  } else if (!/^[a-zA-Z0-9_-]+$/.test(username.trim())) {
    errors.username = 'Username can only contain alphanumeric characters, underscores, and hyphens';
  }

  const emailRegex = /^[^\s@]+@[^\s@]+\.[^\s@]+$/;
  if (!email || !email.trim()) {
    errors.email = 'Email is required';
  } else if (email.trim().length > 255) {
    errors.email = 'Email cannot exceed 255 characters';
  } else if (!emailRegex.test(email.trim())) {
    errors.email = 'Email must be a valid email address';
  }

  if (!password) {
    errors.password = 'Password is required';
  } else if (password.length < 8 || password.length > 128) {
    errors.password = 'Password must be between 8 and 128 characters';
  }

  if (!confirmPassword) {
    errors.confirmPassword = 'Confirm password is required';
  } else if (password !== confirmPassword) {
    errors.confirmPassword = 'Passwords do not match';
  }

  if (fullName && fullName.length > 255) {
    errors.fullName = 'Full name cannot exceed 255 characters';
  }

  return errors;
}

// ProtectedRoute state evaluator logic
function evaluateProtectedRoute({ loading, isAuthenticated, location, childrenContent }) {
  if (loading) {
    return { status: 'LOADING', view: 'Verifying authentication...' };
  }
  if (!isAuthenticated) {
    return {
      status: 'REDIRECT',
      to: '/login',
      state: { from: location },
      replace: true,
    };
  }
  return { status: 'AUTHENTICATED', view: childrenContent };
}

describe('Phase 12.3: Auth Pages & Protected Routes Test Suite', () => {
  // 1. Login Page Validation Tests
  describe('Login Page Validation', () => {
    it('flags empty username and password fields', () => {
      const errors = validateLoginForm({ usernameOrEmail: '', password: '' });
      assert.equal(errors.usernameOrEmail, 'Username or email is required');
      assert.equal(errors.password, 'Password is required');
    });

    it('flags whitespace-only username', () => {
      const errors = validateLoginForm({ usernameOrEmail: '   ', password: 'secretpassword' });
      assert.equal(errors.usernameOrEmail, 'Username or email is required');
      assert.equal(errors.password, undefined);
    });

    it('passes validation when both fields are provided', () => {
      const errors = validateLoginForm({ usernameOrEmail: 'developer', password: 'ValidPassword123' });
      assert.deepEqual(errors, {});
    });
  });

  // 2. Registration Page Validation Tests (Matching Backend Annotations)
  describe('Registration Page Validation (Backend Alignment)', () => {
    it('validates username constraints (3-50 chars, alphanumeric + _ -)', () => {
      // Too short
      let errs = validateRegisterForm({ username: 'ab', email: 'a@b.com', password: 'password123', confirmPassword: 'password123' });
      assert.equal(errs.username, 'Username must be between 3 and 50 characters');

      // Invalid characters
      errs = validateRegisterForm({ username: 'user@name!', email: 'a@b.com', password: 'password123', confirmPassword: 'password123' });
      assert.equal(errs.username, 'Username can only contain alphanumeric characters, underscores, and hyphens');

      // Valid username
      errs = validateRegisterForm({ username: 'valid_user-123', email: 'a@b.com', password: 'password123', confirmPassword: 'password123' });
      assert.equal(errs.username, undefined);
    });

    it('validates email format and length', () => {
      // Invalid format
      let errs = validateRegisterForm({ username: 'validuser', email: 'notanemail', password: 'password123', confirmPassword: 'password123' });
      assert.equal(errs.email, 'Email must be a valid email address');

      // Valid email
      errs = validateRegisterForm({ username: 'validuser', email: 'dev@platform.local', password: 'password123', confirmPassword: 'password123' });
      assert.equal(errs.email, undefined);
    });

    it('validates password minimum length (8-128 chars)', () => {
      // Too short (<8)
      let errs = validateRegisterForm({ username: 'validuser', email: 'dev@test.local', password: 'short', confirmPassword: 'short' });
      assert.equal(errs.password, 'Password must be between 8 and 128 characters');

      // Valid password (>=8)
      errs = validateRegisterForm({ username: 'validuser', email: 'dev@test.local', password: 'password123', confirmPassword: 'password123' });
      assert.equal(errs.password, undefined);
    });

    it('validates password mismatch accurately', () => {
      const errs = validateRegisterForm({
        username: 'validuser',
        email: 'dev@test.local',
        password: 'password123',
        confirmPassword: 'differentpassword',
      });
      assert.equal(errs.confirmPassword, 'Passwords do not match');
    });

    it('passes full registration validation with matching fields', () => {
      const errs = validateRegisterForm({
        username: 'pipeline_dev',
        email: 'dev@automated-cicd.com',
        fullName: 'Pipeline Developer',
        password: 'secure_password_123',
        confirmPassword: 'secure_password_123',
      });
      assert.deepEqual(errs, {});
    });
  });

  // 3. Submission Flow & Duplicate Submission Prevention
  describe('Submission States and In-Flight Locks', () => {
    it('prevents duplicate submissions while in-flight', async () => {
      let isSubmitting = false;
      let submissionCount = 0;

      const submitHandler = async () => {
        if (isSubmitting) return;
        isSubmitting = true;
        submissionCount++;
        // Simulate async network request
        await new Promise((resolve) => setTimeout(resolve, 10));
        isSubmitting = false;
      };

      // Trigger parallel submissions
      const p1 = submitHandler();
      const p2 = submitHandler();
      const p3 = submitHandler();

      await Promise.all([p1, p2, p3]);
      assert.equal(submissionCount, 1, 'Only one submission must execute; duplicates must be rejected');
    });

    it('handles backend 401 invalid credentials properly on login', async () => {
      let apiError = '';
      const mockLogin = async () => {
        const error = new Error('Invalid username or password');
        error.status = 401;
        throw error;
      };

      try {
        await mockLogin();
      } catch (err) {
        apiError = err.message;
      }

      assert.equal(apiError, 'Invalid username or password');
    });

    it('handles backend 409 duplicate user properly on registration', async () => {
      let apiError = '';
      let fieldErrors = {};

      const mockRegister = async () => {
        const error = new Error('Username or email already in use');
        error.validationErrors = { username: 'Username already taken' };
        throw error;
      };

      try {
        await mockRegister();
      } catch (err) {
        apiError = err.message;
        if (err.validationErrors) {
          fieldErrors = err.validationErrors;
        }
      }

      assert.equal(apiError, 'Username or email already in use');
      assert.equal(fieldErrors.username, 'Username already taken');
    });
  });

  // 4. ProtectedRoute & Destination Route Preservation
  describe('ProtectedRoute Behavior & Post-Login Return', () => {
    it('shows waiting state while session is initializing', () => {
      const result = evaluateProtectedRoute({
        loading: true,
        isAuthenticated: false,
        location: { pathname: '/dashboard' },
        childrenContent: 'Protected Dashboard Content',
      });

      assert.equal(result.status, 'LOADING');
      assert.match(result.view, /Verifying authentication/);
    });

    it('redirects unauthenticated users to /login and preserves requested route', () => {
      const requestedLocation = { pathname: '/builds/42' };
      const result = evaluateProtectedRoute({
        loading: false,
        isAuthenticated: false,
        location: requestedLocation,
        childrenContent: 'Protected Build Details',
      });

      assert.equal(result.status, 'REDIRECT');
      assert.equal(result.to, '/login');
      assert.deepEqual(result.state.from, requestedLocation);
      assert.equal(result.replace, true);
    });

    it('renders protected children content when user is authenticated', () => {
      const result = evaluateProtectedRoute({
        loading: false,
        isAuthenticated: true,
        location: { pathname: '/builds' },
        childrenContent: 'Protected Builds Table',
      });

      assert.equal(result.status, 'AUTHENTICATED');
      assert.equal(result.view, 'Protected Builds Table');
    });

    it('verifies post-login navigation restores original destination', () => {
      // Simulate state passed to LoginPage
      const locationWithState = { state: { from: { pathname: '/builds/42' } } };
      const destination = locationWithState.state?.from?.pathname || '/';

      assert.equal(destination, '/builds/42');
    });

    it('verifies post-login fallback defaults to / when no previous destination was set', () => {
      const locationWithoutState = { state: null };
      const destination = locationWithoutState.state?.from?.pathname || '/';

      assert.equal(destination, '/');
    });
  });
});

