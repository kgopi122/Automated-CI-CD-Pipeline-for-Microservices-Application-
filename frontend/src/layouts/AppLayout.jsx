import { useState, useEffect, useRef } from 'react';
import { NavLink, Outlet, useLocation, useNavigate } from 'react-router-dom';
import {
  Terminal,
  LayoutDashboard,
  GitBranch,
  PlayCircle,
  Rocket,
  Settings,
  LogOut,
  Menu,
  X,
  ChevronDown,
  User,
  Shield,
} from 'lucide-react';
import { useAuth } from '../hooks/useAuth.js';

export default function AppLayout() {
  const { user, logout } = useAuth();
  const location = useLocation();
  const navigate = useNavigate();

  const [mobileMenuOpen, setMobileMenuOpen] = useState(false);
  const [profileDropdownOpen, setProfileDropdownOpen] = useState(false);
  const dropdownRef = useRef(null);

  // Close profile dropdown on outside click
  useEffect(() => {
    function handleClickOutside(event) {
      if (dropdownRef.current && !dropdownRef.current.contains(event.target)) {
        setProfileDropdownOpen(false);
      }
    }
    document.addEventListener('mousedown', handleClickOutside);
    return () => document.removeEventListener('mousedown', handleClickOutside);
  }, []);

  // Close dropdown on Escape key
  useEffect(() => {
    function handleKeyDown(event) {
      if (event.key === 'Escape') {
        setProfileDropdownOpen(false);
        setMobileMenuOpen(false);
      }
    }
    document.addEventListener('keydown', handleKeyDown);
    return () => document.removeEventListener('keydown', handleKeyDown);
  }, []);

  // Auto-close mobile drawer on route transition
  useEffect(() => {
    setMobileMenuOpen(false);
  }, [location.pathname]);

  const handleLogout = () => {
    setProfileDropdownOpen(false);
    logout();
    navigate('/login', { replace: true });
  };

  const navItems = [
    { label: 'Overview', to: '/', icon: LayoutDashboard },
    { label: 'Repositories', to: '/repositories', icon: GitBranch },
    { label: 'Pipelines', to: '/pipelines', icon: PlayCircle },
    { label: 'Builds', to: '/builds', icon: Terminal },
    { label: 'Deployments', to: '/deployments', icon: Rocket },
    { label: 'Settings', to: '/settings', icon: Settings },
  ];

  // Resolve breadcrumb/title from path
  const getPageTitle = (pathname) => {
    if (pathname === '/') return 'Overview';
    const segment = pathname.split('/')[1];
    if (!segment) return 'Overview';
    return segment.charAt(0).toUpperCase() + segment.slice(1);
  };

  const getUserInitials = (currentUser) => {
    const raw = (currentUser?.fullName || currentUser?.username || 'U').trim();
    const parts = raw.split(/\s+/);
    if (parts.length > 1) {
      return (parts[0][0] + parts[1][0]).toUpperCase();
    }
    return raw.substring(0, 2).toUpperCase();
  };

  const userInitials = getUserInitials(user);

  return (
    <div style={{ display: 'flex', minHeight: '100vh', backgroundColor: '#f8fafc', color: '#0f172a' }}>
      {/* Mobile Drawer Backdrop */}
      {mobileMenuOpen && (
        <div
          onClick={() => setMobileMenuOpen(false)}
          aria-hidden="true"
          style={{
            position: 'fixed',
            inset: 0,
            backgroundColor: 'rgba(15, 23, 42, 0.4)',
            zIndex: 40,
            transition: 'opacity 0.2s ease',
          }}
        />
      )}

      {/* Sidebar Navigation */}
      <aside
        aria-label="Main Navigation"
        style={{
          position: 'fixed',
          top: 0,
          bottom: 0,
          left: 0,
          width: '240px',
          backgroundColor: '#ffffff',
          borderRight: '1px solid #e2e8f0',
          display: 'flex',
          flexDirection: 'column',
          zIndex: 50,
          transform: mobileMenuOpen ? 'translateX(0)' : undefined,
          transition: 'transform 0.2s ease-in-out',
        }}
        className={mobileMenuOpen ? 'sidebar-open' : 'sidebar-responsive'}
      >
        {/* Brand Header */}
        <div style={{
          height: '60px',
          display: 'flex',
          alignItems: 'center',
          justifyContent: 'space-between',
          padding: '0 1.25rem',
          borderBottom: '1px solid #f1f5f9',
        }}>
          <NavLink
            to="/"
            style={{
              display: 'flex',
              alignItems: 'center',
              gap: '0.625rem',
              textDecoration: 'none',
              color: '#0f172a',
            }}
          >
            <div style={{
              display: 'flex',
              alignItems: 'center',
              justifyContent: 'center',
              width: '32px',
              height: '32px',
              borderRadius: '8px',
              backgroundColor: '#0284c7',
              color: '#ffffff',
            }}>
              <Terminal size={18} />
            </div>
            <span style={{ fontWeight: 700, fontSize: '1rem', letterSpacing: '-0.02em' }}>
              CI/CD Platform
            </span>
          </NavLink>

          {/* Mobile Close Button */}
          <button
            type="button"
            onClick={() => setMobileMenuOpen(false)}
            aria-label="Close menu"
            className="mobile-close-btn"
            style={{
              display: 'none',
              background: 'none',
              border: 'none',
              color: '#64748b',
              cursor: 'pointer',
              padding: '0.25rem',
            }}
          >
            <X size={20} />
          </button>
        </div>

        {/* Navigation Links */}
        <nav style={{ flex: 1, padding: '1rem 0.75rem', overflowY: 'auto' }}>
          <div style={{
            fontSize: '0.6875rem',
            fontWeight: 700,
            textTransform: 'uppercase',
            letterSpacing: '0.08em',
            color: '#94a3b8',
            padding: '0 0.5rem 0.5rem 0.5rem',
          }}>
            Navigation
          </div>
          <ul style={{ listStyle: 'none', padding: 0, margin: 0, display: 'flex', flexDirection: 'column', gap: '0.25rem' }}>
            {navItems.map((item) => {
              const Icon = item.icon;
              return (
                <li key={item.to}>
                  <NavLink
                    to={item.to}
                    end={item.to === '/'}
                    style={({ isActive }) => ({
                      display: 'flex',
                      alignItems: 'center',
                      gap: '0.75rem',
                      padding: '0.625rem 0.75rem',
                      borderRadius: '6px',
                      textDecoration: 'none',
                      fontSize: '0.875rem',
                      fontWeight: isActive ? 600 : 500,
                      color: isActive ? '#0284c7' : '#475569',
                      backgroundColor: isActive ? '#f0f9ff' : 'transparent',
                      borderLeft: isActive ? '3px solid #0284c7' : '3px solid transparent',
                      transition: 'all 0.15s ease',
                    })}
                  >
                    <Icon size={18} />
                    <span>{item.label}</span>
                  </NavLink>
                </li>
              );
            })}
          </ul>
        </nav>

        {/* Sidebar Footer with Status Badge */}
        <div style={{
          padding: '0.875rem 1rem',
          borderTop: '1px solid #f1f5f9',
          backgroundColor: '#fafafa',
        }}>
          <div style={{
            display: 'flex',
            alignItems: 'center',
            gap: '0.5rem',
            fontSize: '0.75rem',
            color: '#64748b',
          }}>
            <div style={{
              width: '8px',
              height: '8px',
              borderRadius: '50%',
              backgroundColor: '#10b981',
            }} />
            <span>Platform Online (v1.0)</span>
          </div>
        </div>
      </aside>

      {/* Main Container Area */}
      <div style={{
        flex: 1,
        marginLeft: '240px',
        display: 'flex',
        flexDirection: 'column',
        minHeight: '100vh',
      }} className="main-content-responsive">
        {/* Top Navigation Bar */}
        <header style={{
          height: '60px',
          backgroundColor: '#ffffff',
          borderBottom: '1px solid #e2e8f0',
          display: 'flex',
          alignItems: 'center',
          justifyContent: 'space-between',
          padding: '0 1.5rem',
          position: 'sticky',
          top: 0,
          zIndex: 30,
        }}>
          {/* Left: Mobile Toggle & Page Title */}
          <div style={{ display: 'flex', alignItems: 'center', gap: '1rem' }}>
            <button
              type="button"
              onClick={() => setMobileMenuOpen(true)}
              aria-label="Open navigation menu"
              className="mobile-hamburger-btn"
              style={{
                display: 'none',
                background: 'none',
                border: 'none',
                color: '#334155',
                cursor: 'pointer',
                padding: '0.25rem',
              }}
            >
              <Menu size={22} />
            </button>
            <h2 style={{
              fontSize: '1.125rem',
              fontWeight: 600,
              color: '#0f172a',
              margin: 0,
            }}>
              {getPageTitle(location.pathname)}
            </h2>
          </div>

          {/* Right: Authenticated User Profile Dropdown */}
          <div style={{ position: 'relative' }} ref={dropdownRef}>
            <button
              type="button"
              onClick={() => setProfileDropdownOpen(!profileDropdownOpen)}
              aria-expanded={profileDropdownOpen}
              aria-haspopup="true"
              aria-label="User profile options"
              style={{
                display: 'flex',
                alignItems: 'center',
                gap: '0.625rem',
                background: 'none',
                border: '1px solid #e2e8f0',
                borderRadius: '9999px',
                padding: '0.25rem 0.625rem 0.25rem 0.25rem',
                cursor: 'pointer',
                transition: 'border-color 0.15s ease',
              }}
            >
              <div style={{
                width: '30px',
                height: '30px',
                borderRadius: '50%',
                backgroundColor: '#0284c7',
                color: '#ffffff',
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'center',
                fontSize: '0.8125rem',
                fontWeight: 600,
              }}>
                {userInitials}
              </div>
              <span style={{ fontSize: '0.875rem', fontWeight: 500, color: '#334155' }}>
                {user?.username || 'User'}
              </span>
              <ChevronDown size={14} color="#64748b" />
            </button>

            {/* Profile Dropdown Menu */}
            {profileDropdownOpen && (
              <div
                role="menu"
                aria-label="User Profile Menu"
                style={{
                  position: 'absolute',
                  right: 0,
                  top: '115%',
                  width: '230px',
                  backgroundColor: '#ffffff',
                  border: '1px solid #e2e8f0',
                  borderRadius: '8px',
                  boxShadow: '0 10px 15px -3px rgba(0, 0, 0, 0.1), 0 4px 6px -4px rgba(0, 0, 0, 0.1)',
                  zIndex: 50,
                  overflow: 'hidden',
                }}
              >
                {/* User Summary Header */}
                <div style={{ padding: '0.875rem 1rem', borderBottom: '1px solid #f1f5f9' }}>
                  <div style={{ fontWeight: 600, fontSize: '0.875rem', color: '#0f172a' }}>
                    {user?.fullName || user?.username || 'Authenticated User'}
                  </div>
                  <div style={{ fontSize: '0.75rem', color: '#64748b', marginTop: '0.125rem' }}>
                    {user?.email || 'user@platform.local'}
                  </div>
                  <div style={{
                    display: 'inline-flex',
                    alignItems: 'center',
                    gap: '0.25rem',
                    marginTop: '0.5rem',
                    padding: '0.15rem 0.5rem',
                    backgroundColor: '#f1f5f9',
                    borderRadius: '4px',
                    fontSize: '0.6875rem',
                    fontWeight: 600,
                    color: '#475569',
                    textTransform: 'uppercase',
                  }}>
                    <Shield size={12} />
                    <span>{user?.role || 'DEVELOPER'}</span>
                  </div>
                </div>

                {/* Dropdown Actions */}
                <div style={{ padding: '0.375rem 0' }}>
                  <button
                    type="button"
                    role="menuitem"
                    onClick={() => {
                      setProfileDropdownOpen(false);
                      navigate('/settings');
                    }}
                    style={{
                      width: '100%',
                      display: 'flex',
                      alignItems: 'center',
                      gap: '0.625rem',
                      padding: '0.5rem 1rem',
                      fontSize: '0.875rem',
                      color: '#334155',
                      background: 'none',
                      border: 'none',
                      textAlign: 'left',
                      cursor: 'pointer',
                    }}
                  >
                    <User size={16} color="#64748b" />
                    <span>Profile &amp; Settings</span>
                  </button>

                  <button
                    type="button"
                    role="menuitem"
                    onClick={handleLogout}
                    style={{
                      width: '100%',
                      display: 'flex',
                      alignItems: 'center',
                      gap: '0.625rem',
                      padding: '0.5rem 1rem',
                      fontSize: '0.875rem',
                      color: '#dc2626',
                      background: 'none',
                      border: 'none',
                      textAlign: 'left',
                      cursor: 'pointer',
                    }}
                  >
                    <LogOut size={16} />
                    <span>Sign out</span>
                  </button>
                </div>
              </div>
            )}
          </div>
        </header>

        {/* Main Content View with Nested Route Outlet */}
        <main style={{
          flex: 1,
          padding: '2rem',
          maxWidth: '1280px',
          width: '100%',
          boxSizing: 'border-box',
        }}>
          <Outlet />
        </main>
      </div>
    </div>
  );
}
