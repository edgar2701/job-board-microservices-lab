import { useCallback, useEffect, useMemo, useRef, useState } from 'react';
import { ApplicationReview } from './components/ApplicationReview';
import { ConnectionBadge } from './components/ConnectionBadge';
import { JobDetail } from './components/JobDetail';
import { JobList } from './components/JobList';
import { LoginForm } from './components/LoginForm';
import { MyApplications } from './components/MyApplications';
import { NotificationPanel } from './components/NotificationPanel';
import { ThemeToggle } from './components/ThemeToggle';
import { Toasts } from './components/Toasts';
import type { Application } from './lib/types';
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
            <rect width="24" rx="6" fill="currentColor" />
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

  // The applications hook: single source of truth for the candidate's applications.
  const apps = useApplications(api, claims.role === 'candidate');

  // Monotonic counters for the open recruiter review, kept as state (a ref bump does not render). A state signal bumps
  // the counter of its own application; a reconnect (null) bumps the reconnect counter, which reloads every review.
  const [signalVersions, setSignalVersions] = useState<Record<string, number>>({});
  const [reconnectVersion, setReconnectVersion] = useState(0);

  // onApplicationChanged is passed to useLiveNotifications, which forwards it to the stream's onStateChange (with the
  // application id) and calls it with null after a reconnect. Candidates reload their applications; recruiters bump
  // the counters so the open review reloads.
  const onApplicationChanged = useCallback(
    (applicationId: string | null): void => {
      if (claims.role === 'candidate') {
        apps.reload();
      } else if (applicationId === null) {
        setReconnectVersion((version) => version + 1);
      } else {
        setSignalVersions((prev) => ({ ...prev, [applicationId]: (prev[applicationId] ?? 0) + 1 }));
      }
    },
    [apps, claims.role],
  );

  const live = useLiveNotifications({
    token,
    api,
    onUnauthorized: logout,
    fetchFn,
    timers,
    onApplicationChanged,
  });
  const { dismissToast } = live;

  // D2: each new accepted or rejected notification in the inbox (also the first page on entry, and each "Load more"
  // that brings decisions) reloads the candidate's list. It is a second trigger next to the state signal.
  const decisionCount = useMemo(
    () =>
      Object.values(live.state.byId).filter(
        (notification) => notification.type === 'application.accepted' || notification.type === 'application.rejected',
      ).length,
    [live.state.byId],
  );
  const lastDecisionCount = useRef(0);
  useEffect(() => {
    if (claims.role !== 'candidate') return;
    if (decisionCount === lastDecisionCount.current) return;
    lastDecisionCount.current = decisionCount;
    apps.reload();
  }, [decisionCount, claims.role, apps]);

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

  // refreshKey for the open recruiter review: the sum of monotonic counters (reconnects, this application's signals, and
  // the saved notifications of this application), so any change makes the key grow. byId is keyed by notification id,
  // so the saved notifications are counted by application.
  const refreshKey = useMemo(() => {
    if (reviewId === null) return reconnectVersion;
    const savedCount = Object.values(live.state.byId).filter(
      (notification) => notification.application_id === reviewId,
    ).length;
    return reconnectVersion + (signalVersions[reviewId] ?? 0) + savedCount;
  }, [reconnectVersion, signalVersions, reviewId, live.state.byId]);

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
            <ApplicationReview
              key={reviewId}
              applicationId={reviewId}
              onClose={closeReview}
              refreshKey={refreshKey}
            />
          )}
        </aside>
        <div className="main-col">
          <div ref={jobsRef} tabIndex={-1} hidden={detailId !== null}>
            <JobList onOpen={(id) => setDetailId(id)} />
          </div>
          {detailId !== null && (
            <JobDetail
              key={detailId}
              id={detailId}
              onBack={backToJobs}
              applications={
                claims.role === 'candidate'
                  ? {
                      items: apps.items ?? [],
                      loaded: apps.loaded,
                      failed: apps.failed,
                      onApplied: () => apps.reloadNow(),
                    }
                  : undefined
              }
            />
          )}
          {claims.role === 'candidate' && (
            <MyApplications
              items={apps.items}
              loaded={apps.loaded}
              failed={apps.failed}
              error={apps.loadError}
              actionError={apps.actionError}
              withdrawingId={apps.withdrawingId}
              stale={apps.stale}
              onWithdraw={apps.withdraw}
            />
          )}
        </div>
      </div>
      <Toasts toasts={live.toasts} onDismiss={dismissToast} />
    </div>
  );
}

// useApplications: single source of truth for the candidate's applications.
// Own actions (Apply, Withdraw) invalidate and relaunch immediately (reloadNow);
// external triggers (state signals, D2 counter, reconnect) use reload with a single pending.
function useApplications(
  api: { listMyApplications: (limit: number) => Promise<Application[]>; withdraw: (id: string) => Promise<Application> },
  isCandidate: boolean,
) {
  const [items, setItems] = useState<Application[] | null>(null);
  const [loaded, setLoaded] = useState(false);
  const [failed, setFailed] = useState(false);
  const [loadError, setLoadError] = useState<string | null>(null);
  const [withdrawingId, setWithdrawingId] = useState<string | null>(null);
  const [actionError, setActionError] = useState<string | null>(null);
  const [stale, setStale] = useState(false);

  const generation = useRef(0);
  const inFlight = useRef(false);
  const pendingReload = useRef(false);
  // True while the one retry of a failed external reload runs (separate from pendingReload, a queued reload).
  const retrying = useRef(false);
  // Mirrors `loaded` for callbacks that are memoized once (reload): they must read the current value, not a stale one.
  const loadedRef = useRef(false);

  const errorText = (error: unknown): string => {
    if (error instanceof Error && 'status' in error && typeof (error as { status?: number }).status === 'number') {
      const e = error as { detail?: string; title?: string };
      return e.detail !== undefined && e.detail !== '' ? e.detail : e.title ?? 'The request could not be completed';
    }
    return 'The request could not be completed';
  };

  const finish = (gen: number, page: Application[]): void => {
    if (gen !== generation.current) return;
    inFlight.current = false;
    setItems(page);
    loadedRef.current = true;
    setLoaded(true);
    setFailed(false);
    setLoadError(null);
    setStale(false);
    // A reload asked for while this one was in flight: run it, so the list never stays on an answer that predates a change.
    if (pendingReload.current) {
      pendingReload.current = false;
      reload();
    }
  };

  const failFirst = (gen: number, error: unknown): void => {
    if (gen !== generation.current) return;
    inFlight.current = false;
    // A reload queued while this load was in flight is not lost to its failure: it runs now.
    if (pendingReload.current) {
      pendingReload.current = false;
      reload();
      return;
    }
    if (!loadedRef.current) {
      setFailed(true);
      loadedRef.current = true;
    setLoaded(true);
      setLoadError(errorText(error));
    } else {
      // One retry of the failed external reload (D4). It holds inFlight while it runs, so a signal during it queues a
      // reload instead of starting a second request; a queued reload runs when the retry settles.
      if (!retrying.current) {
        retrying.current = true;
        inFlight.current = true;
        api.listMyApplications(100).then(
          (page) => {
            retrying.current = false;
            if (gen !== generation.current) return;
            inFlight.current = false;
            setItems(page);
            loadedRef.current = true;
            setLoaded(true);
            setFailed(false);
            setLoadError(null);
            setStale(false);
            if (pendingReload.current) {
              pendingReload.current = false;
              reload();
            }
          },
          () => {
            retrying.current = false;
            if (gen !== generation.current) return;
            inFlight.current = false;
            setStale(true);
            if (pendingReload.current) {
              pendingReload.current = false;
              reload();
            }
          },
        );
      } else {
        setStale(true);
      }
    }
  };

  const reload = useCallback((): void => {
    if (inFlight.current) {
      pendingReload.current = true;
      return;
    }
    pendingReload.current = false;
    const gen = ++generation.current;
    inFlight.current = true;
    api.listMyApplications(100).then(
      (page) => finish(gen, page),
      (error) => failFirst(gen, error),
    );
  }, [api]);

  const reloadNow = useCallback((): void => {
    const gen = ++generation.current;
    pendingReload.current = false;
    inFlight.current = true;
    api.listMyApplications(100).then(
      (page) => finish(gen, page),
      () => {
        if (gen !== generation.current) return;
        inFlight.current = false;
        // The list could not be refreshed after an own action: the discreet notice shows (D4), and the next successful
        // reload clears it. The error of the action itself (a failed Withdraw) stays in actionError, untouched here.
        setStale(true);
        // A reload queued while this one was in flight still runs (as in failFirst).
        if (pendingReload.current) {
          pendingReload.current = false;
          reload();
        }
      },
    );
  }, [api, reload]);

  const withdraw = useCallback((id: string): void => {
    if (withdrawingId !== null) return;
    setWithdrawingId(id);
    // A new own action clears the previous action error; a failed Withdraw keeps its message until the next action.
    setActionError(null);
    api.withdraw(id).then(
      () => {
        setWithdrawingId(null);
        setItems((prev) =>
          prev ? prev.map((a) => (a.id === id ? { ...a, status: 'withdrawn' } : a)) : prev,
        );
        setActionError(null);
        setStale(false);
        reloadNow();
      },
      (error) => {
        setWithdrawingId(null);
        setActionError(errorText(error));
        reloadNow();
      },
    );
  }, [api, withdrawingId, reloadNow]);

  // Initial load on mount.
  useEffect(() => {
    if (!isCandidate) return;
    const gen = ++generation.current;
    inFlight.current = true;
    // The same paths as every other load: a reload asked while this one is in flight runs once it answers.
    api.listMyApplications(100).then(
      (page) => finish(gen, page),
      (error: unknown) => failFirst(gen, error),
    );
  }, [api, isCandidate]);

  return {
    items,
    loaded,
    failed,
    loadError,
    withdrawingId,
    actionError,
    stale,
    reload,
    reloadNow,
    withdraw,
  };
}
