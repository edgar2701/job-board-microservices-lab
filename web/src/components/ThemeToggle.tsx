import { useEffect, useRef, useState } from 'react';
import { useSession } from '../state/session';

export type ThemeChoice = 'light' | 'dark';

// The choice belongs to the tab (sessionStorage), like the token: another tab or session never changes it.
const STORAGE_KEY = 'jb.theme';

export function readStoredTheme(): ThemeChoice | null {
  try {
    const value = window.sessionStorage.getItem(STORAGE_KEY);
    return value === 'light' || value === 'dark' ? value : null;
  } catch {
    return null;
  }
}

// Called on logout and on session expiry, so the login screen follows the system theme again.
export function clearStoredTheme(): void {
  try {
    window.sessionStorage.removeItem(STORAGE_KEY);
  } catch {
    // Nothing to clear when site data is restricted.
  }
}

export function getSystemTheme(): ThemeChoice {
  if (typeof window.matchMedia !== 'function') return 'light';
  return window.matchMedia('(prefers-color-scheme: dark)').matches ? 'dark' : 'light';
}

export function applyThemePreference(stored: ThemeChoice | null): void {
  const root = document.documentElement;
  if (stored === null) {
    delete root.dataset.theme;
  } else {
    root.dataset.theme = stored;
  }
  const meta = document.querySelector('meta[name="color-scheme"]');
  if (meta !== null) {
    meta.setAttribute('content', stored ?? 'light dark');
  }
}

function writeStoredTheme(choice: ThemeChoice | null): void {
  try {
    if (choice === null) {
      window.sessionStorage.removeItem(STORAGE_KEY);
    } else {
      window.sessionStorage.setItem(STORAGE_KEY, choice);
    }
  } catch {
    // Ignore storage errors when site data is restricted; the in-memory state still applies.
  }
}

export function ThemeToggle() {
  const { token } = useSession();
  const [stored, setStored] = useState<ThemeChoice | null>(() => readStoredTheme());
  const [system, setSystem] = useState<ThemeChoice>(() => getSystemTheme());
  const hadToken = useRef(token !== null);

  useEffect(() => {
    applyThemePreference(stored);
  }, [stored]);

  // Logout clears the stored choice; this follows it so the mounted toggle drops the choice too.
  useEffect(() => {
    const had = hadToken.current;
    hadToken.current = token !== null;
    if (had && token === null) setStored(null);
  }, [token]);

  useEffect(() => {
    if (typeof window.matchMedia !== 'function') return undefined;
    const media = window.matchMedia('(prefers-color-scheme: dark)');
    const onMediaChange = (): void => {
      setSystem(media.matches ? 'dark' : 'light');
    };
    media.addEventListener('change', onMediaChange);
    return () => media.removeEventListener('change', onMediaChange);
  }, []);

  const rendered: ThemeChoice = stored ?? system;
  const next: ThemeChoice = rendered === 'dark' ? 'light' : 'dark';

  function onToggle(): void {
    // Revert to system default (remove stored override) when target matches the OS preference.
    const nextStored: ThemeChoice | null = next === system ? null : next;
    writeStoredTheme(nextStored);
    setStored(nextStored);
  }

  return (
    <button
      type="button"
      className="btn-secondary theme-toggle"
      onClick={onToggle}
      aria-label={next === 'dark' ? 'Switch to dark mode' : 'Switch to light mode'}
    >
      {rendered === 'dark' ? (
        <svg className="theme-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" aria-hidden="true">
          <circle cx="12" cy="12" r="4" />
          <path d="M12 2v2M12 20v2M4.93 4.93l1.41 1.41M17.66 17.66l1.41 1.41M2 12h2M20 12h2M4.93 19.07l1.41-1.41M17.66 6.34l1.41-1.41" />
        </svg>
      ) : (
        <svg className="theme-icon" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" aria-hidden="true">
          <path d="M21 12.79A9 9 0 1 1 11.21 3a7 7 0 0 0 9.79 9.79Z" />
        </svg>
      )}
      <span>{next === 'dark' ? 'Dark' : 'Light'}</span>
    </button>
  );
}
