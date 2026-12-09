import { connectSse, SseHttpError, type SseFrame } from './sse';
import { decodeClaims, isExpired } from './jwt';
import { NOTIFICATION_ID_PATTERN } from './api';
import type { AppNotification } from './types';

export type StreamStatus = 'connecting' | 'live' | 'reconnecting' | 'offline' | 'too-many-streams';

export const BACKOFF_START_MS = 1000;
export const BACKOFF_CAP_MS = 30000;
export const STABLE_AFTER_MS = 10000;
export const IDLE_TIMEOUT_MS = 45000;
export const TOO_MANY_RETRY_MS = 30000;

// How many delivered ids the stream remembers, so a replayed frame is dropped.
const DELIVERED_LIMIT = 500;

export interface LiveStreamDeps {
  url: string;
  getToken: () => string | null;
  fetchFn: typeof fetch;
  now: () => number;
  setTimer: (fn: () => void, ms: number) => unknown;
  clearTimer: (h: unknown) => void;
  random: () => number;
  onNotification: (n: AppNotification) => void;
  onStatus: (s: StreamStatus) => void;
  onUnauthorized: () => void;
  onStateChange?: (signal: { kind: 'state'; application_id: string; job_id: string; status: string }) => void;
}

// One request to the stream endpoint and its timers.
interface Attempt {
  controller: AbortController;
  // Set when the 200 response arrives; undefined while the request has not opened.
  openedAt: number | undefined;
  watchdog: unknown;
}

function isAppNotification(value: unknown): value is AppNotification {
  return typeof value === 'object' && value !== null && typeof (value as { id?: unknown }).id === 'string';
}

export function createLiveStream(deps: LiveStreamDeps): { start(): void; stop(): void } {
  let running = false;
  // The attempt whose request is open or about to open; null when none is.
  let current: Attempt | null = null;
  let retryTimer: unknown = undefined;
  // The next wait before jitter: doubles after each wait, back to the start after a stable connection.
  let delay = BACKOFF_START_MS;
  let lastEventId: string | null = null;
  // Delivered ids, oldest first.
  const delivered = new Set<string>();

  function clearRetry(): void {
    if (retryTimer !== undefined) {
      deps.clearTimer(retryTimer);
      retryTimer = undefined;
    }
  }

  function disarmWatchdog(att: Attempt): void {
    if (att.watchdog !== undefined) {
      deps.clearTimer(att.watchdog);
      att.watchdog = undefined;
    }
  }

  // Every byte re-arms the watchdog: 45 s without any byte ends the attempt.
  function armWatchdog(att: Attempt): void {
    disarmWatchdog(att);
    att.watchdog = deps.setTimer(() => onIdle(att), IDLE_TIMEOUT_MS);
  }

  // Stops without emitting anything: clears the retry timer and aborts the open request.
  function halt(): void {
    running = false;
    clearRetry();
    const att = current;
    current = null;
    if (att !== null) {
      disarmWatchdog(att);
      att.controller.abort();
    }
  }

  function backoffWait(): number {
    const wait = Math.min(delay, BACKOFF_CAP_MS) * (0.5 + deps.random());
    delay = Math.min(delay * 2, BACKOFF_CAP_MS);
    return Math.min(Math.round(wait), BACKOFF_CAP_MS);
  }

  function scheduleRetry(ms: number): void {
    clearRetry();
    retryTimer = deps.setTimer(() => {
      retryTimer = undefined;
      connect(null);
    }, ms);
  }

  // Runs one consumer callback. A throw is swallowed silently: it neither ends the connection nor
  // stops the stream. A promise the callback returns is swallowed the same way when it rejects.
  // The caller re-checks running and current after the call (re-entrancy).
  function callConsumer(call: () => unknown): void {
    try {
      const result = call();
      if (typeof (result as { then?: unknown } | null)?.then === 'function') {
        Promise.resolve(result).then(undefined, () => {
          // A rejected consumer promise is swallowed, like a synchronous throw.
        });
      }
    } catch {
      // The consumer's failure must not stop the stream or its connection.
    }
  }

  // A frame of this attempt. A state frame carries a job-status signal and never updates
  // Last-Event-ID. A notification frame keeps its id as Last-Event-ID and is delivered whenever
  // its JSON is valid and its id was not delivered yet.
  function handleFrame(frame: SseFrame): void {
    if (frame.event === 'state') {
      let payload: unknown;
      try {
        payload = JSON.parse(frame.data);
      } catch {
        return;
      }
      if (typeof payload !== 'object' || payload === null) return;
      const state = payload as { kind?: unknown; application_id?: unknown; job_id?: unknown; status?: unknown };
      if (state.kind !== 'state' || typeof state.application_id !== 'string' || typeof state.status !== 'string') return;
      const applicationId = state.application_id;
      const status = state.status;
      // The signal carries the job id (contract §3); it is passed on as sent.
      const jobId = typeof state.job_id === 'string' ? state.job_id : '';
      callConsumer(() => {
        if (deps.onStateChange !== undefined) {
          deps.onStateChange({ kind: 'state', application_id: applicationId, job_id: jobId, status });
        }
      });
      return;
    }

    if (frame.id !== null && NOTIFICATION_ID_PATTERN.test(frame.id)) lastEventId = frame.id;
    if (frame.event !== 'notification') return;

    let payload: unknown;
    try {
      payload = JSON.parse(frame.data);
    } catch {
      return;
    }
    if (!isAppNotification(payload) || delivered.has(payload.id)) return;

    const notification: AppNotification = payload;
    delivered.add(notification.id);
    if (delivered.size > DELIVERED_LIMIT) {
      const oldest = delivered.values().next();
      if (!oldest.done) delivered.delete(oldest.value);
    }
    // A throwing onNotification still counts as delivered; the same connection stays open.
    callConsumer(() => deps.onNotification(notification));
  }

  // Runs when an attempt is over: by its end, its error, or its watchdog. An attempt that is no
  // longer current (stopped, or already ended by the watchdog) does nothing.
  function endAttempt(att: Attempt, error: unknown): void {
    if (current !== att) return;
    current = null;
    disarmWatchdog(att);

    const httpStatus = error instanceof SseHttpError ? error.status : null;
    if (httpStatus === 401) {
      halt();
      callConsumer(() => deps.onUnauthorized());
      return;
    }

    // A connection that stayed up long enough counts as healthy: the next wait starts at 1 s again.
    if (att.openedAt !== undefined && deps.now() - att.openedAt >= STABLE_AFTER_MS) {
      delay = BACKOFF_START_MS;
    }
    // The server rejected the stored Last-Event-ID: the next request sends none.
    if (httpStatus === 400) lastEventId = null;

    if (httpStatus === 429) {
      callConsumer(() => deps.onStatus('too-many-streams'));
      if (!running || current !== null) return;
      scheduleRetry(TOO_MANY_RETRY_MS);
      return;
    }

    // A failure below HTTP (no answer from fetch) is offline; an answer with an error, a clean end,
    // an idle abort and a null body are reconnecting.
    const transport = error !== null && httpStatus === null;
    callConsumer(() => deps.onStatus(transport ? 'offline' : 'reconnecting'));
    if (!running || current !== null) return;
    scheduleRetry(backoffWait());
  }

  function onIdle(att: Attempt): void {
    if (current !== att) return;
    att.watchdog = undefined;
    endAttempt(att, null);
    att.controller.abort();
  }

  // Opens one request. `status` is emitted first when given (start only); a retry emits nothing here.
  function connect(status: StreamStatus | null): void {
    if (!running || current !== null) return;

    const token = deps.getToken();
    const claims = token === null ? null : decodeClaims(token);
    if (token === null || claims === null || isExpired(claims, deps.now())) {
      halt();
      callConsumer(() => deps.onUnauthorized());
      return;
    }

    const att: Attempt = { controller: new AbortController(), openedAt: undefined, watchdog: undefined };
    current = att;
    if (status !== null) {
      const initial: StreamStatus = status;
      callConsumer(() => deps.onStatus(initial));
      // The callback may have stopped or restarted the stream: then this attempt starts nothing.
      if (current !== att) return;
    }

    armWatchdog(att);
    connectSse({
      url: deps.url,
      token,
      lastEventId,
      fetchFn: deps.fetchFn,
      signal: att.controller.signal,
      onOpen: () => {
        if (current !== att) return;
        att.openedAt = deps.now();
        callConsumer(() => deps.onStatus('live'));
      },
      onFrame: (frame) => {
        if (current === att) handleFrame(frame);
      },
      onBytes: () => {
        if (current === att) armWatchdog(att);
      },
    }).then(
      () => endAttempt(att, null),
      (error: unknown) => endAttempt(att, error),
    );
  }

  return {
    start(): void {
      if (running) return;
      running = true;
      delay = BACKOFF_START_MS;
      connect('connecting');
    },
    stop(): void {
      halt();
    },
  };
}
