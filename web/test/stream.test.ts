import { describe, it, expect } from 'vitest';
import { createLiveStream, type StreamStatus } from '../src/lib/stream';
import type { AppNotification } from '../src/lib/types';

// No real clock, no real timers, no network: time is a manual scheduler the test advances,
// fetch is a scripted fake that answers each attempt from the test, random is fixed at 0.5.

const enc = new TextEncoder();
const URL_UNDER_TEST = 'http://127.0.0.1:8088/notifications/stream';
const START_MS = Date.UTC(2026, 11, 1, 12, 0, 0);
const START_SEC = START_MS / 1000;

function b64url(text: string): string {
  return btoa(text).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

// Three base64url parts with a JSON payload (sub, role, exp in seconds). The app reads the
// payload only; the signature is a dummy, as in jwt.test.ts.
function tokenExpiringAt(expSec: number): string {
  const header = b64url(JSON.stringify({ alg: 'HS256', typ: 'JWT' }));
  const payload = b64url(JSON.stringify({ sub: 'user-1', role: 'candidate', exp: expSec }));
  return `${header}.${payload}.${b64url('signature')}`;
}

// Valid notification ids: 20261201T120000000Z_<uuid>. The number makes id order equal time order.
function nid(n: number): string {
  return `20261201T120000000Z_00000000-0000-4000-8000-${String(n).padStart(12, '0')}`;
}

function notification(id: string): AppNotification {
  return {
    id,
    type: 'application.submitted',
    recipient_id: 'recruiter-1',
    actor_id: 'candidate-1',
    actor_name: 'Ana',
    application_id: `app-${id}`,
    job_id: 'job-1',
    created_at: '2026-12-01T12:00:00Z',
    read_at: null,
    emailed_at: null,
  };
}

function frame(id: string, data: string, event = 'notification'): string {
  return `id: ${id}\nevent: ${event}\ndata: ${data}\n\n`;
}

function notificationFrame(n: AppNotification): string {
  return frame(n.id, JSON.stringify(n));
}

function abortError(): DOMException {
  return new DOMException('The operation was aborted.', 'AbortError');
}

// One call of the fake fetch. The test decides how the server answers: a status now, or a live
// 200 body the test writes into. An abort from the stream rejects the response and errors the body.
class Attempt {
  readonly url: string;
  readonly headers: Headers;
  readonly signal: AbortSignal | undefined;
  readonly response: Promise<Response>;
  private resolveResponse!: (r: Response) => void;
  private rejectResponse!: (e: unknown) => void;
  private body: ReadableStreamDefaultController<Uint8Array> | null = null;

  constructor(url: string, init: RequestInit | undefined) {
    this.url = url;
    this.headers = new Headers(init?.headers);
    this.signal = init?.signal ?? undefined;
    this.response = new Promise<Response>((resolve, reject) => {
      this.resolveResponse = resolve;
      this.rejectResponse = reject;
    });
    this.response.catch(() => {});
    if (this.signal) {
      const onAbort = (): void => {
        this.rejectResponse(abortError());
        this.body?.error(abortError());
      };
      if (this.signal.aborted) onAbort();
      else this.signal.addEventListener('abort', onAbort, { once: true });
    }
  }

  get aborted(): boolean {
    return this.signal?.aborted ?? false;
  }

  open(): void {
    const body = new ReadableStream<Uint8Array>({
      start: (controller) => {
        this.body = controller;
      },
    });
    this.resolveResponse(new Response(body, { status: 200, headers: { 'content-type': 'text/event-stream' } }));
  }

  send(text: string): void {
    if (!this.body) throw new Error('send before open');
    this.body.enqueue(enc.encode(text));
  }

  end(): void {
    if (!this.body) throw new Error('end before open');
    this.body.close();
  }

  answer(status: number, headers: Record<string, string> = {}): void {
    this.resolveResponse(new Response('', { status, headers }));
  }

  fail(): void {
    this.rejectResponse(new TypeError('fetch failed'));
  }

  // The body errors mid-stream, after the 200 (a network error, not a clean end).
  failBody(): void {
    if (!this.body) throw new Error('failBody before open');
    this.body.error(new TypeError('network error mid-stream'));
  }
}

function scriptedFetch(): { fetchFn: typeof fetch; attempts: Attempt[] } {
  const attempts: Attempt[] = [];
  const fetchFn = ((input: RequestInfo | URL, init?: RequestInit) => {
    const attempt = new Attempt(String(input), init);
    attempts.push(attempt);
    return attempt.response;
  }) as unknown as typeof fetch;
  return { fetchFn, attempts };
}

interface ManualTimer {
  id: number;
  due: number;
  fn: () => void;
}

function manualClock(startMs: number) {
  let current = startMs;
  let nextId = 1;
  let timers: ManualTimer[] = [];

  // Lets pending promise callbacks (the stream reading a body, the fake fetch answering) run.
  async function settle(): Promise<void> {
    for (let i = 0; i < 200; i++) await Promise.resolve();
  }

  // Runs every timer due within `ms`, in due order, settling between them; then moves time to the end.
  async function advance(ms: number): Promise<void> {
    const target = current + ms;
    for (;;) {
      await settle();
      const next = timers
        .filter((t) => t.due <= target)
        .sort((a, b) => a.due - b.due || a.id - b.id)[0];
      if (!next) break;
      timers = timers.filter((t) => t.id !== next.id);
      current = Math.max(current, next.due);
      next.fn();
    }
    current = Math.max(current, target);
    await settle();
  }

  return {
    now: (): number => current,
    setTimer: (fn: () => void, ms: number): unknown => {
      const id = nextId++;
      timers.push({ id, due: current + ms, fn });
      return id;
    },
    clearTimer: (handle: unknown): void => {
      timers = timers.filter((t) => t.id !== handle);
    },
    advance,
    settle,
    // Moves time without running timers (used to pass a token's exp between two events).
    jumpTo: (ms: number): void => {
      current = ms;
    },
    pending: (): number => timers.length,
  };
}

type FailMode = 'throw' | 'reject' | 'async' | 'thenable';

const FAIL_MODES: FailMode[] = ['throw', 'reject', 'async', 'thenable'];

interface SetupOptions {
  // stop() is called from onStatus the first time this status is emitted.
  stopOnStatus?: StreamStatus;
  // Each consumer callback fails once, on its first call (status: on the first emission of that status).
  failOnce?: { mode: FailMode; status?: StreamStatus; notification?: boolean; unauthorized?: boolean };
}

function consumerError(): Error {
  return new Error('consumer callback failed');
}

// What a consumer callback returns or does when it fails: it throws; it returns a rejected promise;
// it returns the promise of an async function that throws; or it returns a thenable whose
// onRejected runs synchronously.
function failWith(mode: FailMode): unknown {
  const error = consumerError();
  if (mode === 'throw') throw error;
  if (mode === 'reject') return Promise.reject(error);
  if (mode === 'async') {
    return (async () => {
      throw error;
    })();
  }
  return {
    then(_onFulfilled: unknown, onRejected: (reason: unknown) => unknown): void {
      onRejected(error);
    },
  };
}

function setup(token: string = tokenExpiringAt(START_SEC + 3600), options: SetupOptions = {}) {
  const clock = manualClock(START_MS);
  const { fetchFn, attempts } = scriptedFetch();
  const received: AppNotification[] = [];
  const statuses: StreamStatus[] = [];
  const unauthorized = { count: 0 };
  const thrown = { status: false, notification: false, unauthorized: false };
  const stream = createLiveStream({
    url: URL_UNDER_TEST,
    getToken: () => token,
    fetchFn,
    now: clock.now,
    setTimer: clock.setTimer,
    clearTimer: clock.clearTimer,
    random: () => 0.5,
    onNotification: (n): unknown => {
      if (options.failOnce?.notification && !thrown.notification) {
        thrown.notification = true;
        return failWith(options.failOnce.mode);
      }
      received.push(n);
      return undefined;
    },
    onStatus: (s): unknown => {
      statuses.push(s);
      if (s === options.stopOnStatus) stream.stop();
      if (options.failOnce?.status !== undefined && s === options.failOnce.status && !thrown.status) {
        thrown.status = true;
        return failWith(options.failOnce.mode);
      }
      return undefined;
    },
    onUnauthorized: (): unknown => {
      unauthorized.count += 1;
      if (options.failOnce?.unauthorized && !thrown.unauthorized) {
        thrown.unauthorized = true;
        return failWith(options.failOnce.mode);
      }
      return undefined;
    },
    onStateChange: (signal): void => {
      stateSignals.push(signal);
    },
  });
  const stateSignals: Array<{ kind: string; application_id: string; job_id: string; status: string }> = [];
  return { clock, attempts, received, statuses, unauthorized, stream, stateSignals };
}

// Minimal typing of the Node process object used to watch unhandled rejections.
interface NodeProcessLike {
  on(event: 'unhandledRejection', listener: (reason: unknown) => void): unknown;
  off(event: 'unhandledRejection', listener: (reason: unknown) => void): unknown;
}

// Lets Node deliver 'unhandledRejection', which it does after the microtask queue drains.
function yieldToHost(): Promise<void> {
  const host = globalThis as unknown as { setImmediate: (fn: () => void) => unknown };
  return new Promise<void>((resolve) => {
    host.setImmediate(resolve);
  });
}

type Harness = ReturnType<typeof setup>;

function attemptAt(attempts: Attempt[], i: number): Attempt {
  const attempt = attempts[i];
  if (!attempt) throw new Error(`no attempt ${i}`);
  return attempt;
}

function lastStatus(h: Harness): StreamStatus | undefined {
  return h.statuses.at(-1);
}

describe('stream', () => {
  it('status is live as soon as the 200 response arrives, before any frame, and a valid frame reaches onNotification', async () => {
    const h = setup();
    h.stream.start();
    await h.clock.settle();
    expect(h.attempts).toHaveLength(1);

    attemptAt(h.attempts, 0).open();
    await h.clock.settle();
    expect(lastStatus(h)).toBe('live');
    expect(h.received).toEqual([]);

    const n = notification(nid(1));
    attemptAt(h.attempts, 0).send(notificationFrame(n));
    await h.clock.settle();
    expect(h.received).toEqual([n]);
  });

  it('ignores a frame with another event name or invalid JSON and stays connected, but still records its valid id as Last-Event-ID', async () => {
    const h = setup();
    h.stream.start();
    await h.clock.settle();
    attemptAt(h.attempts, 0).open();
    await h.clock.settle();

    const n = notification(nid(3));
    attemptAt(h.attempts, 0).send(
      frame(nid(1), '{"x":1}', 'ping') + frame(nid(2), '{not json', 'notification') + notificationFrame(n),
    );
    await h.clock.settle();

    expect(h.received).toEqual([n]);
    expect(h.attempts).toHaveLength(1);
    expect(h.statuses).not.toContain('reconnecting');
    expect(lastStatus(h)).toBe('live');

    // A frame with a valid notification id and invalid JSON is not delivered, but its id is kept:
    // the reconnect after the end sends it. The first wait is 1000 ms.
    attemptAt(h.attempts, 0).send(frame(nid(4), '{not json'));
    await h.clock.settle();
    expect(h.received).toEqual([n]);
    attemptAt(h.attempts, 0).end();
    await h.clock.settle();
    await h.clock.advance(1000);
    expect(h.attempts).toHaveLength(2);
    expect(attemptAt(h.attempts, 1).headers.get('Last-Event-ID')).toBe(nid(4));

    // A ping frame (another event) with a valid id on the next connection is kept too. The second
    // wait is 2000 ms: the first clean end already doubled the delay.
    attemptAt(h.attempts, 1).open();
    await h.clock.settle();
    attemptAt(h.attempts, 1).send(frame(nid(5), '{"x":1}', 'ping'));
    await h.clock.settle();
    attemptAt(h.attempts, 1).end();
    await h.clock.settle();
    await h.clock.advance(1999);
    expect(h.attempts).toHaveLength(2);
    await h.clock.advance(1);
    expect(h.attempts).toHaveLength(3);
    expect(attemptAt(h.attempts, 2).headers.get('Last-Event-ID')).toBe(nid(5));
  });

  it('reconnects after the server closes the stream, sending Last-Event-ID of the last frame', async () => {
    const h = setup();
    h.stream.start();
    await h.clock.settle();
    attemptAt(h.attempts, 0).open();
    await h.clock.settle();

    attemptAt(h.attempts, 0).send(notificationFrame(notification(nid(1))) + notificationFrame(notification(nid(2))));
    attemptAt(h.attempts, 0).end();
    await h.clock.settle();
    expect(lastStatus(h)).toBe('reconnecting');
    expect(h.attempts).toHaveLength(1);

    await h.clock.advance(999);
    expect(h.attempts).toHaveLength(1);
    await h.clock.advance(1);
    expect(h.attempts).toHaveLength(2);

    expect(attemptAt(h.attempts, 0).headers.get('Last-Event-ID')).toBeNull();
    expect(attemptAt(h.attempts, 1).headers.get('Last-Event-ID')).toBe(nid(2));
  });

  it('a replayed frame and a live frame with the same id reach onNotification once', async () => {
    const h = setup();
    h.stream.start();
    await h.clock.settle();
    attemptAt(h.attempts, 0).open();
    await h.clock.settle();

    const a = notification(nid(1));
    const b = notification(nid(2));
    const c = notification(nid(3));
    attemptAt(h.attempts, 0).send(notificationFrame(a) + notificationFrame(b));
    await h.clock.settle();
    attemptAt(h.attempts, 0).end();
    await h.clock.settle();

    await h.clock.advance(1000);
    attemptAt(h.attempts, 1).open();
    await h.clock.settle();
    attemptAt(h.attempts, 1).send(notificationFrame(b) + notificationFrame(c));
    await h.clock.settle();

    expect(h.received).toEqual([a, b, c]);
  });

  it('an id delivered earlier is dropped when it is replayed after newer ids arrived', async () => {
    const h = setup();
    h.stream.start();
    await h.clock.settle();
    attemptAt(h.attempts, 0).open();
    await h.clock.settle();

    const n1 = notification(nid(1));
    const n2 = notification(nid(2));
    const n3 = notification(nid(3));
    const n4 = notification(nid(4));
    attemptAt(h.attempts, 0).send(notificationFrame(n1) + notificationFrame(n2) + notificationFrame(n3));
    await h.clock.settle();
    attemptAt(h.attempts, 0).end();
    await h.clock.settle();

    await h.clock.advance(1000);
    attemptAt(h.attempts, 1).open();
    await h.clock.settle();
    // The replay resends the older nid(1) and nid(2), then a new nid(4).
    attemptAt(h.attempts, 1).send(notificationFrame(n1) + notificationFrame(n2) + notificationFrame(n4));
    await h.clock.settle();

    expect(h.received.map((n) => n.id)).toEqual([nid(1), nid(2), nid(3), nid(4)]);
  });

  it('backoff doubles from 1000 to 30000 and stays at 30000', async () => {
    const h = setup();
    const waits = [1000, 2000, 4000, 8000, 16000, 30000, 30000, 30000];
    h.stream.start();
    await h.clock.settle();
    attemptAt(h.attempts, 0).answer(503);
    await h.clock.settle();

    for (const wait of waits) {
      const failed = h.attempts.length;
      await h.clock.advance(wait - 1);
      expect(h.attempts, `no attempt before ${wait} ms`).toHaveLength(failed);
      await h.clock.advance(1);
      expect(h.attempts, `attempt after ${wait} ms`).toHaveLength(failed + 1);
      attemptAt(h.attempts, failed).answer(503);
      await h.clock.settle();
    }
  });

  it('backoff resets only after a connection stayed up 10 s', async () => {
    const h = setup();
    h.stream.start();
    await h.clock.settle();

    // Three immediate failures: waits 1000, 2000 and 4000.
    attemptAt(h.attempts, 0).answer(503);
    await h.clock.settle();
    await h.clock.advance(1000);
    attemptAt(h.attempts, 1).answer(503);
    await h.clock.settle();
    await h.clock.advance(2000);
    attemptAt(h.attempts, 2).answer(503);
    await h.clock.settle();
    await h.clock.advance(4000);
    expect(h.attempts).toHaveLength(4);

    // Up 9 s, then dropped: not stable, so the doubling continues at 8000.
    attemptAt(h.attempts, 3).open();
    await h.clock.settle();
    await h.clock.advance(9000);
    attemptAt(h.attempts, 3).end();
    await h.clock.settle();
    await h.clock.advance(7999);
    expect(h.attempts).toHaveLength(4);
    await h.clock.advance(1);
    expect(h.attempts).toHaveLength(5);

    // Up 10 s, then dropped: stable, so the backoff resets to 1000.
    attemptAt(h.attempts, 4).open();
    await h.clock.settle();
    await h.clock.advance(10000);
    attemptAt(h.attempts, 4).end();
    await h.clock.settle();
    await h.clock.advance(999);
    expect(h.attempts).toHaveLength(5);
    await h.clock.advance(1);
    expect(h.attempts).toHaveLength(6);
  });

  it('three immediate failures wait 1000, 2000 and 4000 (random fixed at 0.5 gives no jitter)', async () => {
    const h = setup();
    h.stream.start();
    await h.clock.settle();

    attemptAt(h.attempts, 0).fail();
    await h.clock.settle();
    await h.clock.advance(999);
    expect(h.attempts).toHaveLength(1);
    await h.clock.advance(1);
    expect(h.attempts).toHaveLength(2);

    attemptAt(h.attempts, 1).answer(503);
    await h.clock.settle();
    await h.clock.advance(1999);
    expect(h.attempts).toHaveLength(2);
    await h.clock.advance(1);
    expect(h.attempts).toHaveLength(3);

    attemptAt(h.attempts, 2).answer(503);
    await h.clock.settle();
    await h.clock.advance(3999);
    expect(h.attempts).toHaveLength(3);
    await h.clock.advance(1);
    expect(h.attempts).toHaveLength(4);
  });

  it('a 401 on connect calls onUnauthorized once and stops', async () => {
    const h = setup();
    h.stream.start();
    await h.clock.settle();
    attemptAt(h.attempts, 0).answer(401);
    await h.clock.settle();
    expect(h.unauthorized.count).toBe(1);

    await h.clock.advance(600000);
    expect(h.attempts).toHaveLength(1);
    expect(h.unauthorized.count).toBe(1);
  });

  it('a token past exp is not used: no fetch, onUnauthorized once', async () => {
    const h = setup(tokenExpiringAt(START_SEC + 60));
    h.stream.start();
    await h.clock.settle();
    attemptAt(h.attempts, 0).open();
    await h.clock.settle();
    attemptAt(h.attempts, 0).send(notificationFrame(notification(nid(1))));
    attemptAt(h.attempts, 0).end();
    await h.clock.settle();

    // The reconnect is due 1 s after the end, but the token expired 60 s after its issue.
    h.clock.jumpTo(START_MS + 61000);
    await h.clock.advance(1000);
    expect(h.attempts).toHaveLength(1);
    expect(h.unauthorized.count).toBe(1);

    await h.clock.advance(600000);
    expect(h.attempts).toHaveLength(1);
    expect(h.unauthorized.count).toBe(1);
  });

  it('a 429 sets too-many-streams and retries at 30000, not sooner', async () => {
    const h = setup();
    h.stream.start();
    await h.clock.settle();
    attemptAt(h.attempts, 0).answer(429, { 'Retry-After': '30' });
    await h.clock.settle();
    expect(lastStatus(h)).toBe('too-many-streams');

    await h.clock.advance(29999);
    expect(h.attempts).toHaveLength(1);
    await h.clock.advance(1);
    expect(h.attempts).toHaveLength(2);

    attemptAt(h.attempts, 1).answer(429, { 'Retry-After': '30' });
    await h.clock.settle();
    expect(lastStatus(h)).toBe('too-many-streams');
    await h.clock.advance(29999);
    expect(h.attempts).toHaveLength(2);
    await h.clock.advance(1);
    expect(h.attempts).toHaveLength(3);
  });

  it('a 503 goes to reconnecting with backoff', async () => {
    const h = setup();
    h.stream.start();
    await h.clock.settle();
    attemptAt(h.attempts, 0).answer(503);
    await h.clock.settle();
    expect(lastStatus(h)).toBe('reconnecting');

    await h.clock.advance(999);
    expect(h.attempts).toHaveLength(1);
    await h.clock.advance(1);
    expect(h.attempts).toHaveLength(2);
  });

  it('45 s with no bytes aborts the request and reconnects after 1000 ms even when the earlier failures had escalated the backoff (a ": ping" chunk resets the watchdog)', async () => {
    const h = setup();
    h.stream.start();
    await h.clock.settle();

    // Escalation: two failed connections, waits 1000 and 2000.
    attemptAt(h.attempts, 0).answer(503);
    await h.clock.settle();
    await h.clock.advance(1000);
    attemptAt(h.attempts, 1).answer(503);
    await h.clock.settle();
    await h.clock.advance(2000);
    expect(h.attempts).toHaveLength(3);

    // A connection that stays 45 s without bytes: aborted exactly at 45 s.
    attemptAt(h.attempts, 2).open();
    await h.clock.settle();
    await h.clock.advance(44999);
    expect(attemptAt(h.attempts, 2).aborted).toBe(false);
    await h.clock.advance(1);
    expect(attemptAt(h.attempts, 2).aborted).toBe(true);

    // It stayed up 45 s, so the backoff is reset: nothing at 999 ms, the new attempt at 1000 ms (not 4000).
    await h.clock.advance(999);
    expect(h.attempts).toHaveLength(3);
    await h.clock.advance(1);
    expect(h.attempts).toHaveLength(4);

    // A heartbeat at 30 s after open re-arms the watchdog: no abort at 45 s after open.
    attemptAt(h.attempts, 3).open();
    await h.clock.settle();
    await h.clock.advance(30000);
    attemptAt(h.attempts, 3).send(': ping\n\n');
    await h.clock.settle();
    await h.clock.advance(44999);
    expect(attemptAt(h.attempts, 3).aborted).toBe(false);
    await h.clock.advance(1);
    expect(attemptAt(h.attempts, 3).aborted).toBe(true);
  });

  it('a network failure or a read error after a 200 shows offline and a server error shows reconnecting', async () => {
    const h = setup();
    h.stream.start();
    await h.clock.settle();

    attemptAt(h.attempts, 0).fail();
    await h.clock.settle();
    expect(lastStatus(h)).toBe('offline');

    await h.clock.advance(1000);
    expect(h.attempts).toHaveLength(2);
    attemptAt(h.attempts, 1).answer(503);
    await h.clock.settle();
    expect(lastStatus(h)).toBe('reconnecting');

    await h.clock.advance(2000);
    expect(h.attempts).toHaveLength(3);
    attemptAt(h.attempts, 2).open();
    await h.clock.settle();
    attemptAt(h.attempts, 2).end();
    await h.clock.settle();
    expect(lastStatus(h)).toBe('reconnecting');

    // A read error after the 200: the body errors mid-stream, which is a network failure, so offline.
    const r = setup();
    r.stream.start();
    await r.clock.settle();
    attemptAt(r.attempts, 0).open();
    await r.clock.settle();
    attemptAt(r.attempts, 0).failBody();
    await r.clock.settle();
    expect(lastStatus(r)).toBe('offline');
  });

  it('a 400 on the stream drops Last-Event-ID and reconnects without it', async () => {
    const h = setup();
    h.stream.start();
    await h.clock.settle();
    attemptAt(h.attempts, 0).open();
    await h.clock.settle();

    attemptAt(h.attempts, 0).send(notificationFrame(notification(nid(1))));
    attemptAt(h.attempts, 0).end();
    await h.clock.settle();
    await h.clock.advance(1000);
    expect(h.attempts).toHaveLength(2);
    expect(attemptAt(h.attempts, 1).headers.get('Last-Event-ID')).toBe(nid(1));

    // The server rejects the Last-Event-ID with 400. The wait for this failure is 2000 ms: the clean end
    // of attempt 0 already used the first step (1000 ms) and doubled the delay. Nothing happens before it.
    attemptAt(h.attempts, 1).answer(400);
    await h.clock.settle();
    expect(h.attempts).toHaveLength(2);
    await h.clock.advance(1999);
    expect(h.attempts).toHaveLength(2);
    await h.clock.advance(1);
    expect(h.attempts).toHaveLength(3);
    expect(attemptAt(h.attempts, 2).headers.get('Last-Event-ID')).toBeNull();
  });

  it('a frame id that is not a notification id is not used as Last-Event-ID', async () => {
    const h = setup();
    h.stream.start();
    await h.clock.settle();
    attemptAt(h.attempts, 0).open();
    await h.clock.settle();

    const good = notification(nid(1));
    const odd = notification(nid(2));
    const empty = notification(nid(3));
    attemptAt(h.attempts, 0).send(
      frame(nid(1), JSON.stringify(good)) + frame('bad id!', JSON.stringify(odd)) + frame('', JSON.stringify(empty)),
    );
    await h.clock.settle();
    expect(h.received.map((n) => n.id)).toEqual([nid(1), nid(2), nid(3)]);
    attemptAt(h.attempts, 0).end();
    await h.clock.settle();
    await h.clock.advance(1000);
    expect(h.attempts).toHaveLength(2);
    expect(attemptAt(h.attempts, 1).headers.get('Last-Event-ID')).toBe(nid(1));

    // Only invalid ids seen: the reconnect sends no Last-Event-ID at all.
    const k = setup();
    k.stream.start();
    await k.clock.settle();
    attemptAt(k.attempts, 0).open();
    await k.clock.settle();
    attemptAt(k.attempts, 0).send(
      frame('bad id!', JSON.stringify(notification(nid(4)))) + frame('', JSON.stringify(notification(nid(5)))),
    );
    await k.clock.settle();
    attemptAt(k.attempts, 0).end();
    await k.clock.settle();
    await k.clock.advance(1000);
    expect(k.attempts).toHaveLength(2);
    expect(attemptAt(k.attempts, 1).headers.get('Last-Event-ID')).toBeNull();
  });

  it('stop aborts the request and clears the timers, and no status is emitted after stop', async () => {
    // A live request: stop aborts it and clears the watchdog.
    const live = setup();
    live.stream.start();
    await live.clock.settle();
    attemptAt(live.attempts, 0).open();
    await live.clock.settle();
    attemptAt(live.attempts, 0).send(notificationFrame(notification(nid(1))));
    await live.clock.settle();
    expect(live.clock.pending()).toBeGreaterThan(0);

    const liveStatusCount = live.statuses.length;
    live.stream.stop();
    await live.clock.settle();
    expect(attemptAt(live.attempts, 0).aborted).toBe(true);
    expect(live.clock.pending()).toBe(0);
    await live.clock.advance(120000);
    expect(live.statuses).toHaveLength(liveStatusCount);
    expect(live.attempts).toHaveLength(1);

    // A backoff wait: stop clears the reconnect timer, so nothing is opened later.
    const waiting = setup();
    waiting.stream.start();
    await waiting.clock.settle();
    attemptAt(waiting.attempts, 0).answer(503);
    await waiting.clock.settle();
    expect(waiting.clock.pending()).toBeGreaterThan(0);

    const waitingStatusCount = waiting.statuses.length;
    waiting.stream.stop();
    await waiting.clock.settle();
    expect(waiting.clock.pending()).toBe(0);
    await waiting.clock.advance(120000);
    expect(waiting.statuses).toHaveLength(waitingStatusCount);
    expect(waiting.attempts).toHaveLength(1);
  });

  it('stop called from a status callback starts no request and leaves no timer', async () => {
    // First run: stop() on the first 'connecting' status, before any request is made.
    const a = setup(undefined, { stopOnStatus: 'connecting' });
    a.stream.start();
    await a.clock.settle();
    expect(a.attempts).toHaveLength(0);
    expect(a.clock.pending()).toBe(0);
    const aStatuses = a.statuses.length;
    await a.clock.advance(120000);
    expect(a.attempts).toHaveLength(0);
    expect(a.statuses).toHaveLength(aStatuses);
    expect(a.received).toEqual([]);

    // Second run: stop() on the first 'reconnecting' status, after a 503.
    const b = setup(undefined, { stopOnStatus: 'reconnecting' });
    b.stream.start();
    await b.clock.settle();
    attemptAt(b.attempts, 0).answer(503);
    await b.clock.settle();
    expect(lastStatus(b)).toBe('reconnecting');
    expect(b.clock.pending()).toBe(0);
    const bStatuses = b.statuses.length;
    await b.clock.advance(120000);
    expect(b.attempts).toHaveLength(1);
    expect(b.statuses).toHaveLength(bStatuses);
  });

  it('a consumer callback that throws or returns a rejected promise does not stop the stream, its connection, or raise an unhandled rejection', async () => {
    const proc = (globalThis as unknown as { process: NodeProcessLike }).process;
    const unhandled: unknown[] = [];
    const onUnhandled = (reason: unknown): void => {
      unhandled.push(reason);
    };
    proc.on('unhandledRejection', onUnhandled);
    try {
      for (const mode of FAIL_MODES) {
        // onStatus fails on the first 'live': the same connection keeps delivering, no reconnect, no new fetch.
        const s = setup(undefined, { failOnce: { mode, status: 'live' } });
        s.stream.start();
        await s.clock.settle();
        attemptAt(s.attempts, 0).open();
        await s.clock.settle();
        expect(lastStatus(s), mode).toBe('live');
        await s.clock.advance(1000);
        expect(s.attempts, mode).toHaveLength(1);
        const afterStatus = notification(nid(1));
        attemptAt(s.attempts, 0).send(notificationFrame(afterStatus));
        await s.clock.settle();
        expect(s.received, mode).toEqual([afterStatus]);
        expect(s.attempts, mode).toHaveLength(1);

        // onNotification fails on the first frame: the next frame on the same attempt is still delivered.
        const t = setup(undefined, { failOnce: { mode, notification: true } });
        t.stream.start();
        await t.clock.settle();
        attemptAt(t.attempts, 0).open();
        await t.clock.settle();
        attemptAt(t.attempts, 0).send(notificationFrame(notification(nid(2))));
        await t.clock.settle();
        const afterNotification = notification(nid(3));
        attemptAt(t.attempts, 0).send(notificationFrame(afterNotification));
        await t.clock.settle();
        expect(t.received, mode).toEqual([afterNotification]);
        expect(t.attempts, mode).toHaveLength(1);

        // The stream then ends: the reconnect sends the id of the last frame, nid(3).
        attemptAt(t.attempts, 0).end();
        await t.clock.settle();
        await t.clock.advance(1000);
        expect(t.attempts, mode).toHaveLength(2);
        expect(attemptAt(t.attempts, 1).headers.get('Last-Event-ID'), mode).toBe(nid(3));

        // onUnauthorized fails: the 401 still ends the session, with no retry timer.
        const u = setup(undefined, { failOnce: { mode, unauthorized: true } });
        u.stream.start();
        await u.clock.settle();
        attemptAt(u.attempts, 0).answer(401);
        await u.clock.settle();
        expect(u.unauthorized.count, mode).toBe(1);
        await u.clock.advance(600000);
        expect(u.attempts, mode).toHaveLength(1);
        expect(u.clock.pending(), mode).toBe(0);
        expect(u.unauthorized.count, mode).toBe(1);
      }

      await yieldToHost();
      expect(unhandled).toEqual([]);
    } finally {
      proc.off('unhandledRejection', onUnhandled);
    }
  });

  it('start twice opens one request', async () => {
    const h = setup();
    h.stream.start();
    h.stream.start();
    await h.clock.settle();
    expect(h.attempts).toHaveLength(1);

    attemptAt(h.attempts, 0).open();
    await h.clock.settle();
    h.stream.start();
    await h.clock.settle();
    expect(h.attempts).toHaveLength(1);
  });

  // W1: a state frame goes to onStateChange and never becomes a notification
  it('W1: a state frame goes to onStateChange and never becomes a notification', async () => {
    const h = setup();
    h.stream.start();
    await h.clock.settle();
    attemptAt(h.attempts, 0).open();
    await h.clock.settle();
    attemptAt(h.attempts, 0).send('event: state\ndata: {"kind":"state","application_id":"app-1","job_id":"job-1","status":"withdrawn"}\n\n');
    await h.clock.settle();
    expect(h.stateSignals).toHaveLength(1);
    expect(h.stateSignals[0]).toEqual({ kind: 'state', application_id: 'app-1', job_id: 'job-1', status: 'withdrawn' });
    expect(h.received).toEqual([]);
    expect(lastStatus(h)).toBe('live');
  });

  // W2: a state frame does not move Last-Event-ID
  it('W2: a state frame does not move Last-Event-ID', async () => {
    const h = setup();
    h.stream.start();
    await h.clock.settle();
    attemptAt(h.attempts, 0).open();
    await h.clock.settle();
    // A notification frame sets Last-Event-ID
    attemptAt(h.attempts, 0).send(notificationFrame(notification(nid(1))));
    await h.clock.settle();
    expect(h.received).toHaveLength(1);
    // A state frame has no id and must not change Last-Event-ID
    attemptAt(h.attempts, 0).send('event: state\ndata: {"kind":"state","application_id":"app-1","job_id":"job-1","status":"withdrawn"}\n\n');
    await h.clock.settle();
    expect(h.stateSignals).toHaveLength(1);
    // End and reconnect: Last-Event-ID is still nid(1), not the state frame (which has none)
    attemptAt(h.attempts, 0).end();
    await h.clock.settle();
    await h.clock.advance(1000);
    expect(h.attempts).toHaveLength(2);
    expect(attemptAt(h.attempts, 1).headers.get('Last-Event-ID')).toBe(nid(1));
  });

  // W7: a state frame calls onStateChange with its application_id and does not move lastEventId
  it('W7: a state frame calls onStateChange with its application_id and does not move lastEventId', async () => {
    const h = setup();
    h.stream.start();
    await h.clock.settle();
    attemptAt(h.attempts, 0).open();
    await h.clock.settle();
    // Two identical state frames: both delivered to onStateChange, no notification
    attemptAt(h.attempts, 0).send('event: state\ndata: {"kind":"state","application_id":"app-1","job_id":"job-1","status":"withdrawn"}\n\n');
    attemptAt(h.attempts, 0).send('event: state\ndata: {"kind":"state","application_id":"app-1","job_id":"job-1","status":"withdrawn"}\n\n');
    await h.clock.settle();
    expect(h.stateSignals).toHaveLength(2);
    expect(h.stateSignals[0]).toEqual({ kind: 'state', application_id: 'app-1', job_id: 'job-1', status: 'withdrawn' });
    expect(h.stateSignals[1]).toEqual({ kind: 'state', application_id: 'app-1', job_id: 'job-1', status: 'withdrawn' });
    expect(h.received).toEqual([]);
    // Last-Event-ID is null: no notification frame was ever seen
    expect(h.attempts[0]?.headers.get('Last-Event-ID')).toBeNull();
  });
});
