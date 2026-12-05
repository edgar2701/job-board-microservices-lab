import {
  createContext,
  useCallback,
  useContext,
  useEffect,
  useMemo,
  useRef,
  useState,
  type ReactNode,
} from 'react';
import { clearStoredTheme } from '../components/ThemeToggle';
import { ApiError, createApi, type Api, type ApiDeps } from '../lib/api';
import { decodeClaims, isExpired, type Claims } from '../lib/jwt';
import type { Role } from '../lib/types';

// The clock and the timers are injected; the defaults below are the only real ones.
export interface Timers {
  now(): number;
  setTimer(fn: () => void, ms: number): unknown;
  clearTimer(handle: unknown): void;
}

export interface Session {
  token: string | null;
  claims: Claims | null;
  login(email: string, password: string): Promise<void>;
  register(email: string, password: string, role: Role): Promise<void>;
  logout(): void;
  api: Api;
  timers: Timers;
  fetchFn?: typeof fetch;
}

export interface SessionProviderProps {
  children: ReactNode;
  createApiFn?: (deps: ApiDeps) => Api;
  fetchFn?: typeof fetch;
  timers?: Timers;
}

const STORAGE_KEY = 'jb.token';
// setTimeout takes a 32-bit delay; a longer wait is armed again when it fires.
const MAX_TIMER_MS = 2_147_483_647;

const realTimers: Timers = {
  now: () => Date.now(),
  setTimer: (fn, ms) => setTimeout(fn, ms),
  clearTimer: (handle) => clearTimeout(handle as number),
};

// A plain call with no `this`: browsers reject a fetch whose receiver is not the window.
const defaultFetch: typeof fetch = (input, init) => globalThis.fetch(input, init);

// Storage can be blocked (privacy settings): the session then lives in memory only.
function readStoredToken(): string | null {
  try {
    return sessionStorage.getItem(STORAGE_KEY);
  } catch {
    return null;
  }
}

// Returns false when the write failed: the token then lives in memory only.
function writeStoredToken(token: string): boolean {
  try {
    sessionStorage.setItem(STORAGE_KEY, token);
    return true;
  } catch {
    return false;
  }
}

// The token a request sends. When the session is stored, storage decides on each call: a removed key
// sends none, so the server's 401 logs out. Blocked reads, or a session that was never stored, use memory.
function tokenForRequest(current: string | null, stored: boolean): string | null {
  if (current === null || !stored) return current;
  try {
    return sessionStorage.getItem(STORAGE_KEY);
  } catch {
    return current;
  }
}

function removeStoredToken(): void {
  try {
    sessionStorage.removeItem(STORAGE_KEY);
  } catch {
    // nothing to remove
  }
}

// Keeps the stored token only when it decodes and has not expired; otherwise removes it.
function restoreToken(timers: Timers): string | null {
  const stored = readStoredToken();
  if (stored === null) return null;
  const claims = decodeClaims(stored);
  if (claims !== null && !isExpired(claims, timers.now())) return stored;
  removeStoredToken();
  clearStoredTheme();
  return null;
}

const SessionContext = createContext<Session | null>(null);

export function SessionProvider(props: SessionProviderProps) {
  const { children } = props;

  // Read once at mount: the API client is created once and keeps these values.
  const [boot] = useState(() => {
    const timers = props.timers ?? realTimers;
    return { timers, fetchFn: props.fetchFn ?? defaultFetch, restored: restoreToken(timers) };
  });
  const { timers, fetchFn } = boot;

  // The ref is what the API client reads on every call; the state drives the rendering.
  const tokenRef = useRef<string | null>(boot.restored);
  // True when the current token was restored from storage or written there at login.
  const storedRef = useRef<boolean>(boot.restored !== null);
  const [token, setTokenState] = useState<string | null>(boot.restored);

  const commitToken = useCallback((next: string | null) => {
    tokenRef.current = next;
    setTokenState(next);
  }, []);

  // Idempotent: with no session nothing changes, so a late 401 does not re-render.
  const logout = useCallback(() => {
    removeStoredToken();
    clearStoredTheme();
    storedRef.current = false;
    if (tokenRef.current !== null) commitToken(null);
  }, [commitToken]);

  const [api] = useState<Api>(() =>
    (props.createApiFn ?? createApi)({
      fetchFn,
      getToken: () => tokenForRequest(tokenRef.current, storedRef.current),
      onUnauthorized: () => logout(),
    }),
  );

  const claims = useMemo<Claims | null>(() => (token === null ? null : decodeClaims(token)), [token]);

  // Logs out at exp. The effect cleanup clears the timer on a token change, on logout and on unmount,
  // so StrictMode's double effect leaves one timer.
  useEffect(() => {
    if (claims === null) return undefined;
    let handle: unknown = null;
    const arm = (): void => {
      const left = claims.exp * 1000 - timers.now();
      if (left <= 0) {
        logout();
        return;
      }
      handle = timers.setTimer(arm, Math.min(left, MAX_TIMER_MS));
    };
    arm();
    return () => {
      timers.clearTimer(handle);
    };
  }, [claims, logout, timers]);

  const login = useCallback(
    async (email: string, password: string): Promise<void> => {
      const response = await api.login(email, password);
      const next = response.access_token;
      const nextClaims = decodeClaims(next);
      if (nextClaims === null || isExpired(nextClaims, timers.now())) {
        throw new ApiError(502, 'Bad Gateway', 'The response has no valid session', null);
      }
      storedRef.current = writeStoredToken(next);
      commitToken(next);
    },
    [api, commitToken, timers],
  );

  const register = useCallback(
    async (email: string, password: string, role: Role): Promise<void> => {
      await api.register(email, password, role);
      await login(email, password);
    },
    [api, login],
  );

  const value = useMemo<Session>(
    () => ({ token, claims, login, register, logout, api, timers, fetchFn }),
    [token, claims, login, register, logout, api, timers, fetchFn],
  );

  return <SessionContext.Provider value={value}>{children}</SessionContext.Provider>;
}

export function useSession(): Session {
  const session = useContext(SessionContext);
  if (session === null) {
    throw new Error('useSession must be used inside SessionProvider');
  }
  return session;
}
