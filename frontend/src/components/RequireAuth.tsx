import type { ReactNode } from 'react';
import { Navigate, useLocation } from 'react-router-dom';
import { useAuth } from './Layout';

export function RequireAuth({ children }: { children: ReactNode }) {
  const { user, authChecked } = useAuth();
  const location = useLocation();

  if (!authChecked) {
    return (
      <p className="text-sm text-slate-600" role="status">
        Checking session...
      </p>
    );
  }

  if (!user) {
    return (
      <Navigate
        to="/login"
        replace
        state={{ from: location.pathname + location.search }}
      />
    );
  }

  return <>{children}</>;
}
