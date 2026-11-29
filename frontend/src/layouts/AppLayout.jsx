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

  useEffect(() => {
    function handleClickOutside(event) {
      if (dropdownRef.current && !dropdownRef.current.contains(event.target)) {
        setProfileDropdownOpen(false);
      }
    }
    document.addEventListener('mousedown', handleClickOutside);
    return () => document.removeEventListener('mousedown', handleClickOutside);
  }, []);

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

  const getPageTitle = (pathname) => {
    if (pathname === '/') return 'Overview';
    const segment = pathname.split('/')[1];
    if (!segment) return 'Overview';
    if (segment === 'builds' && pathname.split('/')[2]) {
      return `Build #${pathname.split('/')[2]}`;
    }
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
    <div style={{ display: 'flex', minHeight: '100vh', backgroundColor: 'var(--bg-canvas)', color: 'var(--text-primary)' }}>
      {/* Mobile Drawer Backdrop */}
      {mobileMenuOpen && (
        <div
          onClick={() => setMobileMenuOpen(false)}
          aria-hidden="true"
          style={{
            position: 'fixed',
            inset: 0,
            backgroundColor: 'rgba(15, 23, 42, 0.5)',
            backdropFilter: 'blur(2px)',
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
          width: '248px',
          backgroundColor: 'var(--bg-sidebar)',
          borderRight: '1px solid #1e293b',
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
          borderBottom: '1px solid #1e293b',
        }}>
          <NavLink
            to="/"
            style={{
              display: 'flex',
              alignItems: 'center',
              gap: '0.675rem',
              textDecoration: 'none',
              color: '#f8fafc',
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
              boxShadow: '0 2px 6px rgba(2, 132, 199, 0.35)',
            }}>
              <Terminal size={17} />
            </div>
            <div>
              <div style={{ fontWeight: 700, fontSize: '0.9375rem', letterSpacing: '-0.02em', lineHeight: 1.15 }}>
                CI/CD Platform
              </div>
              <div style={{ fontSize: '0.6875rem', color: '#94a3b8', fontWeight: 500 }}>
                Automation Console
              </div>
            </div>
          </NavLink>

          <button
            type="button"
            onClick={() => setMobileMenuOpen(false)}
            aria-label="Close menu"
            className="mobile-close-btn"
            style={{
              display: 'none',
              background: 'none',
              border: 'none',
              color: '#94a3b8',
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
            color: '#64748b',
            padding: '0 0.75rem 0.55rem 0.75rem',
          }}>
            Workspace
          </div>
          <ul style={{ listStyle: 'none', padding: 0, margin: 0, display: 'flex', flexDirection: 'column', gap: '0.2rem' }}>
            {navItems.map((item) => {
              const Icon = item.icon;
              return (
                <li key={item.to}>
                  <NavLink
                    to={item.to}
                    end={item.to === '/'}
                    className={({ isActive }) =>
                      `sidebar-nav-link ${isActive ? 'sidebar-nav-link-active' : ''}`
                    }
                  >
                    {({ isActive }) => (
                      <>
                        <Icon size={18} color={isActive ? '#38bdf8' : '#94a3b8'} />
                        <span>{item.label}</span>
                      </>
                    )}
                  </NavLink>
                </li>
              );
            })}
          </ul>
        </nav>

        {/* Sidebar Footer */}
        <div style={{
          padding: '0.875rem 1.125rem',
          borderTop: '1px solid #1e293b',
          backgroundColor: 'rgba(15, 23, 42, 0.7)',
        }}>
          <div style={{
            display: 'flex',
            alignItems: 'center',
            justifyContent: 'space-between',
            fontSize: '0.75rem',
            color: '#94a3b8',
          }}>
            <div style={{ display: 'flex', alignItems: 'center', gap: '0.5rem' }}>
              <span style={{
                width: '8px',
                height: '8px',
                borderRadius: '50%',
                backgroundColor: '#10b981',
                boxShadow: '0 0 0 3px rgba(16, 185, 129, 0.2)',
              }} />
              <span style={{ color: '#cbd5e1', fontWeight: 500 }}>Controller Online</span>
            </div>
            <span style={{ fontSize: '0.6875rem', color: '#64748b' }}>v1.0</span>
          </div>
        </div>
      </aside>

      {/* Main Container Area */}
      <div style={{
        flex: 1,
        marginLeft: '248px',
        display: 'flex',
        flexDirection: 'column',
        minHeight: '100vh',
        minWidth: 0,
      }} className="main-content-responsive">
        {/* Top Navigation Bar */}
        <header style={{
          height: '60px',
          backgroundColor: 'rgba(255, 255, 255, 0.92)',
          backdropFilter: 'blur(8px)',
          borderBottom: '1px solid var(--border-default)',
          display: 'flex',
          alignItems: 'center',
          justifyContent: 'space-between',
          padding: '0 1.75rem',
          position: 'sticky',
          top: 0,
          zIndex: 30,
        }}>
          {/* Left: Mobile Toggle & Page Title */}
          <div style={{ display: 'flex', alignItems: 'center', gap: '0.875rem', minWidth: 0 }}>
            <button
              type="button"
              onClick={() => setMobileMenuOpen(true)}
              aria-label="Open navigation menu"
              className="mobile-hamburger-btn"
              style={{
                display: 'none',
                background: 'none',
                border: '1px solid var(--border-default)',
                borderRadius: '6px',
                color: '#334155',
                cursor: 'pointer',
                padding: '0.35rem',
              }}
            >
              <Menu size={20} />
            </button>
            <div style={{ display: 'flex', alignItems: 'center', gap: '0.625rem', minWidth: 0 }}>
              <h2 style={{
                fontSize: '1.0625rem',
                fontWeight: 600,
                color: 'var(--text-primary)',
                letterSpacing: '-0.01em',
                margin: 0,
                whiteSpace: 'nowrap',
                overflow: 'hidden',
                textOverflow: 'ellipsis',
              }}>
                {getPageTitle(location.pathname)}
              </h2>
            </div>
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
                gap: '0.55rem',
                background: 'var(--bg-surface)',
                border: '1px solid var(--border-default)',
                borderRadius: '9999px',
                padding: '0.25rem 0.7rem 0.25rem 0.25rem',
                cursor: 'pointer',
                boxShadow: 'var(--shadow-xs)',
                transition: 'border-color 0.15s ease, background-color 0.15s ease',
              }}
            >
              <div style={{
                width: '28px',
                height: '28px',
                borderRadius: '50%',
                backgroundColor: '#0284c7',
                color: '#ffffff',
                display: 'flex',
                alignItems: 'center',
                justifyContent: 'center',
                fontSize: '0.75rem',
                fontWeight: 600,
              }}>
                {userInitials}
              </div>
              <span style={{ fontSize: '0.8125rem', fontWeight: 500, color: '#334155' }}>
                {user?.username || 'User'}
              </span>
              <ChevronDown size={14} color="#64748b" />
            </button>

            {profileDropdownOpen && (
              <div
                role="menu"
                aria-label="User Profile Menu"
                style={{
                  position: 'absolute',
                  right: 0,
                  top: 'calc(100% + 6px)',
                  width: '240px',
                  backgroundColor: '#ffffff',
                  border: '1px solid var(--border-default)',
                  borderRadius: '10px',
                  boxShadow: 'var(--shadow-lg)',
                  zIndex: 50,
                  overflow: 'hidden',
                }}
              >
                <div style={{ padding: '0.875rem 1rem', borderBottom: '1px solid var(--border-subtle)', backgroundColor: '#fafafa' }}>
                  <div style={{ fontWeight: 600, fontSize: '0.875rem', color: 'var(--text-primary)' }}>
                    {user?.fullName || user?.username || 'Authenticated User'}
                  </div>
                  <div style={{ fontSize: '0.75rem', color: 'var(--text-muted)', marginTop: '0.125rem', wordBreak: 'break-all' }}>
                    {user?.email || 'user@platform.local'}
                  </div>
                  <div style={{
                    display: 'inline-flex',
                    alignItems: 'center',
                    gap: '0.25rem',
                    marginTop: '0.5rem',
                    padding: '0.15rem 0.5rem',
                    backgroundColor: '#e0f2fe',
                    borderRadius: '4px',
                    fontSize: '0.6875rem',
                    fontWeight: 600,
                    color: '#0369a1',
                    textTransform: 'uppercase',
                  }}>
                    <Shield size={11} />
                    <span>{user?.role || 'DEVELOPER'}</span>
                  </div>
                </div>

                <div style={{ padding: '0.375rem' }}>
                  <button
                    type="button"
                    role="menuitem"
                    className="dropdown-item-btn"
                    onClick={() => {
                      setProfileDropdownOpen(false);
                      navigate('/settings');
                    }}
                    style={{
                      width: '100%',
                      display: 'flex',
                      alignItems: 'center',
                      gap: '0.625rem',
                      padding: '0.5rem 0.75rem',
                      borderRadius: '6px',
                      fontSize: '0.8125rem',
                      fontWeight: 500,
                      color: '#334155',
                      background: 'none',
                      border: 'none',
                      textAlign: 'left',
                      cursor: 'pointer',
                    }}
                  >
                    <User size={15} color="#64748b" />
                    <span>Profile &amp; Settings</span>
                  </button>

                  <button
                    type="button"
                    role="menuitem"
                    className="dropdown-item-btn"
                    onClick={handleLogout}
                    style={{
                      width: '100%',
                      display: 'flex',
                      alignItems: 'center',
                      gap: '0.625rem',
                      padding: '0.5rem 0.75rem',
                      borderRadius: '6px',
                      fontSize: '0.8125rem',
                      fontWeight: 500,
                      color: '#dc2626',
                      background: 'none',
                      border: 'none',
                      textAlign: 'left',
                      cursor: 'pointer',
                    }}
                  >
                    <LogOut size={15} />
                    <span>Sign out</span>
                  </button>
                </div>
              </div>
            )}
          </div>
        </header>

        {/* Main Content View */}
        <main
          className="main-content-inner"
          style={{
            flex: 1,
            padding: '1.75rem 2rem',
            maxWidth: '1320px',
            width: '100%',
            margin: '0 auto',
            boxSizing: 'border-box',
          }}
        >
          <Outlet />
        </main>
      </div>
    </div>
  );
}
