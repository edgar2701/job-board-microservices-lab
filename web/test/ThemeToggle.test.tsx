// @vitest-environment jsdom
import { it, expect, vi, beforeEach, afterEach } from 'vitest';
import { render, screen, cleanup, act } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { SessionProvider, useSession, type Timers } from '../src/state/session';
import { ThemeToggle, readStoredTheme } from '../src/components/ThemeToggle';
import type { Api, ApiDeps } from '../src/lib/api';

const NOW = Date.UTC(2026, 11, 2);
const TOKEN_KEY = 'jb.token';
const THEME_KEY = 'jb.theme';

function b64url(text: string): string {
  return btoa(text).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

// exp is in seconds, as in a real JWT. The signature part is never checked by the app.
function fakeJwt(exp: number): string {
  return [b64url('{"alg":"HS256","typ":"JWT"}'), b64url(JSON.stringify({ sub: 'u1', role: 'candidate', exp })), 'x'].join('.');
}

const LONG_EXP = Math.floor(NOW / 1000) + 30 * 86_400;

// Manual clock: timers run only when the test calls fireAll(); clearTimer really removes them.
function manualClock() {
  let now = NOW;
  let nextHandle = 1;
  const pending = new Map<number, () => void>();
  const timers: Timers = {
    now: () => now,
    setTimer: (fn) => {
      const handle = nextHandle++;
      pending.set(handle, fn);
      return handle;
    },
    clearTimer: (handle) => {
      pending.delete(handle as number);
    },
  };
  return {
    timers,
    advance(ms: number) {
      now += ms;
    },
    fireAll() {
      const list = [...pending.values()];
      pending.clear();
      for (const fn of list) fn();
    },
  };
}

let apiDeps: ApiDeps | undefined;

function LogoutButton() {
  const session = useSession();
  return (
    <button type="button" onClick={() => session.logout()}>
      Log out
    </button>
  );
}

function renderToggle(timers: Timers) {
  return render(
    <SessionProvider
      timers={timers}
      createApiFn={(deps) => {
        apiDeps = deps;
        return {} as Api;
      }}
    >
      <ThemeToggle />
      <LogoutButton />
    </SessionProvider>,
  );
}

// The system preference is stubbed; jsdom has no matchMedia by default.
let systemDark = false;
function stubSystemTheme(dark: boolean): void {
  systemDark = dark;
  window.matchMedia = ((query: string) => ({
    matches: query.includes('dark') && systemDark,
    media: query,
    onchange: null,
    addEventListener: () => undefined,
    removeEventListener: () => undefined,
    addListener: () => undefined,
    removeListener: () => undefined,
    dispatchEvent: () => false,
  })) as unknown as typeof window.matchMedia;
}

// The label names the theme the button switches to.
function toggle(): HTMLElement {
  return screen.getByRole('button', { name: /Switch to (light|dark) mode/ });
}

beforeEach(() => {
  sessionStorage.clear();
  localStorage.clear();
  apiDeps = undefined;
  stubSystemTheme(false);
});

afterEach(() => {
  cleanup();
  sessionStorage.clear();
  localStorage.clear();
  document.documentElement.removeAttribute('data-theme');
  Reflect.deleteProperty(window, 'matchMedia');
  vi.restoreAllMocks();
});

it('the choice is written to sessionStorage and not to localStorage', async () => {
  const user = userEvent.setup();
  renderToggle(manualClock().timers);
  await user.click(toggle());

  expect(sessionStorage.getItem(THEME_KEY)).toBe('dark');
  expect(localStorage.getItem(THEME_KEY)).toBeNull();
  expect(document.documentElement.dataset.theme).toBe('dark');
});

it('the old localStorage key is ignored: the page follows the system theme', () => {
  localStorage.setItem(THEME_KEY, 'dark');
  renderToggle(manualClock().timers);

  expect(readStoredTheme()).toBeNull();
  expect(screen.getByRole('button', { name: 'Switch to dark mode' })).toBeTruthy();
  expect(document.documentElement.dataset.theme).toBeUndefined();
});

it('a storage event from another tab does not change this session', () => {
  renderToggle(manualClock().timers);
  localStorage.setItem(THEME_KEY, 'dark');
  act(() => {
    window.dispatchEvent(new StorageEvent('storage', { key: THEME_KEY, newValue: 'dark' }));
  });

  expect(screen.getByRole('button', { name: 'Switch to dark mode' })).toBeTruthy();
  expect(document.documentElement.dataset.theme).toBeUndefined();
});

it('a reload in the same tab keeps the choice', async () => {
  const user = userEvent.setup();
  const first = renderToggle(manualClock().timers);
  await user.click(toggle());
  first.unmount();

  renderToggle(manualClock().timers);
  expect(screen.getByRole('button', { name: 'Switch to light mode' })).toBeTruthy();
  expect(document.documentElement.dataset.theme).toBe('dark');
});

it('logout clears the choice, so the login screen follows the system theme', async () => {
  const user = userEvent.setup();
  stubSystemTheme(true);
  sessionStorage.setItem(TOKEN_KEY, fakeJwt(LONG_EXP));
  renderToggle(manualClock().timers);
  await user.click(toggle()); // system is dark, so the choice is light
  expect(sessionStorage.getItem(THEME_KEY)).toBe('light');

  await user.click(screen.getByRole('button', { name: 'Log out' }));

  expect(sessionStorage.getItem(THEME_KEY)).toBeNull();
  expect(document.documentElement.dataset.theme).toBeUndefined();
  expect(screen.getByRole('button', { name: 'Switch to light mode' })).toBeTruthy();
});

it('the session expiry clears the choice, so the login screen follows the system theme', async () => {
  const user = userEvent.setup();
  const clock = manualClock();
  sessionStorage.setItem(TOKEN_KEY, fakeJwt(Math.floor(NOW / 1000) + 60));
  renderToggle(clock.timers);
  await user.click(toggle());
  expect(sessionStorage.getItem(THEME_KEY)).toBe('dark');

  clock.advance(61_000);
  act(() => clock.fireAll());

  expect(sessionStorage.getItem(TOKEN_KEY)).toBeNull();
  expect(sessionStorage.getItem(THEME_KEY)).toBeNull();
  expect(document.documentElement.dataset.theme).toBeUndefined();
  expect(screen.getByRole('button', { name: 'Switch to dark mode' })).toBeTruthy();
});

it('a 401 answer clears the choice, so the login screen follows the system theme', async () => {
  const user = userEvent.setup();
  sessionStorage.setItem(TOKEN_KEY, fakeJwt(LONG_EXP));
  renderToggle(manualClock().timers);
  await user.click(toggle());
  expect(sessionStorage.getItem(THEME_KEY)).toBe('dark');

  act(() => apiDeps?.onUnauthorized());

  expect(sessionStorage.getItem(THEME_KEY)).toBeNull();
  expect(document.documentElement.dataset.theme).toBeUndefined();
});

it('an expired session found at load clears the stored choice', () => {
  sessionStorage.setItem(TOKEN_KEY, fakeJwt(Math.floor(NOW / 1000) - 10));
  sessionStorage.setItem(THEME_KEY, 'dark');
  renderToggle(manualClock().timers);

  expect(sessionStorage.getItem(THEME_KEY)).toBeNull();
  expect(document.documentElement.dataset.theme).toBeUndefined();
  expect(screen.getByRole('button', { name: 'Switch to dark mode' })).toBeTruthy();
});

it('the pre-React bootstrap reads the choice from sessionStorage', () => {
  expect(readStoredTheme()).toBeNull();
  sessionStorage.setItem(THEME_KEY, 'light');
  expect(readStoredTheme()).toBe('light');
  sessionStorage.setItem(THEME_KEY, 'blue');
  expect(readStoredTheme()).toBeNull();
});
