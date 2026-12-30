import { createContext, useCallback, useContext, useEffect, useRef, useState } from 'react';
import { NavLink, Outlet, useLocation, useNavigate } from 'react-router-dom';
import { logout as logoutRequest, me, onUnauthorized, type User } from '../auth';

type AuthContextValue = {
  user: User | null;
  authChecked: boolean;
  setUser: (user: User | null) => void;
  logout: () => Promise<void>;
};

const AuthContext = createContext<AuthContextValue | undefined>(undefined);

export function useAuth(): AuthContextValue {
  const ctx = useContext(AuthContext);
  if (!ctx) throw new Error('useAuth must be used within Layout');
  return ctx;
}

const NAV_ITEMS = [
  { to: '/', label: 'Dashboard', end: true },
  { to: '/problems', label: 'Problems' },
  { to: '/submissions', label: 'Submissions' },
  { to: '/mistakes', label: 'Mistakes' },
  { to: '/revisions', label: 'Revisions' },
  { to: '/profile', label: 'Profile' },
];

export function Layout() {
  const [sidebarOpen, setSidebarOpen] = useState(false);
  const [user, setUserState] = useState<User | null>(null);
  const [authChecked, setAuthChecked] = useState(false);
  const userRef = useRef<User | null>(null);
  const navigate = useNavigate();
  const location = useLocation();
  const locationRef = useRef(location);
  locationRef.current = location;

  const setUser = useCallback((next: User | null) => {
    userRef.current = next;
    setUserState(next);
  }, []);

  useEffect(() => {
    let cancelled = false;
    me()
      .then((currentUser) => {
        if (!cancelled) setUser(currentUser);
      })
      .catch(() => {
        if (!cancelled) setUser(null);
      })
      .finally(() => {
        if (!cancelled) setAuthChecked(true);
      });
    return () => {
      cancelled = true;
    };
  }, [setUser]);

  useEffect(() => {
    return onUnauthorized(() => {
      if (userRef.current === null) {
        setUser(null);
        return;
      }
      const pathname = locationRef.current.pathname;
      const search = locationRef.current.search;
      const alreadyOnAuthPage = pathname === '/login' || pathname === '/register';
      setUser(null);
      navigate('/login', {
        replace: true,
        state: alreadyOnAuthPage
          ? { sessionExpired: true }
          : { from: pathname + search, sessionExpired: true },
      });
    });
  }, [navigate, setUser]);

  async function logout() {
    try {
      await logoutRequest();
    } finally {
      setUser(null);
      navigate('/login');
    }
  }

  const sidebar = (
    <nav className="flex min-h-0 w-full min-w-0 flex-col gap-1 overflow-y-auto p-2">
      {NAV_ITEMS.map((item) => (
        <NavLink
          key={item.to}
          to={item.to}
          end={item.end}
          onClick={() => setSidebarOpen(false)}
          className={({ isActive }) =>
            `block truncate rounded px-3 py-2 text-sm ${
              isActive
                ? 'bg-indigo-600 text-white'
                : 'text-slate-300 hover:bg-slate-700 hover:text-white'
            }`
          }
        >
          {item.label}
        </NavLink>
      ))}
    </nav>
  );

  return (
    <AuthContext.Provider value={{ user, authChecked, setUser, logout }}>
      <div className="flex h-full min-h-screen flex-col bg-slate-100 text-slate-900">
        <header className="flex h-12 shrink-0 items-center gap-2 bg-slate-900 px-2 text-white sm:px-4">
          <button
            type="button"
            aria-label="Toggle navigation"
            aria-expanded={sidebarOpen}
            onClick={() => setSidebarOpen((open) => !open)}
            className="rounded p-2 text-lg leading-none hover:bg-slate-700 sm:hidden"
          >
            =
          </button>
          <span className="truncate text-base font-semibold">CodeAddict</span>
          <div className="ml-auto flex items-center gap-2 text-sm">
            {user ? (
              <>
                <span className="hidden max-w-48 truncate text-slate-300 sm:inline">{user.displayName}</span>
                <button type="button" onClick={logout} className="rounded bg-slate-700 px-2 py-1 text-xs hover:bg-slate-600">
                  Logout
                </button>
              </>
            ) : (
              <>
                <NavLink to="/login" className="rounded px-2 py-1 text-slate-200 hover:bg-slate-700">Login</NavLink>
                <NavLink to="/register" className="rounded bg-indigo-600 px-2 py-1 hover:bg-indigo-500">Register</NavLink>
              </>
            )}
          </div>
        </header>

        <div className="flex min-h-0 flex-1">
          <aside className="hidden w-48 shrink-0 flex-col bg-slate-800 sm:flex">{sidebar}</aside>
          {sidebarOpen && (
            <div className="fixed inset-x-0 bottom-0 top-12 z-20 flex flex-col bg-slate-800 sm:hidden">
              {sidebar}
            </div>
          )}
          <main className="min-w-0 flex-1 overflow-y-auto p-3 sm:p-6">
            <Outlet />
          </main>
        </div>
      </div>
    </AuthContext.Provider>
  );
}
