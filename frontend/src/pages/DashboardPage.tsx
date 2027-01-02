import { useAuth } from '../components/Layout';

export function DashboardPage() {
  const { user } = useAuth();
  return (
    <div className="mx-auto w-full max-w-3xl">
      <h1 className="truncate text-xl font-semibold sm:text-2xl">Dashboard</h1>
      <p className="mt-2 text-sm text-slate-600">
        {user ? `Signed in as ${user.displayName} (${user.email}).` : 'Practice streak, daily goal progress, and recent activity.'}
      </p>
      <div className="mt-4 rounded border border-dashed border-slate-300 bg-white p-4 text-sm text-slate-500">
        Dashboard content arrives in a later phase.
      </div>
    </div>
  );
}
