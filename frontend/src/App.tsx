import { createBrowserRouter } from 'react-router-dom';
import { Layout } from './components/Layout';
import { DashboardPage } from './pages/DashboardPage';
import { LoginPage } from './pages/LoginPage';
import { MistakesPage } from './pages/MistakesPage';
import { ProblemsPage } from './pages/ProblemsPage';
import { ProfilePage } from './pages/ProfilePage';
import { RegisterPage } from './pages/RegisterPage';
import { RevisionsPage } from './pages/RevisionsPage';
import { SubmissionsPage } from './pages/SubmissionsPage';

export const router = createBrowserRouter([
  {
    path: '/',
    element: <Layout />,
    children: [
      { index: true, element: <DashboardPage /> },
      { path: 'login', element: <LoginPage /> },
      { path: 'register', element: <RegisterPage /> },
      { path: 'problems', element: <ProblemsPage /> },
      { path: 'submissions', element: <SubmissionsPage /> },
      { path: 'mistakes', element: <MistakesPage /> },
      { path: 'revisions', element: <RevisionsPage /> },
      { path: 'profile', element: <ProfilePage /> },
    ],
  },
]);
