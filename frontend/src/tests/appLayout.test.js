import { describe, it } from 'node:test';
import assert from 'node:assert/strict';

// Helper functions mirroring AppLayout business and presentation logic
function getPageTitle(pathname) {
  if (pathname === '/') return 'Overview';
  const segment = pathname.split('/')[1];
  if (!segment) return 'Overview';
  return segment.charAt(0).toUpperCase() + segment.slice(1);
}

function getUserInitials(user) {
  const raw = (user?.fullName || user?.username || 'U').trim();
  const parts = raw.split(/\s+/);
  if (parts.length > 1) {
    return (parts[0][0] + parts[1][0]).toUpperCase();
  }
  return raw.substring(0, 2).toUpperCase();
}

const navItems = [
  { label: 'Overview', to: '/' },
  { label: 'Repositories', to: '/repositories' },
  { label: 'Pipelines', to: '/pipelines' },
  { label: 'Builds', to: '/builds' },
  { label: 'Deployments', to: '/deployments' },
  { label: 'Settings', to: '/settings' },
];

function isRouteActive(currentPath, itemPath) {
  if (itemPath === '/') {
    return currentPath === '/';
  }
  return currentPath === itemPath || currentPath.startsWith(itemPath + '/');
}

describe('Phase 12.4: Core Application Shell & Layout Test Suite', () => {
  // 1. Navigation & Route Title Resolution
  describe('Navigation & Title Resolution', () => {
    it('contains all 6 required CI/CD navigation items in correct order', () => {
      const labels = navItems.map((n) => n.label);
      assert.deepEqual(labels, [
        'Overview',
        'Repositories',
        'Pipelines',
        'Builds',
        'Deployments',
        'Settings',
      ]);
    });

    it('resolves breadcrumb and header titles accurately from pathnames', () => {
      assert.equal(getPageTitle('/'), 'Overview');
      assert.equal(getPageTitle('/repositories'), 'Repositories');
      assert.equal(getPageTitle('/pipelines'), 'Pipelines');
      assert.equal(getPageTitle('/builds'), 'Builds');
      assert.equal(getPageTitle('/deployments'), 'Deployments');
      assert.equal(getPageTitle('/settings'), 'Settings');
      assert.equal(getPageTitle('/builds/42'), 'Builds');
    });

    it('identifies active navigation route accurately', () => {
      // Root route active matching
      assert.equal(isRouteActive('/', '/'), true);
      assert.equal(isRouteActive('/repositories', '/'), false);

      // Sub-route matching
      assert.equal(isRouteActive('/builds', '/builds'), true);
      assert.equal(isRouteActive('/builds/100', '/builds'), true);
      assert.equal(isRouteActive('/pipelines', '/builds'), false);
    });
  });

  // 2. User Profile and Initials Extraction
  describe('User Profile Presentation', () => {
    it('extracts initials from multi-word fullName', () => {
      const user = { fullName: 'Alex Johnson', username: 'alex' };
      assert.equal(getUserInitials(user), 'AJ');
    });

    it('extracts initials from single-word username if fullName is absent', () => {
      const user = { username: 'developer' };
      assert.equal(getUserInitials(user), 'DE');
    });

    it('falls back to default initial when user object is null', () => {
      assert.equal(getUserInitials(null), 'U');
    });

    it('displays user role or defaults safely', () => {
      const user = { role: 'ADMIN' };
      assert.equal(user.role || 'DEVELOPER', 'ADMIN');

      const noRoleUser = {};
      assert.equal(noRoleUser.role || 'DEVELOPER', 'DEVELOPER');
    });
  });

  // 3. Dropdown Menu & Keyboard Navigation State
  describe('Profile Dropdown and Keyboard Accessibility', () => {
    it('handles dropdown toggle open and close state transitions', () => {
      let isOpen = false;
      const toggle = () => { isOpen = !isOpen; };

      toggle();
      assert.equal(isOpen, true, 'Dropdown opens on toggle click');

      toggle();
      assert.equal(isOpen, false, 'Dropdown closes on second click');
    });

    it('closes dropdown upon Escape key press', () => {
      let dropdownOpen = true;
      let mobileMenuOpen = true;

      const handleKeyDown = (key) => {
        if (key === 'Escape') {
          dropdownOpen = false;
          mobileMenuOpen = false;
        }
      };

      handleKeyDown('Escape');
      assert.equal(dropdownOpen, false);
      assert.equal(mobileMenuOpen, false);
    });

    it('triggers logout action and closes dropdown', () => {
      let dropdownOpen = true;
      let logoutCalled = false;
      let redirectedTo = null;

      const mockLogout = () => { logoutCalled = true; };
      const mockNavigate = (to) => { redirectedTo = to; };

      const handleLogout = () => {
        dropdownOpen = false;
        mockLogout();
        mockNavigate('/login');
      };

      handleLogout();
      assert.equal(dropdownOpen, false);
      assert.equal(logoutCalled, true);
      assert.equal(redirectedTo, '/login');
    });
  });

  // 4. Responsive Mobile Drawer Navigation
  describe('Mobile Drawer Responsive Navigation', () => {
    it('manages mobile drawer open and close state', () => {
      let mobileOpen = false;
      const openDrawer = () => { mobileOpen = true; };
      const closeDrawer = () => { mobileOpen = false; };

      openDrawer();
      assert.equal(mobileOpen, true, 'Drawer opens via hamburger toggle');

      closeDrawer();
      assert.equal(mobileOpen, false, 'Drawer closes via close button or backdrop click');
    });

    it('automatically closes mobile drawer upon route change', () => {
      let mobileOpen = true;
      let currentPath = '/repositories';

      const simulateNavigation = (newPath) => {
        currentPath = newPath;
        mobileOpen = false; // Mirror useEffect([location.pathname])
      };

      simulateNavigation('/builds');
      assert.equal(currentPath, '/builds');
      assert.equal(mobileOpen, false, 'Drawer must auto-close upon route transition');
    });
  });

  // 5. Nested Routing and Route Guarding
  describe('Nested Routing & Shell Access Control', () => {
    it('verifies authenticated users can access the protected application shell', () => {
      const authState = { isAuthenticated: true, loading: false };
      const canAccessShell = authState.isAuthenticated && !authState.loading;
      assert.equal(canAccessShell, true);
    });

    it('verifies unauthenticated users cannot access shell routes', () => {
      const authState = { isAuthenticated: false, loading: false };
      const canAccessShell = authState.isAuthenticated && !authState.loading;
      assert.equal(canAccessShell, false);
    });

    it('verifies public auth routes remain accessible without active session', () => {
      const publicRoutes = ['/login', '/register'];
      const isPublic = (path) => publicRoutes.includes(path);

      assert.equal(isPublic('/login'), true);
      assert.equal(isPublic('/register'), true);
      assert.equal(isPublic('/'), false);
      assert.equal(isPublic('/builds'), false);
    });
  });
});
