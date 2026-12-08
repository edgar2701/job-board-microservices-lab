import { useEffect, useId, useRef, useState, type FormEvent } from 'react';
import { ApiError } from '../lib/api';
import { useSession } from '../state/session';

// Wait shown for a 429 that carries no Retry-After.
const DEFAULT_WAIT_SECONDS = 30;

// The text of the alert, and the wait in seconds when the submit must be held (429 only).
function describeError(error: unknown): { text: string; waitSeconds: number | null } {
  if (error instanceof ApiError) {
    if (error.status === 429) {
      const seconds = error.retryAfter ?? DEFAULT_WAIT_SECONDS;
      return { text: `Too many attempts: wait ${seconds} s`, waitSeconds: seconds };
    }
    if (error.status === 0) {
      return { text: 'No connection to the server', waitSeconds: null };
    }
    return { text: error.detail !== '' ? error.detail : error.title, waitSeconds: null };
  }
  return { text: 'The request could not be completed', waitSeconds: null };
}

export function LoginForm() {
  const { login, timers } = useSession();
  const [email, setEmail] = useState('');
  const [password, setPassword] = useState('');
  const [error, setError] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [held, setHeld] = useState(false);
  // A ref, not only `busy`: two clicks in one tick must not send two requests.
  const inFlight = useRef(false);
  const holdTimer = useRef<{ handle: unknown } | null>(null);
  const emailId = useId();
  const passwordId = useId();

  useEffect(() => {
    return () => {
      if (holdTimer.current !== null) timers.clearTimer(holdTimer.current.handle);
      holdTimer.current = null;
    };
  }, [timers]);

  function holdSubmit(seconds: number): void {
    if (holdTimer.current !== null) timers.clearTimer(holdTimer.current.handle);
    setHeld(true);
    const handle = timers.setTimer(() => {
      holdTimer.current = null;
      setHeld(false);
      setError(null);
    }, seconds * 1000);
    holdTimer.current = { handle };
  }

  async function onSubmit(event: FormEvent<HTMLFormElement>): Promise<void> {
    event.preventDefault();
    if (inFlight.current || held) return;
    inFlight.current = true;
    setBusy(true);
    setError(null);
    try {
      await login(email, password);
    } catch (caught) {
      const described = describeError(caught);
      setError(described.text);
      if (described.waitSeconds !== null) holdSubmit(described.waitSeconds);
    } finally {
      inFlight.current = false;
      setBusy(false);
    }
  }

  return (
    <section className="auth">
      <h2>Log in</h2>
      <form className="auth-form" onSubmit={onSubmit}>
        <label htmlFor={emailId}>Email</label>
        <input
          id={emailId}
          name="email"
          type="email"
          autoComplete="email"
          required
          value={email}
          onChange={(event) => setEmail(event.target.value)}
        />
        <label htmlFor={passwordId}>Password</label>
        <input
          id={passwordId}
          name="password"
          type="password"
          autoComplete="current-password"
          required
          value={password}
          onChange={(event) => setPassword(event.target.value)}
        />
        {error !== null && (
          <p role="alert" className="form-error">
            {error}
          </p>
        )}
        <button type="submit" disabled={busy || held}>
          Log in
        </button>
      </form>
    </section>
  );
}
