import { useEffect, useRef, useState } from 'react';
import { ApplicationReview } from './components/ApplicationReview';
import { ConnectionBadge } from './components/ConnectionBadge';
import { JobDetail } from './components/JobDetail';
import { JobList } from './components/JobList';
import { LoginForm } from './components/LoginForm';
import { MyApplications } from './components/MyApplications';
import { NotificationPanel } from './components/NotificationPanel';
import { ThemeToggle } from './components/ThemeToggle';
import { Toasts } from './components/Toasts';
import type { Claims } from './lib/jwt';
import { SessionProvider, useSession, type SessionProviderProps } from './state/session';
import { useLiveNotifications } from './state/useLiveNotifications';

// A toast leaves by itself after this many milliseconds (the injected timers, never the real clock in tests).
const TOAST_MS = 5000;

export default function App(props: Omit<SessionProviderProps, 'children'>) {
  return (
    <SessionProvider {...props}>
      <Shell />
    </SessionProvider>
  );
}

function Shell() {
  const { token, claims } = useSession();
  const loggedIn = token !== null && claims !== null;
  const headingRef = useRef<HTMLHeadingElement>(null);
  const previouslyLoggedIn = useRef(loggedIn);

  // Focus moves to the page heading when the session starts or ends, not on the first render.
  useEffect(() => {
    if (previouslyLoggedIn.current === loggedIn) return;
    previouslyLoggedIn.current = loggedIn;
    headingRef.current?.focus();
  }, [loggedIn]);

  return (
    <div className="app">
      <header className="app-header">
        <div className="app-brand">
          <svg
            className="app-logo"
            viewBox="0 0 24 24"
            fill="none"
            aria-hidden="true"
          >
            <rect width="24" height="24" rx="6" fill="currentColor" />
            <path
              d="M9 8V7a1 1 0 0 1 1-1h4a1 1 0 0 1 1 1v1h3a1.5 1.5 0 0 1 1.5 1.5v8A1.5 1.5 0 0 1 18 19H6a1.5 1.5 0 0 1-1.5-1.5v-8A1.5 1.5 0 0 1 6 8h3Zm1.5 0h3V7.5h-3V8Z"
              fill="var(--accent-text)"
            />
          </svg>
          <h1 ref={headingRef} tabIndex={-1}>
            Job board
          </h1>
        </div>
        <ThemeToggle />
      </header>
      <main>
        {token !== null && claims !== null ? (
          <Dashboard key={claims.sub} token={token} claims={claims} />
        ) : (
          <LoginForm />
        )}
      </main>
    </div>
  );
}

interface DashboardProps {
  token: string;
  claims: Claims;
}

// Rendered only while logged in, keyed by the user id: the live stream runs only here.
function Dashboard(props: DashboardProps) {
  const { token, claims } = props;
  const { api, logout, fetchFn, timers } = useSession();
  const live = useLiveNotifications({ token, api, onUnauthorized: logout, fetchFn, timers });
  const { dismissToast } = live;

  const [detailId, setDetailId] = useState<string | null>(null);
  const [reviewId, setReviewId] = useState<string | null>(null);
  // Where focus goes after the detail or the review closes: the jobs area or the notifications area.
  const pendingFocus = useRef<'jobs' | 'notifications' | null>(null);
  const jobsRef = useRef<HTMLDivElement>(null);
  const notificationsRef = useRef<HTMLElement>(null);

  useEffect(() => {
    const target = pendingFocus.current;
    if (target === null) return;
    pendingFocus.current = null;
    if (target === 'jobs') jobsRef.current?.focus();
    else notificationsRef.current?.focus();
  }, [detailId, reviewId]);

  // Each toast leaves after TOAST_MS; a dismissed toast loses its timer; unmount clears them all.
  const toastTimers = useRef(new Map<string, unknown>());
  useEffect(() => {
    const present = new Set(live.toasts.map((toast) => toast.id));
    for (const [id, handle] of toastTimers.current) {
      if (!present.has(id)) {
        timers.clearTimer(handle);
        toastTimers.current.delete(id);
      }
    }
    for (const toast of live.toasts) {
      if (toastTimers.current.has(toast.id)) continue;
      const handle = timers.setTimer(() => {
        toastTimers.current.delete(toast.id);
        dismissToast(toast.id);
      }, TOAST_MS);
      toastTimers.current.set(toast.id, handle);
    }
  }, [live.toasts, timers, dismissToast]);

  useEffect(() => {
    const pending = toastTimers.current;
    return () => {
      for (const handle of pending.values()) timers.clearTimer(handle);
      pending.clear();
    };
  }, [timers]);

  function openApplication(applicationId: string): void {
    // Only a recruiter decides; submitted notifications go to recruiters, so a candidate opens nothing.
    if (claims.role !== 'recruiter') return;
    setReviewId(applicationId);
  }

  function closeReview(): void {
    pendingFocus.current = 'notifications';
    setReviewId(null);
  }

  function backToJobs(): void {
    pendingFocus.current = 'jobs';
    setDetailId(null);
  }

  return (
    <div className="dashboard">
      <header className="session-bar">
        <div className="session-meta">
          <p className="session-role">
            Role: <span className="role">{claims.role}</span>
          </p>
          <ConnectionBadge status={live.status} />
        </div>
        <button type="button" className="btn-secondary" onClick={() => logout()}>
          Log out
        </button>
      </header>
      <div className="columns">
        <aside className="side" ref={notificationsRef} tabIndex={-1}>
          <NotificationPanel
            state={live.state}
            onMarkRead={(id) => {
              void live.markRead(id);
            }}
            onLoadMore={() => {
              void live.loadMore();
            }}
            onOpenApplication={openApplication}
          />
          {reviewId !== null && (
            <ApplicationReview key={reviewId} applicationId={reviewId} onClose={closeReview} />
          )}
        </aside>
        <div className="main-col">
          <div ref={jobsRef} tabIndex={-1} hidden={detailId !== null}>
            <JobList onOpen={(id) => setDetailId(id)} />
          </div>
          {detailId !== null && <JobDetail key={detailId} id={detailId} onBack={backToJobs} />}
          {claims.role === 'candidate' && <MyApplications />}
        </div>
      </div>
      <Toasts toasts={live.toasts} onDismiss={dismissToast} />
    </div>
  );
}
