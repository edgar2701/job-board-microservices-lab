// @vitest-environment jsdom
import { it, expect, vi, beforeEach, afterEach, type Mock } from 'vitest';
import { render, screen, act, cleanup } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import App from '../src/App';
import { ApiError, type Api, type ApiDeps } from '../src/lib/api';
import type { Role } from '../src/lib/types';
import type { StreamStatus } from '../src/lib/stream';

// The live stream is replaced: no stream and no network. The test picks the status it reports.
const live = vi.hoisted(() => ({ status: 'live' as StreamStatus }));

vi.mock('../src/state/useLiveNotifications', () => ({
  useLiveNotifications: () => ({
    state: { byId: {}, order: [], unread: 0, nextCursor: null, loaded: true },
    status: live.status,
    toasts: [],
    dismissToast: () => undefined,
    markRead: async () => undefined,
    loadMore: async () => undefined,
  }),
}));

afterEach(cleanup);
// Storage spies made by the storage tests are put back after each test.
afterEach(() => {
  vi.restoreAllMocks();
});
beforeEach(() => {
  sessionStorage.clear();
  live.status = 'live';
});

const NOW = Date.UTC(2026, 11, 2);

function b64url(text: string): string {
  return btoa(text).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

// Three base64url parts; the payload carries sub, role and exp in seconds, far from the fake now.
function fakeJwt(sub: string, role: Role, exp: number = Math.floor(NOW / 1000) + 30 * 86_400): string {
  return [b64url('{"alg":"HS256","typ":"JWT"}'), b64url(JSON.stringify({ sub, role, exp })), 'not-checked'].join('.');
}

// Manual clock: nothing fires until advance() is called.
function fakeClock() {
  let current = NOW;
  let nextHandle = 1;
  const pending = new Map<number, { at: number; fn: () => void }>();
  return {
    now: () => current,
    setTimer(fn: () => void, ms: number): unknown {
      const handle = nextHandle;
      nextHandle += 1;
      pending.set(handle, { at: current + ms, fn });
      return handle;
    },
    clearTimer(handle: unknown): void {
      pending.delete(handle as number);
    },
    advance(ms: number): void {
      const target = current + ms;
      for (;;) {
        let next: [number, { at: number; fn: () => void }] | undefined;
        for (const entry of pending) {
          if (entry[1].at <= target && (next === undefined || entry[1].at < next[1].at)) next = entry;
        }
        if (next === undefined) break;
        pending.delete(next[0]);
        current = next[1].at;
        next[1].fn();
      }
      current = target;
    },
  };
}

type FakeApi = { [K in keyof Api]: Mock<Api[K]> };

function fakeApi(): FakeApi {
  return {
    register: vi.fn<Api['register']>(async (_email, _password, role) => ({
      id: 'u-new',
      email: 'new@example.com',
      role,
    })),
    login: vi.fn<Api['login']>(async () => ({ access_token: fakeJwt('u-candidate', 'candidate'), expires_in: 3600 })),
    listJobs: vi.fn<Api['listJobs']>(async () => ({ items: [], next_cursor: null })),
    getJob: vi.fn<Api['getJob']>(async () => {
      throw new Error('not used');
    }),
    search: vi.fn<Api['search']>(async () => ({ items: [], limit: 10, offset: 0 })),
    apply: vi.fn<Api['apply']>(async () => {
      throw new Error('not used');
    }),
    getUser: vi.fn<Api['getUser']>(async () => {
      throw new Error('not used');
    }),
    listMyApplications: vi.fn<Api['listMyApplications']>(async () => []),
    getApplication: vi.fn<Api['getApplication']>(async () => {
      throw new Error('not used');
    }),
    withdraw: vi.fn<Api['withdraw']>(async () => {
      throw new Error('not used');
    }),
    decide: vi.fn<Api['decide']>(async () => {
      throw new Error('not used');
    }),
    listNotifications: vi.fn<Api['listNotifications']>(async () => ({ items: [], next_cursor: null })),
    markRead: vi.fn<Api['markRead']>(async () => {
      throw new Error('not used');
    }),
  };
}

// Hands the fake Api to the provider and keeps the ApiDeps of its (single) call.
function harness(api: FakeApi) {
  const calls: ApiDeps[] = [];
  return {
    api,
    deps(): ApiDeps {
      const last = calls.at(-1);
      if (last === undefined) throw new Error('createApiFn was not called');
      return last;
    },
    createApiFn: (deps: ApiDeps): Api => {
      calls.push(deps);
      return api;
    },
  };
}

// Any real request would fail the test: no network in this file.
const noNetwork = (): Promise<Response> => Promise.reject(new Error('no network in tests'));

function renderApp(h: ReturnType<typeof harness>, clock: ReturnType<typeof fakeClock>) {
  return render(<App createApiFn={h.createApiFn} fetchFn={noNetwork} timers={clock} />);
}

// Logs in through the form; the fake login answers with a token for the given role.
async function loginAs(
  user: ReturnType<typeof userEvent.setup>,
  api: FakeApi,
  role: Role,
  email: string,
): Promise<void> {
  api.login.mockResolvedValueOnce({ access_token: fakeJwt(`u-${role}`, role), expires_in: 3600 });
  await user.type(screen.getByLabelText('Email'), email);
  await user.type(screen.getByLabelText('Password'), 'secret-123');
  await user.click(screen.getByRole('button', { name: 'Log in' }));
}

it('App shows the login without a token, and after login a candidate sees My applications and a recruiter does not', async () => {
  const user = userEvent.setup();

  const candidateApi = fakeApi();
  const first = renderApp(harness(candidateApi), fakeClock());
  expect(screen.getByRole('heading', { name: 'Log in' })).toBeTruthy();
  await loginAs(user, candidateApi, 'candidate', 'ana@example.com');
  await screen.findByRole('heading', { name: 'My applications' });
  expect(screen.getByText('candidate')).toBeTruthy();
  first.unmount();
  sessionStorage.clear();

  const recruiterApi = fakeApi();
  renderApp(harness(recruiterApi), fakeClock());
  await loginAs(user, recruiterApi, 'recruiter', 'rec@example.com');
  await screen.findByRole('heading', { name: 'Jobs' });
  expect(screen.getByText('recruiter')).toBeTruthy();
  expect(screen.queryByRole('heading', { name: 'My applications' })).toBeNull();
});

it('App returns to the login when any call answers 401, once', async () => {
  const user = userEvent.setup();
  const api = fakeApi();
  const h = harness(api);
  renderApp(h, fakeClock());
  await loginAs(user, api, 'candidate', 'ana@example.com');
  await screen.findByRole('heading', { name: 'My applications' });
  expect(sessionStorage.getItem('jb.token')).not.toBeNull();

  // A search on submit answers 401 the way the real client does: it calls onUnauthorized, then rejects.
  api.search.mockImplementationOnce(async () => {
    h.deps().onUnauthorized();
    throw new ApiError(401, 'Unauthorized', 'Session expired', null);
  });
  await user.type(screen.getByLabelText('Search'), 'kotlin');
  await user.click(screen.getByRole('button', { name: 'Search' }));

  await screen.findByRole('heading', { name: 'Log in' });
  expect(sessionStorage.getItem('jb.token')).toBeNull();

  // A second 401 (a late answer) changes nothing: still one login view, no error.
  act(() => h.deps().onUnauthorized());
  expect(screen.getAllByRole('heading', { name: 'Log in' })).toHaveLength(1);
  expect(screen.queryByRole('heading', { name: 'My applications' })).toBeNull();
  expect(screen.queryByRole('alert')).toBeNull();
  expect(sessionStorage.getItem('jb.token')).toBeNull();
});

it('App restores a valid stored session on load and discards an expired or garbled one', async () => {
  const expiredExp = Math.floor(NOW / 1000) - 3600;
  const cases: Array<[string, string]> = [
    ['a valid token', fakeJwt('u-candidate', 'candidate')],
    ['an expired token', fakeJwt('u-candidate', 'candidate', expiredExp)],
    ['a garbled string', 'garbled-not-a-jwt'],
  ];

  for (const [name, stored] of cases) {
    cleanup();
    sessionStorage.clear();
    sessionStorage.setItem('jb.token', stored);
    const api = fakeApi();
    renderApp(harness(api), fakeClock());

    if (name === 'a valid token') {
      // The session comes back with no login call: the candidate layout shows at once.
      await screen.findByRole('heading', { name: 'My applications' });
      expect(screen.getByText('candidate')).toBeTruthy();
      expect(screen.getByRole('button', { name: 'Log out' })).toBeTruthy();
      expect(sessionStorage.getItem('jb.token')).toBe(stored);
    } else {
      // An expired or unreadable token is discarded: the login view shows and the key is removed.
      await screen.findByRole('heading', { name: 'Log in' });
      expect(screen.queryByRole('heading', { name: 'My applications' })).toBeNull();
      expect(sessionStorage.getItem('jb.token')).toBeNull();
    }
    expect(api.login).not.toHaveBeenCalled();
  }
});

it('App connection badge shows one label per StreamStatus', async () => {
  const user = userEvent.setup();
  const labels: Array<[StreamStatus, string]> = [
    ['connecting', 'Connecting'],
    ['live', 'Live'],
    ['reconnecting', 'Reconnecting'],
    ['offline', 'Offline'],
    ['too-many-streams', 'Too many tabs open'],
  ];

  for (const [status, label] of labels) {
    cleanup();
    sessionStorage.clear();
    live.status = status;
    const api = fakeApi();
    renderApp(harness(api), fakeClock());
    await loginAs(user, api, 'candidate', 'ana@example.com');
    await screen.findByText(label);
    for (const [, other] of labels) {
      if (other !== label) expect(screen.queryByText(other)).toBeNull();
    }
  }
});

// The real API client over a fake gateway: /auth/login answers a token, and any other call
// without a bearer token answers 401, as the gateway does. Every request is recorded.
const CANDIDATE_TOKEN = fakeJwt('u-candidate', 'candidate');

function gateway() {
  const seen: Array<{ url: string; auth: string | null }> = [];
  const json = (status: number, body: unknown): Response =>
    new Response(JSON.stringify(body), { status, headers: { 'Content-Type': 'application/json' } });
  const fetchFn = (async (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
    const url = String(input);
    const auth = new Headers(init?.headers).get('Authorization');
    seen.push({ url, auth });
    if (url === '/auth/login') return json(200, { access_token: CANDIDATE_TOKEN, expires_in: 3600 });
    if (auth === null) return json(401, { title: 'Unauthorized', detail: 'Session expired' });
    if (url.startsWith('/search/')) return json(200, { items: [], limit: 10, offset: 0 });
    if (url.startsWith('/applications/')) return json(200, []);
    return json(200, { items: [], next_cursor: null });
  }) as typeof fetch;
  return { fetchFn, seen };
}

async function loginByForm(user: ReturnType<typeof userEvent.setup>, email: string): Promise<void> {
  await user.type(screen.getByLabelText('Email'), email);
  await user.type(screen.getByLabelText('Password'), 'secret-123');
  await user.click(screen.getByRole('button', { name: 'Log in' }));
}

async function searchFor(user: ReturnType<typeof userEvent.setup>, term: string): Promise<void> {
  await user.type(screen.getByLabelText('Search'), term);
  await user.click(screen.getByRole('button', { name: 'Search' }));
}

it('App sends no token once the stored key is removed: the 401 logs out and the login shows once', async () => {
  const user = userEvent.setup();
  const gw = gateway();
  render(<App fetchFn={gw.fetchFn} timers={fakeClock()} />);
  await loginByForm(user, 'ana@example.com');
  await screen.findByRole('heading', { name: 'My applications' });
  expect(sessionStorage.getItem('jb.token')).toBe(CANDIDATE_TOKEN);

  sessionStorage.removeItem('jb.token');
  gw.seen.length = 0;
  await searchFor(user, 'kotlin');

  await screen.findByRole('heading', { name: 'Log in' });
  expect(screen.getAllByRole('heading', { name: 'Log in' })).toHaveLength(1);
  expect(screen.queryByRole('heading', { name: 'My applications' })).toBeNull();
  // One search, sent with no Authorization header; no retry loop.
  const searches = gw.seen.filter((call) => call.url.startsWith('/search/'));
  expect(searches).toEqual([{ url: '/search/?q=kotlin&limit=10&offset=0', auth: null }]);
  expect(sessionStorage.getItem('jb.token')).toBeNull();
});

it('App keeps the token in use when the write at login failed', async () => {
  const user = userEvent.setup();
  const gw = gateway();
  const setItem = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => {
    throw new DOMException('quota exceeded', 'QuotaExceededError');
  });
  render(<App fetchFn={gw.fetchFn} timers={fakeClock()} />);
  await loginByForm(user, 'ana@example.com');
  await screen.findByRole('heading', { name: 'My applications' });
  expect(setItem).toHaveBeenCalled();
  expect(sessionStorage.getItem('jb.token')).toBeNull();

  gw.seen.length = 0;
  await searchFor(user, 'kotlin');
  await vi.waitFor(() => {
    expect(gw.seen.filter((call) => call.url.startsWith('/search/'))).toHaveLength(1);
  });
  expect(gw.seen.find((call) => call.url.startsWith('/search/'))?.auth).toBe(`Bearer ${CANDIDATE_TOKEN}`);
  expect(screen.queryByRole('heading', { name: 'Log in' })).toBeNull();
  expect(screen.getByRole('heading', { name: 'My applications' })).toBeTruthy();
});

it('App keeps the token in use when storage reads are blocked', async () => {
  const user = userEvent.setup();
  const gw = gateway();
  const getItem = vi.spyOn(Storage.prototype, 'getItem').mockImplementation(() => {
    throw new DOMException('blocked', 'SecurityError');
  });
  render(<App fetchFn={gw.fetchFn} timers={fakeClock()} />);
  await loginByForm(user, 'ana@example.com');
  await screen.findByRole('heading', { name: 'My applications' });

  gw.seen.length = 0;
  await searchFor(user, 'kotlin');
  await vi.waitFor(() => {
    expect(gw.seen.filter((call) => call.url.startsWith('/search/'))).toHaveLength(1);
  });
  expect(getItem).toHaveBeenCalled();
  expect(gw.seen.find((call) => call.url.startsWith('/search/'))?.auth).toBe(`Bearer ${CANDIDATE_TOKEN}`);
  expect(screen.queryByRole('heading', { name: 'Log in' })).toBeNull();
  expect(screen.getByRole('heading', { name: 'My applications' })).toBeTruthy();
});
