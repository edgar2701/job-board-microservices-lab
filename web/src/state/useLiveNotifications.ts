import { useCallback, useEffect, useReducer, useRef, useState } from 'react';
import { createLiveStream, type StreamStatus } from '../lib/stream';
import type { Api } from '../lib/api';
import { notificationText } from '../lib/notificationText';
import type { AppNotification } from '../lib/types';
import { initialNotificationsState, notificationsReducer, type NotificationsState } from './notifications';
import type { Timers } from './session';

export interface Toast {
  id: string;
  text: string;
}

export interface LiveNotificationsDeps {
  token: string | null;
  api: Api;
  onUnauthorized: () => void;
  onApplicationChanged?: (applicationId: string | null) => void;
  fetchFn?: typeof fetch;
  // The session's clock and timers; the real ones when absent.
  timers?: Timers;
}

const PAGE_SIZE = 20;

const realTimers: Timers = {
  now: () => Date.now(),
  setTimer: (fn, ms) => setTimeout(fn, ms),
  clearTimer: (handle) => clearTimeout(handle as number),
};

export function useLiveNotifications(deps: LiveNotificationsDeps): {
  state: NotificationsState;
  status: StreamStatus;
  toasts: Toast[];
  dismissToast(id: string): void;
  markRead(id: string): Promise<void>;
  loadMore(): Promise<void>;
} {
  const { token } = deps;
  const [state, dispatch] = useReducer(notificationsReducer, initialNotificationsState);
  const [status, setStatus] = useState<StreamStatus>('connecting');
  const [toasts, setToasts] = useState<Toast[]>([]);

  // The latest api, callback, fetch and timers, read through a ref: a changed object never restarts the stream.
  const latest = useRef(deps);
  const currentTimers = (): Timers => latest.current.timers ?? realTimers;
  // Bumped whenever a session ends (token change, unmount); an answer from an older session is ignored.
  const epoch = useRef(0);
  // True while a "Load more" request is in flight, so a double click asks once.
  const loading = useRef(false);
  // The token the stream reads when it reconnects.
  const tokenRef = useRef<string | null>(token);
  // True once the stream reported an interruption in this session; the next "live" reloads the first page.
  const interrupted = useRef(false);
  // True once the stream has been live in this session; the first time it is live, the applications are reloaded.
  const liveOnce = useRef(false);
  // The ids the interruption reload brought in; a replayed frame for one of them adds no toast.
  const reloadedIds = useRef<Set<string>>(new Set());

  useEffect(() => {
    latest.current = deps;
  });

  useEffect(() => {
    if (token === null) {
      // No token: no stream and no request.
      setStatus('connecting');
      return;
    }
    tokenRef.current = token;
    epoch.current += 1;
    loading.current = false;
    interrupted.current = false;
    liveOnce.current = false;
    reloadedIds.current = new Set();
    let cancelled = false;

    // The first inbox page (again after an interruption); a failure only leaves the list as it is.
    const loadFirstPage = (fromInterruption = false): void => {
      latest.current.api
        .listNotifications({ limit: PAGE_SIZE })
        .then((page) => {
          if (cancelled) return;
          if (fromInterruption) for (const n of page.items) reloadedIds.current.add(n.id);
          dispatch({ type: 'loaded', page, append: false });
        })
        .catch(() => {
          // the stream keeps running; the next interruption and live tries again
        });
    };

    const stream = createLiveStream({
      url: '/notifications/stream',
      getToken: () => tokenRef.current,
      // A plain function, so the injected fetch is never called as a method of another object.
      // Resolved on each call: the injected fetch if any, else the current globalThis.fetch.
      fetchFn: (input, init) => {
        const doFetch = latest.current.fetchFn ?? globalThis.fetch;
        return doFetch(input, init);
      },
      now: () => currentTimers().now(),
      setTimer: (fn, ms) => currentTimers().setTimer(fn, ms),
      clearTimer: (handle) => currentTimers().clearTimer(handle),
      random: Math.random,
      onNotification: (notification: AppNotification) => {
        // After the token changed or the hook unmounted, a late frame changes nothing.
        if (cancelled) return;
        dispatch({ type: 'live', notification });
        // An item the interruption reload already showed was not new: no toast.
        if (reloadedIds.current.has(notification.id)) return;
        const toast: Toast = {
          id: notification.id,
          text: notificationText(notification),
        };
        setToasts((current) => (current.some((t) => t.id === toast.id) ? current : [...current, toast]));
      },
      onStatus: (s) => {
        if (cancelled) return;
        setStatus(s);
        if (s === 'reconnecting' || s === 'offline' || s === 'too-many-streams') {
          interrupted.current = true;
        } else if (s === 'live') {
          // The first time live in a session, and back after an interruption, the applications are reloaded (T3):
          // a change between the applications request and the stream opening is never sent as a frame.
          const firstLive = !liveOnce.current;
          liveOnce.current = true;
          const back = interrupted.current;
          interrupted.current = false;
          if (back) {
            // The notifications of the gap are fetched once, without toasts.
            loadFirstPage(true);
          }
          if (firstLive || back) latest.current.onApplicationChanged?.(null);
        }
      },
      onUnauthorized: () => latest.current.onUnauthorized(),
      onStateChange: (signal) => {
        if (cancelled) return;
        latest.current.onApplicationChanged?.(signal.application_id);
      },
    });
    stream.start();

    // The first inbox page loads in parallel with the stream.
    loadFirstPage();

    return () => {
      cancelled = true;
      epoch.current += 1;
      loading.current = false;
      stream.stop();
    };
  }, [token]);

  const dismissToast = useCallback((id: string) => {
    setToasts((current) => current.filter((t) => t.id !== id));
  }, []);

  const markRead = useCallback(async (id: string): Promise<void> => {
    const session = epoch.current;
    try {
      const notification = await latest.current.api.markRead(id);
      if (epoch.current === session) dispatch({ type: 'read', notification });
    } catch {
      // A failed read leaves the item unread; the 401 path is handled by the api.
    }
  }, []);

  const nextCursor = state.nextCursor;
  const loadMore = useCallback(async (): Promise<void> => {
    if (nextCursor === null || loading.current) return;
    loading.current = true;
    const session = epoch.current;
    try {
      const page = await latest.current.api.listNotifications({ limit: PAGE_SIZE, cursor: nextCursor });
      if (epoch.current === session) dispatch({ type: 'loaded', page, append: true });
    } catch {
      // The list keeps what it has; the button can be pressed again.
    } finally {
      if (epoch.current === session) loading.current = false;
    }
  }, [nextCursor]);

  return { state, status, toasts, dismissToast, markRead, loadMore };
}
