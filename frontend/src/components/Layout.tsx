import { useState } from 'react';
import { NavLink, Outlet } from 'react-router-dom';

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
    <div className="flex h-full min-h-screen flex-col bg-slate-100 text-slate-900">
      <header className="flex h-12 shrink-0 items-center gap-2 bg-slate-900 px-2 text-white sm:px-4">
        <button
          type="button"
          aria-label="Toggle navigation"
          aria-expanded={sidebarOpen}
          onClick={() => setSidebarOpen((open) => !open)}
          className="rounded p-2 text-lg leading-none hover:bg-slate-700 sm:hidden"
        >
          ☰
        </button>
        <span className="truncate text-base font-semibold">CodeAddict</span>
        <span className="ml-auto hidden truncate text-sm text-slate-300 sm:inline">
          Coding practice, one commit at a time
        </span>
      </header>

      <div className="flex min-h-0 flex-1">
        {/* Persistent sidebar on sm+, overlay drawer below that (works at 360px). */}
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
  );
}
