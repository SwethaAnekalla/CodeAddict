import { FormEvent, useState } from 'react';
import { Link, useNavigate } from 'react-router-dom';
import { formatAuthErrorMessage, register, type AuthError } from '../auth';

export function RegisterPage() {
  const navigate = useNavigate();
  const [name, setName] = useState('');
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [privacyNoticeAccepted, setPrivacyNoticeAccepted] = useState(false);
  const [error, setError] = useState('');
  const [fieldErrors, setFieldErrors] = useState<Record<string, string>>({});
  const [submitting, setSubmitting] = useState(false);

  async function onSubmit(e: FormEvent) {
    e.preventDefault();
    setError('');
    setFieldErrors({});
    setSubmitting(true);
    try {
      await register({ name, email, password, privacyNoticeAccepted });
      navigate('/login');
    } catch (err) {
      const e = err as AuthError | null | undefined;
      setError(formatAuthErrorMessage(err, 'Registration failed'));
      setFieldErrors(e?.fieldErrors ?? {});
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <section className="mx-auto w-full max-w-md rounded border border-slate-200 bg-white p-5 shadow-sm">
      <h1 className="text-xl font-semibold">Register</h1>
      <p className="mt-1 text-sm text-slate-600">Create a student account.</p>
      <form className="mt-4 space-y-3" onSubmit={onSubmit}>
        <label className="block text-sm">
          <span className="mb-1 block text-slate-700">Name</span>
          <input className="w-full rounded border border-slate-300 px-3 py-2" value={name} onChange={(e) => setName(e.target.value)} required maxLength={60} />
          {fieldErrors.name && <span className="mt-1 block text-xs text-red-600">{fieldErrors.name}</span>}
        </label>
        <label className="block text-sm">
          <span className="mb-1 block text-slate-700">Email</span>
          <input className="w-full rounded border border-slate-300 px-3 py-2" type="email" value={email} onChange={(e) => setEmail(e.target.value)} required />
          {fieldErrors.email && <span className="mt-1 block text-xs text-red-600">{fieldErrors.email}</span>}
        </label>
        <label className="block text-sm">
          <span className="mb-1 block text-slate-700">Password</span>
          <input className="w-full rounded border border-slate-300 px-3 py-2" type="password" value={password} onChange={(e) => setPassword(e.target.value)} required minLength={8} maxLength={128} />
          <span className="mt-1 block text-xs text-slate-500">8-128 chars, must include a digit.</span>
          {fieldErrors.password && <span className="mt-1 block text-xs text-red-600">{fieldErrors.password}</span>}
        </label>
        <div className="rounded border border-slate-200 bg-slate-50 p-3 text-xs text-slate-600">
          <p className="font-medium text-slate-700">Privacy notice</p>
          <p className="mt-1">We collect your name, email, password hash, submitted code and activity data. Data is stored only on CodeAddict's own hosts (Mode A free-tier hosting or the team's Mode B machine); no third-party analytics or advertising tools are used. You can request deletion by contacting the team.</p>
        </div>
        <label className="flex items-start gap-2 text-sm text-slate-700">
          <input className="mt-0.5" type="checkbox" checked={privacyNoticeAccepted} onChange={(e) => setPrivacyNoticeAccepted(e.target.checked)} />
          <span>I have read and acknowledge the privacy notice.</span>
        </label>
        {fieldErrors.privacyNoticeAccepted && <span className="block text-xs text-red-600">{fieldErrors.privacyNoticeAccepted}</span>}
        {error && <p className="text-sm text-red-600" role="alert">{error}</p>}
        <button className="w-full rounded bg-indigo-600 px-3 py-2 text-sm font-medium text-white hover:bg-indigo-500 disabled:opacity-60" type="submit" disabled={submitting}>
          {submitting ? 'Creating account...' : 'Create account'}
        </button>
      </form>
      <p className="mt-4 text-sm text-slate-600">
        Already have an account? <Link className="text-indigo-600 underline" to="/login">Login</Link>
      </p>
    </section>
  );
}
