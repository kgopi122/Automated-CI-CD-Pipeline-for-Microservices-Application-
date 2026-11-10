import { Routes, Route, Navigate } from 'react-router-dom';
import {
  Settings,
} from 'lucide-react';
import AppLayout from '../layouts/AppLayout.jsx';
import HomePage from '../pages/HomePage.jsx';
import LoginPage from '../pages/LoginPage.jsx';
import RegisterPage from '../pages/RegisterPage.jsx';
import RepositoriesPage from '../pages/RepositoriesPage.jsx';
import GithubCallbackPage from '../pages/GithubCallbackPage.jsx';
import PipelinesPage from '../pages/PipelinesPage.jsx';
import BuildsPage from '../pages/BuildsPage.jsx';
import BuildDetailPage from '../pages/BuildDetailPage.jsx';
import DeploymentsPage from '../pages/DeploymentsPage.jsx';
import PlaceholderPage from '../pages/PlaceholderPage.jsx';
import NotFoundPage from '../pages/NotFoundPage.jsx';
import ProtectedRoute from '../components/common/ProtectedRoute.jsx';

export default function AppRoutes() {
  return (
    <Routes>
      {/* Public Authentication Routes */}
      <Route path="/login" element={<LoginPage />} />
      <Route path="/register" element={<RegisterPage />} />

      {/* GitHub OAuth Callback Handler */}
      <Route
        path="/auth/github/callback"
        element={
          <ProtectedRoute>
            <GithubCallbackPage />
          </ProtectedRoute>
        }
      />

      {/* Protected Application Shell */}
      <Route
        path="/"
        element={
          <ProtectedRoute>
            <AppLayout />
          </ProtectedRoute>
        }
      >
        <Route index element={<HomePage />} />
        <Route path="overview" element={<Navigate to="/" replace />} />
        <Route path="repositories" element={<RepositoriesPage />} />
        <Route path="pipelines" element={<PipelinesPage />} />
        <Route path="builds" element={<BuildsPage />} />
        <Route path="builds/:buildId" element={<BuildDetailPage />} />
        <Route path="deployments" element={<DeploymentsPage />} />
        <Route
          path="settings"
          element={
            <PlaceholderPage
              title="Settings"
              description="Manage user credentials, security keys, and account configuration."
              icon={Settings}
            />
          }
        />
        {/* Authenticated Not Found */}
        <Route path="*" element={<NotFoundPage />} />
      </Route>

      {/* Global Fallback */}
      <Route path="*" element={<Navigate to="/" replace />} />
    </Routes>
  );
}
