// @vitest-environment jsdom
import { describe, it, expect, vi, beforeEach, afterEach } from 'vitest';
import { renderHook, act, waitFor, cleanup } from '@testing-library/react';
import { useLiveNotifications } from '../src/state/useLiveNotifications';
import type { Api } from '../src/lib/api';
import type { AppNotification, NotificationPage } from '../src/lib/types';
import type { StreamStatus } from '../src/lib/stream';

// What the hook hands to createLiveStream; the tests push frames through these callbacks.
interface CapturedDeps {
  url: string;
  getToken: () => string | null;
  fetchFn: (input: RequestInfo | URL, init?: RequestInit) => Promise<Response>;
  onNotification: (n: AppNotification) => void;
  onStatus: (s: StreamStatus) => void;
  onUnauthorized: () => void;
}

interface FakeStream {
  deps: CapturedDeps;
  start: () => void;
  stop: () => void;
}

// The stream module is replaced. Every start and stop is logged in order; `open` holds the ids of
// the streams that are open right now, so a stop of a stream that never started cannot go negative.
const fake = vi.hoisted(() => {
  const events: string[] = [];
  const open = new Set<number>();
  const streams: Array<{ deps: unknown; start: () => void; stop: () => void }> = [];
  return {
    events,
    open,
    streams,
    create(deps: unknown) {
      const id = streams.length;
      const stream = {
        deps,
        start: () => {
          events.push('start');
          open.add(id);
        },
        stop: () => {
          events.push('stop');
          open.delete(id);
        },
      };
      streams.push(stream);
      return stream;
    },
    reset() {
      events.length = 0;
      open.clear();
      streams.length = 0;
    },
  };
});

vi.mock('../src/lib/stream', () => ({
  createLiveStream: (deps: unknown) => fake.create(deps),
}));

const ID_0001 = '20261201T120000000Z_11111111-1111-4111-8111-111111111111';
const ID_0002 = '20261201T120100000Z_22222222-2222-4222-8222-222222222222';
const ID_0003 = '20261201T120200000Z_33333333-3333-4333-8333-333333333333';
const ID_0004 = '20261201T120300000Z_44444444-4444-4444-8444-444444444444';

const RECIPIENT = '44444444-4444-4444-8444-444444444444';
const ACTOR = '55555555-5555-4555-8555-555555555555';
const APPLICATION = '66666666-6666-4666-8666-666666666666';
const JOB = '77777777-7777-4777-8777-777777777777';

function note(id: string, over: Partial<AppNotification> = {}): AppNotification {
  return {
    id,
    type: 'application.submitted',
    recipient_id: RECIPIENT,
    actor_id: ACTOR,
    actor_name: 'Ana',
    application_id: APPLICATION,
    job_id: JOB,
    created_at: '2026-12-01T12:00:00Z',
    read_at: null,
    emailed_at: null,
    ...over,
  };
}

function page(items: AppNotification[], next_cursor: string | null = null): NotificationPage {
  return { items, next_cursor };
}

// A promise the test resolves by hand, to keep a request pending for as long as it needs.
function deferred<T>() {
  let resolve!: (value: T) => void;
  const promise = new Promise<T>((r) => {
    resolve = r;
  });
  return { promise, resolve };
}

function fakeApi() {
  const listNotifications = vi.fn<(opts: { limit?: number; cursor?: string | null }) => Promise<NotificationPage>>();
  const markRead = vi.fn<(id: string) => Promise<AppNotification>>();
  const api = { listNotifications, markRead } as unknown as Api;
  return { api, listNotifications, markRead };
}

function startCount(): number {
  return fake.events.filter((e) => e === 'start').length;
}

function streamAt(index: number): FakeStream {
  const stream = fake.streams[index] as unknown as FakeStream | undefined;
  if (stream === undefined) throw new Error(`no stream at index ${index}`);
  return stream;
}

beforeEach(() => {
  fake.reset();
});

afterEach(() => {
  cleanup();
});

describe('useLiveNotifications', () => {
  it('starts the stream and loads the first inbox page in parallel', async () => {
    const { api, listNotifications } = fakeApi();
    const first = deferred<NotificationPage>();
    listNotifications.mockReturnValueOnce(first.promise);
    const onUnauthorized = vi.fn();
    // An injected fetch that records its receiver (this) and its arguments.
    const injectedCalls: Array<{ receiver: unknown; args: unknown[] }> = [];
    const injected = function (this: unknown, ...args: unknown[]): Promise<Response> {
      injectedCalls.push({ receiver: this, args });
      return Promise.resolve(new Response('', { status: 200 }));
    };

    const { result } = renderHook(() =>
      useLiveNotifications({ token: 'token-a', api, onUnauthorized, fetchFn: injected as typeof fetch }),
    );

    // The page is still pending and the stream is already started.
    expect(listNotifications).toHaveBeenCalledTimes(1);
    expect(listNotifications).toHaveBeenCalledWith(expect.objectContaining({ limit: 20 }));
    expect(startCount()).toBe(1);

    await act(async () => {
      first.resolve(page([note(ID_0002), note(ID_0001)], 'cursor-1'));
    });

    expect(result.current.state.order).toEqual([ID_0002, ID_0001]);
    expect(result.current.state.loaded).toBe(true);
    expect(startCount()).toBe(1);

    // The stream's fetch calls the injected function as a plain call (no receiver) with the same arguments.
    const injectedResponse = await streamAt(0).deps.fetchFn('/x', {});
    expect(injectedResponse.status).toBe(200);
    expect(injectedCalls).toHaveLength(1);
    expect(injectedCalls[0]?.receiver).toBeUndefined();
    expect(injectedCalls[0]?.args).toEqual(['/x', {}]);

    // Without an injected fetch, the stream's fetch uses the current globalThis.fetch, late-bound, as a plain call.
    cleanup();
    fake.reset();
    listNotifications.mockResolvedValueOnce(page([]));
    renderHook(() => useLiveNotifications({ token: 'token-a', api, onUnauthorized }));
    await act(async () => {});
    const globalCalls: Array<{ receiver: unknown; args: unknown[] }> = [];
    vi.stubGlobal('fetch', function (this: unknown, ...args: unknown[]): Promise<Response> {
      globalCalls.push({ receiver: this, args });
      return Promise.resolve(new Response('', { status: 200 }));
    });
    try {
      const lateResponse = await streamAt(0).deps.fetchFn('/y', {});
      expect(lateResponse.status).toBe(200);
      expect(globalCalls).toHaveLength(1);
      expect(globalCalls[0]?.receiver).toBeUndefined();
      expect(globalCalls[0]?.args).toEqual(['/y', {}]);
    } finally {
      vi.unstubAllGlobals();
    }
  });

  it('a failed first page does not stop the stream', async () => {
    const { api, listNotifications } = fakeApi();
    listNotifications.mockRejectedValueOnce(new Error('network down'));
    const onUnauthorized = vi.fn();

    const { result } = renderHook(() => useLiveNotifications({ token: 'token-a', api, onUnauthorized }));
    await act(async () => {});

    expect(startCount()).toBe(1);
    expect(fake.open.size).toBe(1);

    act(() => {
      streamAt(0).deps.onNotification(note(ID_0002));
    });

    expect(result.current.state.order).toEqual([ID_0002]);
    expect(fake.events.filter((e) => e === 'stop')).toHaveLength(0);
  });

  it('unmount stops the stream', async () => {
    const { api, listNotifications } = fakeApi();
    listNotifications.mockResolvedValue(page([]));
    const onUnauthorized = vi.fn();

    const { unmount } = renderHook(() => useLiveNotifications({ token: 'token-a', api, onUnauthorized }));
    await act(async () => {});
    expect(fake.open.size).toBe(1);

    unmount();

    expect(fake.events).toEqual(['start', 'stop']);
    expect(fake.open.size).toBe(0);
  });

  it('a token that becomes null (logout) stops the stream and ignores the answer of a pending inbox request', async () => {
    const { api, listNotifications } = fakeApi();
    listNotifications.mockResolvedValueOnce(page([note(ID_0002)], 'cursor-1'));
    const onUnauthorized = vi.fn();

    const { result, rerender } = renderHook(
      ({ token }: { token: string | null }) => useLiveNotifications({ token, api, onUnauthorized }),
      { initialProps: { token: 'token-a' as string | null } },
    );
    await act(async () => {});
    expect(startCount()).toBe(1);
    // The callback the hook gave the stream, kept to call it after logout.
    const onNotificationOfStream = streamAt(0).deps.onNotification;

    // A second page is in flight when the user logs out.
    const pending = deferred<NotificationPage>();
    listNotifications.mockReturnValueOnce(pending.promise);
    act(() => {
      void result.current.loadMore();
    });
    expect(listNotifications).toHaveBeenLastCalledWith(expect.objectContaining({ cursor: 'cursor-1' }));

    rerender({ token: null });

    expect(fake.events.filter((e) => e === 'stop')).toHaveLength(1);
    expect(fake.open.size).toBe(0);

    // The late answer must not change the state after logout.
    await act(async () => {
      pending.resolve(page([note(ID_0003)], null));
    });

    expect(result.current.state.order).toEqual([ID_0002]);
    expect(result.current.state.order).not.toContain(ID_0003);

    // A late frame after logout reaches the captured callback and changes neither the state nor the toasts.
    act(() => {
      onNotificationOfStream(note(ID_0004));
    });
    expect(result.current.state.order).toEqual([ID_0002]);
    expect(result.current.toasts).toEqual([]);

    // A late answer to the FIRST page after logout is ignored too: the state stays the initial one.
    cleanup();
    fake.reset();
    const firstPage = deferred<NotificationPage>();
    listNotifications.mockReturnValueOnce(firstPage.promise);
    const second = renderHook(
      ({ token }: { token: string | null }) => useLiveNotifications({ token, api, onUnauthorized }),
      { initialProps: { token: 'token-a' as string | null } },
    );
    expect(startCount()).toBe(1);

    second.rerender({ token: null });
    expect(fake.open.size).toBe(0);

    await act(async () => {
      firstPage.resolve(page([note(ID_0002)], 'cursor-1'));
    });

    expect(second.result.current.state.order).toEqual([]);
    expect(second.result.current.state.loaded).toBe(false);
    expect(second.result.current.toasts).toEqual([]);
  });

  it('React.StrictMode leaves exactly one started and one stopped-then-started stream', async () => {
    const { api, listNotifications } = fakeApi();
    listNotifications.mockResolvedValue(page([note(ID_0002)]));
    const onUnauthorized = vi.fn();

    // A root-level StrictMode: React double-invokes the effects on mount.
    renderHook(() => useLiveNotifications({ token: 'token-a', api, onUnauthorized }), {
      reactStrictMode: true,
    });
    await act(async () => {});

    expect(fake.events).toEqual(['start', 'stop', 'start']);
    expect(fake.open.size).toBe(1);
  });

  it('a live notification adds a toast with "New application from Ana" and one with "Someone" when actor_name is null', async () => {
    const { api, listNotifications } = fakeApi();
    listNotifications.mockResolvedValue(page([]));
    const onUnauthorized = vi.fn();

    const { result } = renderHook(() => useLiveNotifications({ token: 'token-a', api, onUnauthorized }));
    await act(async () => {});

    const stream = streamAt(0);
    act(() => {
      stream.deps.onNotification(note(ID_0002, { actor_name: 'Ana' }));
    });
    act(() => {
      stream.deps.onNotification(note(ID_0003, { actor_name: null }));
    });

    const texts = result.current.toasts.map((t) => t.text).sort();
    expect(texts).toEqual(['New application from Ana', 'New application from Someone']);
    expect(result.current.state.order).toEqual([ID_0003, ID_0002]);
    expect(result.current.state.unread).toBe(2);
  });

  it('markRead calls the API and updates unread', async () => {
    const { api, listNotifications, markRead } = fakeApi();
    listNotifications.mockResolvedValue(page([note(ID_0002), note(ID_0001)]));
    const onUnauthorized = vi.fn();

    const { result } = renderHook(() => useLiveNotifications({ token: 'token-a', api, onUnauthorized }));
    await waitFor(() => expect(result.current.state.unread).toBe(2));

    const readAt = '2026-12-01T12:10:00Z';
    markRead.mockResolvedValueOnce(note(ID_0002, { read_at: readAt }));

    await act(async () => {
      await result.current.markRead(ID_0002);
    });

    expect(markRead).toHaveBeenCalledWith(ID_0002);
    expect(result.current.state.unread).toBe(1);
    expect(result.current.state.byId[ID_0002]?.read_at).toBe(readAt);
  });

  it('a null token starts nothing', async () => {
    const { api, listNotifications } = fakeApi();
    listNotifications.mockResolvedValue(page([]));
    const onUnauthorized = vi.fn();

    renderHook(() => useLiveNotifications({ token: null, api, onUnauthorized }));
    await act(async () => {});

    expect(fake.events).toEqual([]);
    expect(fake.streams.length).toBe(0);
  });

  it('a live accepted or rejected notification toasts with its own wording', async () => {
    const { api, listNotifications } = fakeApi();
    listNotifications.mockResolvedValue(page([]));
    const onUnauthorized = vi.fn();

    const { result } = renderHook(() => useLiveNotifications({ token: 'token-a', api, onUnauthorized }));
    await act(async () => {});

    const stream = streamAt(0);
    act(() => {
      stream.deps.onNotification(note(ID_0002, { type: 'application.accepted', actor_name: 'Ana' }));
    });
    act(() => {
      stream.deps.onNotification(note(ID_0003, { type: 'application.rejected', actor_name: null }));
    });

    const texts = result.current.toasts.map((t) => t.text).sort();
    expect(texts).toEqual(['Application accepted by Ana', 'Application rejected by Someone']);
  });

  it('the stream receives the injected timers', async () => {
    const { api, listNotifications } = fakeApi();
    listNotifications.mockResolvedValue(page([]));
    const onUnauthorized = vi.fn();
    const timers = {
      now: vi.fn(() => 1234),
      setTimer: vi.fn<(fn: () => void, ms: number) => unknown>(() => 'handle-1'),
      clearTimer: vi.fn<(handle: unknown) => void>(),
    };

    const { rerender, unmount } = renderHook(
      ({ t }: { t: typeof timers }) => useLiveNotifications({ token: 'token-a', api, onUnauthorized, timers: t }),
      { initialProps: { t: timers } },
    );
    await act(async () => {});

    // The stream's clock and timers are the injected ones, called with the same arguments.
    const deps = streamAt(0).deps as unknown as {
      now: () => number;
      setTimer: (fn: () => void, ms: number) => unknown;
      clearTimer: (handle: unknown) => void;
    };
    expect(deps.now()).toBe(1234);
    const callback = (): void => undefined;
    expect(deps.setTimer(callback, 5000)).toBe('handle-1');
    expect(timers.setTimer).toHaveBeenCalledWith(callback, 5000);
    deps.clearTimer('handle-1');
    expect(timers.clearTimer).toHaveBeenCalledWith('handle-1');

    // A new timers object does not restart the stream; the stream reads the current one.
    const next = {
      now: vi.fn(() => 9999),
      setTimer: vi.fn<(fn: () => void, ms: number) => unknown>(() => 'handle-2'),
      clearTimer: vi.fn<(handle: unknown) => void>(),
    };
    rerender({ t: next });
    expect(fake.events).toEqual(['start']);
    expect(deps.now()).toBe(9999);

    unmount();
    expect(fake.events).toEqual(['start', 'stop']);
  });

  it('the first live of a session with no interruption requests nothing extra', async () => {
    const { api, listNotifications } = fakeApi();
    listNotifications.mockResolvedValueOnce(page([note(ID_0002)]));
    const onUnauthorized = vi.fn();

    const { result } = renderHook(() => useLiveNotifications({ token: 'token-a', api, onUnauthorized }));
    await act(async () => {});

    act(() => {
      streamAt(0).deps.onStatus('live');
    });
    await act(async () => {});

    expect(result.current.status).toBe('live');
    expect(listNotifications).toHaveBeenCalledTimes(1);
    expect(result.current.state.order).toEqual([ID_0002]);
  });

  it.each(['reconnecting', 'offline', 'too-many-streams'] as const)(
    'a live after %s reloads the first page once, adds the recovered items without a toast, and asks nothing more on a second live',
    async (interruption) => {
      const { api, listNotifications } = fakeApi();
      listNotifications.mockResolvedValueOnce(page([note(ID_0002)], 'cursor-1'));
      const onUnauthorized = vi.fn();

      const { result } = renderHook(() => useLiveNotifications({ token: 'token-a', api, onUnauthorized }));
      await act(async () => {});
      expect(result.current.state.order).toEqual([ID_0002]);

      listNotifications.mockResolvedValueOnce(page([note(ID_0003), note(ID_0002)], 'cursor-2'));
      act(() => {
        streamAt(0).deps.onStatus(interruption);
      });
      act(() => {
        streamAt(0).deps.onStatus('live');
      });
      await act(async () => {});

      expect(listNotifications).toHaveBeenCalledTimes(2);
      expect(listNotifications).toHaveBeenLastCalledWith({ limit: 20 });
      expect(result.current.status).toBe('live');
      expect(result.current.state.order).toEqual([ID_0003, ID_0002]);
      expect(result.current.toasts).toEqual([]);

      // A second live without a new interruption asks nothing.
      act(() => {
        streamAt(0).deps.onStatus('live');
      });
      await act(async () => {});
      expect(listNotifications).toHaveBeenCalledTimes(2);
    },
  );

  it('a failed reload is swallowed, the stream keeps running, and the next interruption and live tries again', async () => {
    const { api, listNotifications } = fakeApi();
    listNotifications.mockResolvedValueOnce(page([note(ID_0002)], 'cursor-1'));
    const onUnauthorized = vi.fn();

    const { result } = renderHook(() => useLiveNotifications({ token: 'token-a', api, onUnauthorized }));
    await act(async () => {});

    listNotifications.mockRejectedValueOnce(new Error('network down'));
    act(() => {
      streamAt(0).deps.onStatus('reconnecting');
    });
    act(() => {
      streamAt(0).deps.onStatus('live');
    });
    await act(async () => {});

    expect(listNotifications).toHaveBeenCalledTimes(2);
    expect(fake.events.filter((e) => e === 'stop')).toHaveLength(0);
    expect(fake.open.size).toBe(1);
    expect(result.current.state.order).toEqual([ID_0002]);

    listNotifications.mockResolvedValueOnce(page([note(ID_0003), note(ID_0002)]));
    act(() => {
      streamAt(0).deps.onStatus('offline');
    });
    act(() => {
      streamAt(0).deps.onStatus('live');
    });
    await act(async () => {});

    expect(listNotifications).toHaveBeenCalledTimes(3);
    expect(result.current.state.order).toEqual([ID_0003, ID_0002]);
  });

  it('an answer of a reload from an ended session (token change) is ignored', async () => {
    const { api, listNotifications } = fakeApi();
    listNotifications.mockResolvedValueOnce(page([note(ID_0002)], 'cursor-1'));
    const pending = deferred<NotificationPage>();
    listNotifications.mockReturnValueOnce(pending.promise);
    listNotifications.mockResolvedValueOnce(page([]));
    const onUnauthorized = vi.fn();

    const { result, rerender } = renderHook(
      ({ token }: { token: string }) => useLiveNotifications({ token, api, onUnauthorized }),
      { initialProps: { token: 'token-a' } },
    );
    await act(async () => {});

    act(() => {
      streamAt(0).deps.onStatus('reconnecting');
    });
    act(() => {
      streamAt(0).deps.onStatus('live');
    });
    expect(listNotifications).toHaveBeenCalledTimes(2);

    // The session ends while the reload is in flight; the new session loads its own first page.
    rerender({ token: 'token-b' });
    await act(async () => {});
    expect(result.current.state.order).toEqual([ID_0002]);

    await act(async () => {
      pending.resolve(page([note(ID_0003)]));
    });

    expect(result.current.state.order).toEqual([ID_0002]);
    expect(result.current.state.order).not.toContain(ID_0003);
    expect(result.current.toasts).toEqual([]);
  });

  it('a replayed frame for an item the interruption reload already loaded adds no toast', async () => {
    const { api, listNotifications } = fakeApi();
    listNotifications.mockResolvedValueOnce(page([note(ID_0002)], 'cursor-1'));
    const onUnauthorized = vi.fn();

    const { result } = renderHook(() => useLiveNotifications({ token: 'token-a', api, onUnauthorized }));
    await act(async () => {});
    expect(result.current.state.order).toEqual([ID_0002]);

    // The interruption reload brings X (ID_0003) into the list, without a toast.
    listNotifications.mockResolvedValueOnce(page([note(ID_0003), note(ID_0002)], 'cursor-2'));
    act(() => {
      streamAt(0).deps.onStatus('reconnecting');
    });
    act(() => {
      streamAt(0).deps.onStatus('live');
    });
    await act(async () => {});
    expect(result.current.state.order).toEqual([ID_0003, ID_0002]);
    expect(result.current.toasts).toEqual([]);

    // The stream replays X (Last-Event-ID): the list keeps X once and no toast is added for it.
    act(() => {
      streamAt(0).deps.onNotification(note(ID_0003));
    });
    expect(result.current.state.order).toEqual([ID_0003, ID_0002]);
    expect(result.current.toasts).toEqual([]);

    // A frame with a new id Y after that still toasts.
    act(() => {
      streamAt(0).deps.onNotification(note(ID_0004));
    });
    expect(result.current.state.order).toEqual([ID_0004, ID_0003, ID_0002]);
    expect(result.current.toasts.map((t) => t.id)).toEqual([ID_0004]);
  });

  // W4: live: a reconnect asks for a reload of everything (onApplicationChanged with null)
  it('W4: a reconnect asks for a reload of everything (onApplicationChanged with null)', async () => {
    const { api, listNotifications } = fakeApi();
    listNotifications.mockResolvedValue(page([]));
    const onApplicationChanged = vi.fn();
    const onUnauthorized = vi.fn();

    const { result } = renderHook(() =>
      useLiveNotifications({ token: 'token-a', api, onUnauthorized, onApplicationChanged }),
    );
    await act(async () => {});

    // The stream comes up, drops, and comes back: on the way back the hook asks for a reload of everything.
    const deps = streamAt(0).deps as unknown as { onStatus: (s: 'live' | 'reconnecting') => void };
    act(() => deps.onStatus('live'));
    act(() => deps.onStatus('reconnecting'));
    act(() => deps.onStatus('live'));

    expect(onApplicationChanged).toHaveBeenCalledWith(null);
    expect(result.current.status).toBe('live');
  });
});
