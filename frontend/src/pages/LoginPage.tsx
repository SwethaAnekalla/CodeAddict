import { FormEvent, useState } from 'react';
import { Link, useLocation, useNavigate } from 'react-router-dom';
import { formatAuthErrorMessage, login, type AuthError } from '../auth';
import { useAuth } from '../components/Layout';

function resolvePostLoginTarget(from: unknown): string {
  if (
    typeof from !== 'string' ||
    !from.startsWith('/') ||
    from.startsWith('//') ||
    from === '/login'
  ) {
    return '/';
  }
  return from;
}

export function LoginPage() {
  const navigate = useNavigate();
  const location = useLocation();
  const { setUser } = useAuth();
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [showPassword, setShowPassword] = useState(false);
  const [error, setError] = useState('');
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({});
  const [submitting, setSubmitting] = useState(false);

  const locationState = (location.state ?? null) as
    | { from?: unknown; sessionExpired?: unknown }
    | null;
  const sessionExpired = locationState?.sessionExpired === true;

  async function onSubmit(e: FormEvent) {
    e.preventDefault();
    setError('');
    setFieldErrors({});
    setSubmitting(true);
    try {
      const user = await login({ email, password });
      setUser(user);
      navigate(resolvePostLoginTarget(locationState?.from), { replace: true });
    } catch (err) {
      const authError = err as AuthError | null | undefined;
      setFieldErrors(authError?.fieldErrors ?? {});
      setError(formatAuthErrorMessage(err, 'Login failed'));
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <section className="mx-auto w-full max-w-md rounded border border-slate-200 bg-white p-5 shadow-sm">
      <h1 className="text-xl font-semibold">Login</h1>
      <p className="mt-1 text-sm text-slate-600">Sign in to your CodeAddict account.</p>
      <form className="mt-4 space-y-3" onSubmit={onSubmit}>
        <label className="block text-sm">
          <span className="mb-1 block text-slate-700">Email</span>
          <input className="w-full rounded border border-slate-300 px-3 py-2" type="email" autoComplete="username" value={email} onChange={(e) => setEmail(e.target.value)} required />
          {fieldErrors.email && <span className="mt-1 block text-xs text-red-600">{fieldErrors.email}</span>}
        </label>
        <div className="block text-sm">
          <label htmlFor="login-password" className="mb-1 block text-slate-700">Password</label>
          <div className="relative">
            <input
              id="login-password"
              className="w-full rounded border border-slate-300 px-3 py-2 pr-20"
              type={showPassword ? 'text' : 'password'}
              autoComplete="current-password"
              value={password}
              onChange={(e) => setPassword(e.target.value)}
              required
            />
            <button
              type="button"
              aria-label={showPassword ? 'Hide password' : 'Show password'}
              aria-controls="login-password"
              onClick={() => setShowPassword((current) => !current)}
              className="absolute inset-y-0 right-0 rounded px-3 text-sm font-medium text-slate-600 hover:text-slate-900 focus:outline-none focus:ring-2 focus:ring-indigo-500"
            >
              {showPassword ? 'Hide' : 'Show'}
            </button>
          </div>
          {fieldErrors.password && <span className="mt-1 block text-xs text-red-600">{fieldErrors.password}</span>}
        </div>
        {sessionExpired && !error && (
          <p className="rounded bg-slate-100 p-2 text-sm text-slate-700" role="status">
            Your session has expired. Please sign in again.
          </p>
        )}
        {error && <p className="text-sm text-red-600" role="alert">{error}</p>}
        <button className="w-full rounded bg-indigo-600 px-3 py-2 text-sm font-medium text-white hover:bg-indigo-500 disabled:opacity-60" type="submit" disabled={submitting}>
          {submitting ? 'Signing in...' : 'Sign in'}
        </button>
      </form>
      <p className="mt-4 text-sm text-slate-600">
        No account? <Link className="text-indigo-600 underline" to="/register">Register</Link>
      </p>
    </section>
  );
}
