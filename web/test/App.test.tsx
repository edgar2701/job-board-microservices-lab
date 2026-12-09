// @vitest-environment jsdom
import { it, expect, vi, beforeEach, afterEach, type Mock } from 'vitest';
import { render, screen, act, cleanup, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import App from '../src/App';
import { ApiError, type Api, type ApiDeps } from '../src/lib/api';
import type { Application, Role } from '../src/lib/types';
import type { StreamStatus } from '../src/lib/stream';

// The live stream is replaced: no stream and no network. The test picks the status it reports, pushes
// notifications into byId (live.push, which re-renders), and sends a state signal for an application
// (live.signal, which calls the onApplicationChanged the App passed in).
const live = vi.hoisted(() => ({
  status: 'live' as StreamStatus,
  byId: {} as Record<string, { id: string }>,
  force: (): void => undefined,
  onChange: undefined as undefined | ((applicationId: string | null) => void),
  push(item: { id: string } & Record<string, unknown>): void {
    // A new object, as the real reducer does: the App's memos depend on the identity of byId.
    this.byId = { ...this.byId, [item.id]: item };
    this.force();
  },
  signal(applicationId: string | null): void {
    this.onChange?.(applicationId);
  },
}));

vi.mock('../src/state/useLiveNotifications', async () => {
  const { useReducer } = await import('react');
  return {
    useLiveNotifications: (opts: { onApplicationChanged?: (applicationId: string | null) => void }) => {
      const [, bump] = useReducer((n: number) => n + 1, 0);
      live.force = () => bump();
      live.onChange = opts.onApplicationChanged;
      return {
        state: { byId: live.byId, order: Object.keys(live.byId), unread: 0, nextCursor: null, loaded: true },
        status: live.status,
        toasts: [],
        dismissToast: () => undefined,
        markRead: async () => undefined,
        loadMore: async () => undefined,
      };
    },
  };
});

afterEach(cleanup);
// Storage spies made by the storage tests are put back after each test.
afterEach(() => {
  vi.restoreAllMocks();
});
beforeEach(() => {
  sessionStorage.clear();
  live.status = 'live';
  for (const key of Object.keys(live.byId)) delete live.byId[key];
  serverRows = [];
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

// The server's applications of the candidate. listMyApplications answers from it; apply and withdraw change it.
// Each test sets it to the state it wants the server to be in.
let serverRows: Application[] = [];

function appRow(status: Application['status'], id = 'app-1', jobId = 'job-1'): Application {
  return { id, job_id: jobId, candidate_id: 'cand-1', recruiter_id: 'rec-1', status, created_at: '', updated_at: '' };
}

// The one open job the App tests click on (JobList button name = its title).
const JOB_ML = {
  id: 'job-1',
  owner_id: 'rec-1',
  title: 'Machine Learning Engineer',
  description: 'Build models.',
  company: 'Acme',
  location: 'Remote',
  status: 'open',
  created_at: '',
  closed_at: null,
};

function fakeApi(): FakeApi {
  return {
    login: vi.fn<Api['login']>(async () => ({ access_token: fakeJwt('u-candidate', 'candidate'), expires_in: 3600 })),
    listJobs: vi.fn<Api['listJobs']>(async () => ({ items: [JOB_ML], next_cursor: null })),
    getJob: vi.fn<Api['getJob']>(async (id) => {
      if (id === JOB_ML.id) return JOB_ML;
      throw new Error('not used');
    }),
    search: vi.fn<Api['search']>(async () => ({ items: [], limit: 10, offset: 0 })),
    apply: vi.fn<Api['apply']>(async (jobId) => {
      const created = appRow('submitted', `app-${serverRows.length + 1}`, jobId);
      serverRows = [...serverRows, created];
      return created;
    }),
    getUser: vi.fn<Api['getUser']>(async () => {
      throw new Error('not used');
    }),
    listMyApplications: vi.fn<Api['listMyApplications']>(async () => serverRows.map((r) => ({ ...r }))),
    getApplication: vi.fn<Api['getApplication']>(async () => ({ id: '', status: 'submitted', candidate_id: '', job_id: '', recruiter_id: '', created_at: '', updated_at: '' })),
    withdraw: vi.fn<Api['withdraw']>(async (id) => {
      serverRows = serverRows.map((r) => (r.id === id ? { ...r, status: 'withdrawn' } : r));
      return serverRows.find((r) => r.id === id) ?? appRow('withdrawn', id);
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

// A1: applying updates My applications and the open detail
it('A1: applying updates My applications and the open detail', async () => {
  const user = userEvent.setup();
  const api = fakeApi();
  const h = harness(api);
  renderApp(h, fakeClock());
  await loginAs(user, api, 'candidate', 'ana@example.com');
  await screen.findByRole('heading', { name: 'My applications' });
  await user.click(screen.getByRole('button', { name: 'Machine Learning Engineer' }));
  // The server creates the row; the own reload that follows the Apply reads it.
  const row = { id: 'app-1', job_id: 'job-1', candidate_id: 'cand-1', recruiter_id: 'rec-1', status: 'submitted', created_at: '', updated_at: '' } as const;
  api.apply.mockResolvedValueOnce(row);
  api.listMyApplications.mockResolvedValueOnce([row]);
  await user.click(screen.getByRole('button', { name: 'Apply' }));
  await waitFor(() => expect(screen.getByText('Status: submitted')).toBeTruthy());
  expect(screen.getByText('Application sent')).toBeTruthy();
  expect(api.listMyApplications).toHaveBeenCalledTimes(2);
});

// A2: an accepted decision refreshes My applications and the open detail
it('A2: an accepted decision refreshes My applications and the open detail', async () => {
  const user = userEvent.setup();
  const api = fakeApi();
  const h = harness(api);
  serverRows = [appRow('submitted')];
  renderApp(h, fakeClock());
  await loginAs(user, api, 'candidate', 'ana@example.com');
  await screen.findByRole('heading', { name: 'My applications' });
  await user.click(screen.getByRole('button', { name: 'Machine Learning Engineer' }));
  await screen.findByText('Status: submitted');
  // The recruiter accepts on the server: the notification and the state signal arrive.
  serverRows = [appRow('accepted')];
  live.push({ id: 'notif-2', type: 'application.accepted', recipient_id: 'cand-1', actor_id: 'rec-1', application_id: 'app-1', job_id: 'job-1', created_at: '', read_at: null, emailed_at: null });
  live.signal('app-1');
  await waitFor(() => expect(screen.getByText('Status: accepted')).toBeTruthy());
  expect(screen.getByText('Already applied: accepted')).toBeTruthy();
});

// A3: withdrawing updates My applications and the open detail
it('A3: withdrawing updates My applications and the open detail', async () => {
  const user = userEvent.setup();
  const api = fakeApi();
  const h = harness(api);
  serverRows = [appRow('submitted')];
  renderApp(h, fakeClock());
  await loginAs(user, api, 'candidate', 'ana@example.com');
  await screen.findByRole('heading', { name: 'My applications' });
  await user.click(screen.getByRole('button', { name: 'Machine Learning Engineer' }));
  await screen.findByText('Status: submitted');
  await user.click(screen.getByRole('button', { name: 'Withdraw' }));
  await waitFor(() => expect(screen.getByText('Status: withdrawn')).toBeTruthy());
  expect(screen.getByText('Application withdrawn')).toBeTruthy();
});

// A4: a refresh while a withdraw is in flight keeps the other Withdraw usable
it('A4: a refresh while a withdraw is in flight keeps the other Withdraw usable', async () => {
  const user = userEvent.setup();
  const api = fakeApi();
  const h = harness(api);
  serverRows = [appRow('submitted', 'app-1'), appRow('submitted', 'app-2', 'job-2')];
  renderApp(h, fakeClock());
  await loginAs(user, api, 'candidate', 'ana@example.com');
  await screen.findByRole('heading', { name: 'My applications' });
  await screen.findAllByText('Status: submitted');
  // The first Withdraw is held in flight.
  let release: (a: Application) => void = () => undefined;
  api.withdraw.mockImplementationOnce(() => new Promise<Application>((resolve) => { release = resolve; }));
  await user.click(screen.getAllByRole('button', { name: 'Withdraw' })[0] as HTMLElement);
  // An external signal reloads the list meanwhile; the call is counted.
  const before = api.listMyApplications.mock.calls.length;
  live.signal('app-2');
  await waitFor(() => expect(api.listMyApplications.mock.calls.length).toBeGreaterThan(before));
  // The withdraw answers; the server now has the first row withdrawn.
  serverRows = [appRow('withdrawn', 'app-1'), appRow('submitted', 'app-2', 'job-2')];
  release(appRow('withdrawn', 'app-1'));
  await waitFor(() => expect(screen.getAllByText('Status: withdrawn')).toHaveLength(1));
  expect(screen.getAllByRole('button', { name: 'Withdraw' })[0]?.hasAttribute('disabled')).toBe(false);
});

// A5: a failed refresh keeps the rows, shows no error and is retried once
it('A5: a failed refresh keeps the rows, shows no error and is retried once', async () => {
  const user = userEvent.setup();
  const api = fakeApi();
  const h = harness(api);
  serverRows = [appRow('submitted')];
  renderApp(h, fakeClock());
  await loginAs(user, api, 'candidate', 'ana@example.com');
  await screen.findByRole('heading', { name: 'My applications' });
  await screen.findByText('Status: submitted');
  // The next refresh fails; the retry (the default answer) succeeds.
  api.listMyApplications.mockRejectedValueOnce(new Error('fail'));
  const before = api.listMyApplications.mock.calls.length;
  live.signal('app-1');
  await waitFor(() => expect(api.listMyApplications.mock.calls.length).toBe(before + 2));
  expect(screen.getByText('Status: submitted')).toBeTruthy();
  expect(screen.queryByRole('alert')).toBeNull();
  expect(screen.queryByText('No sincronizada')).toBeNull();
});

// A6: a successful refresh clears the error of a failed first load
it('A6: a successful refresh clears the error of a failed first load', async () => {
  const user = userEvent.setup();
  const api = fakeApi();
  const h = harness(api);
  renderApp(h, fakeClock());
  // The first load fails.
  api.listMyApplications.mockRejectedValueOnce(new Error('fail'));
  await loginAs(user, api, 'candidate', 'ana@example.com');
  await screen.findByText('The request could not be completed');
  // The server has a row; a signal triggers a reload that succeeds.
  serverRows = [appRow('submitted')];
  live.signal('app-1');
  await waitFor(() => expect(screen.getByText('Status: submitted')).toBeTruthy());
  expect(screen.queryByRole('alert')).toBeNull();
});

// A7: an older list answer does not undo a withdraw
it('A7: an older list answer does not undo a withdraw', async () => {
  const user = userEvent.setup();
  const api = fakeApi();
  const h = harness(api);
  serverRows = [appRow('submitted')];
  renderApp(h, fakeClock());
  await loginAs(user, api, 'candidate', 'ana@example.com');
  await screen.findByRole('heading', { name: 'My applications' });
  await screen.findByText('Status: submitted');
  // External signal: its answer (R1) is slow and still says submitted.
  let releaseOld: (rows: Application[]) => void = () => undefined;
  api.listMyApplications.mockImplementationOnce(() => new Promise<Application[]>((resolve) => { releaseOld = resolve; }));
  live.signal('app-1');
  // Own withdraw: its reload (R2) is launched at once and answers withdrawn.
  await user.click(screen.getByRole('button', { name: 'Withdraw' }));
  await waitFor(() => expect(screen.getByText('Status: withdrawn')).toBeTruthy());
  // The old answer arrives last and is discarded.
  releaseOld([appRow('submitted')]);
  await act(async () => undefined);
  expect(screen.getByText('Status: withdrawn')).toBeTruthy();
});

// A8: an apply answered after Back still refreshes My applications
it('A8: an apply answered after Back still refreshes My applications', async () => {
  const user = userEvent.setup();
  const api = fakeApi();
  const h = harness(api);
  renderApp(h, fakeClock());
  await loginAs(user, api, 'candidate', 'ana@example.com');
  await screen.findByRole('heading', { name: 'My applications' });
  await user.click(screen.getByRole('button', { name: 'Machine Learning Engineer' }));
  let releaseApply: (a: Application) => void = () => undefined;
  api.apply.mockImplementationOnce(() => new Promise<Application>((resolve) => { releaseApply = resolve; }));
  await user.click(screen.getByRole('button', { name: 'Apply' }));
  await user.click(screen.getByRole('button', { name: 'Back' }));
  // The apply answers after Back: the server has the row, and My applications is refreshed.
  serverRows = [appRow('submitted')];
  releaseApply(appRow('submitted'));
  await waitFor(() => expect(screen.getByText('Status: submitted')).toBeTruthy());
});

// A9: a refresh while an apply is in flight does not leave Apply busy
it('A9: a refresh while an apply is in flight does not leave Apply busy', async () => {
  const user = userEvent.setup();
  const api = fakeApi();
  const h = harness(api);
  renderApp(h, fakeClock());
  await loginAs(user, api, 'candidate', 'ana@example.com');
  await screen.findByRole('heading', { name: 'My applications' });
  await user.click(screen.getByRole('button', { name: 'Machine Learning Engineer' }));
  let releaseApply: (a: Application) => void = () => undefined;
  api.apply.mockImplementationOnce(() => new Promise<Application>((resolve) => { releaseApply = resolve; }));
  await user.click(screen.getByRole('button', { name: 'Apply' }));
  // An external refresh during the apply in flight.
  live.signal('app-2');
  serverRows = [appRow('submitted')];
  releaseApply(appRow('submitted'));
  await waitFor(() => expect(screen.getByText('Application sent')).toBeTruthy());
});

// A10: the applications are requested with limit 100 once at start
it('A10: the applications are requested with limit 100 once at start', async () => {
  const user = userEvent.setup();
  const api = fakeApi();
  const h = harness(api);
  renderApp(h, fakeClock());
  await loginAs(user, api, 'candidate', 'ana@example.com');
  await screen.findByRole('heading', { name: 'My applications' });
  expect(api.listMyApplications).toHaveBeenCalledTimes(1);
  expect(api.listMyApplications).toHaveBeenCalledWith(100);
});

// A11: a candidate's withdrawal in another tab updates My applications with no notification
it("A11: a candidate's withdrawal in another tab updates My applications with no notification", async () => {
  const user = userEvent.setup();
  const api = fakeApi();
  const h = harness(api);
  serverRows = [appRow('submitted')];
  renderApp(h, fakeClock());
  await loginAs(user, api, 'candidate', 'ana@example.com');
  await screen.findByRole('heading', { name: 'My applications' });
  await screen.findByText('Status: submitted');
  // The other tab withdrew on the server; this tab gets only the state signal, no notification.
  serverRows = [appRow('withdrawn')];
  live.signal('app-1');
  await waitFor(() => expect(screen.getByText('Status: withdrawn')).toBeTruthy());
  expect(screen.queryByRole('alert')).toBeNull();
});

// A12: a withdrawal refreshes the recruiter's open review and the bell
it("A12: a withdrawal refreshes the recruiter's open review and the bell", async () => {
  const user = userEvent.setup();
  const api = fakeApi();
  const h = harness(api);
  renderApp(h, fakeClock());
  await loginAs(user, api, 'recruiter', 'rec@example.com');
  await screen.findByRole('heading', { name: 'Jobs' });
  // The candidate applied: the bell has the submitted notification, and the recruiter opens its review.
  live.push({ id: 'notif-1', type: 'application.submitted', recipient_id: 'rec-1', actor_id: 'cand-1', application_id: 'app-1', job_id: 'job-1', created_at: '', read_at: null, emailed_at: null });
  api.getApplication.mockResolvedValueOnce(appRow('submitted', 'app-1', 'job-1'));
  await user.click(await screen.findByRole('button', { name: 'View application' }));
  await screen.findByText('Status: submitted');
  // The candidate withdrew: the server says withdrawn; the state signal and the withdrawn notification arrive.
  api.getApplication.mockResolvedValueOnce(appRow('withdrawn', 'app-1', 'job-1'));
  live.push({ id: 'notif-2', type: 'application.withdrawn', recipient_id: 'rec-1', actor_id: 'cand-1', application_id: 'app-1', job_id: 'job-1', created_at: '', read_at: null, emailed_at: null });
  live.signal('app-1');
  await waitFor(() => expect(screen.getByText('Status: withdrawn')).toBeTruthy());
  // The review keeps the decision buttons, disabled: the application is no longer submitted.
  expect(screen.getByRole('button', { name: 'Accept' }).hasAttribute('disabled')).toBe(true);
  expect(screen.getByRole('button', { name: 'Reject' }).hasAttribute('disabled')).toBe(true);
});

// A15: a state signal alone (no notification) reloads the recruiter's open review. The accepting recruiter's other
// tab gets no notification, so nothing else re-renders the App: the signal itself must.
it("A15: a state signal alone reloads the recruiter's open review", async () => {
  const user = userEvent.setup();
  const api = fakeApi();
  const h = harness(api);
  renderApp(h, fakeClock());
  await loginAs(user, api, 'recruiter', 'rec@example.com');
  await screen.findByRole('heading', { name: 'Jobs' });
  live.push({ id: 'notif-1', type: 'application.submitted', recipient_id: 'rec-1', actor_id: 'cand-1', application_id: 'app-1', job_id: 'job-1', created_at: '', read_at: null, emailed_at: null });
  api.getApplication.mockResolvedValueOnce(appRow('submitted', 'app-1', 'job-1'));
  await user.click(await screen.findByRole('button', { name: 'View application' }));
  await screen.findByText('Status: submitted');
  // Another tab of the same recruiter accepted on the server. Only the state signal arrives here.
  api.getApplication.mockResolvedValueOnce(appRow('accepted', 'app-1', 'job-1'));
  live.signal('app-1');
  await waitFor(() => expect(screen.getByText('Status: accepted')).toBeTruthy());
  expect(screen.getByRole('button', { name: 'Accept' }).hasAttribute('disabled')).toBe(true);
});

// A13: a refresh that fails twice shows No sincronizada until the next own action
it('A13: a refresh that fails twice shows No sincronizada until the next own action', async () => {
  const user = userEvent.setup();
  const api = fakeApi();
  const h = harness(api);
  serverRows = [appRow('submitted')];
  renderApp(h, fakeClock());
  await loginAs(user, api, 'candidate', 'ana@example.com');
  await screen.findByRole('heading', { name: 'My applications' });
  await screen.findByText('Status: submitted');
  // External signal: the refresh fails, and its single retry fails too.
  api.listMyApplications.mockRejectedValue(new Error('fail'));
  live.signal('app-1');
  await waitFor(() => expect(screen.getByText('No sincronizada')).toBeTruthy());
  // The server answers again; the own action (Withdraw) reloads and clears the banner.
  api.listMyApplications.mockImplementation(async () => serverRows.map((r) => ({ ...r })));
  await user.click(screen.getByRole('button', { name: 'Withdraw' }));
  await waitFor(() => expect(screen.queryByText('No sincronizada')).toBeNull());
  expect(screen.getByText('Status: withdrawn')).toBeTruthy();
});

// A14: a new application made in another tab appears without a reload: the state signal alone triggers the reload.
it('A14: a new application made in another tab appears without a reload', async () => {
  const user = userEvent.setup();
  const api = fakeApi();
  const h = harness(api);
  serverRows = [appRow('submitted', 'app-1', 'job-1')];
  renderApp(h, fakeClock());
  await loginAs(user, api, 'candidate', 'ana@example.com');
  await screen.findByRole('heading', { name: 'My applications' });
  await screen.findByText('Status: submitted');
  const callsBefore = api.listMyApplications.mock.calls.length;
  // Another tab of the same candidate applied to a second job: the server has the new row; this tab gets only the signal.
  serverRows = [appRow('submitted', 'app-1', 'job-1'), appRow('submitted', 'app-2', 'job-2')];
  live.signal('app-2');
  await waitFor(() => expect(api.listMyApplications.mock.calls.length).toBe(callsBefore + 1));
  await waitFor(() => expect(screen.getAllByText('Status: submitted')).toHaveLength(2));
});

// A16: a failed Withdraw shows its error, and the error stays after the list reloads (T5)
it('A16: a failed Withdraw shows its error, and the error stays after the list reloads', async () => {
  const user = userEvent.setup();
  const api = fakeApi();
  const h = harness(api);
  serverRows = [appRow('submitted', 'app-1', 'job-1')];
  renderApp(h, fakeClock());
  await loginAs(user, api, 'candidate', 'ana@example.com');
  await screen.findByRole('heading', { name: 'My applications' });
  await screen.findByText('Status: submitted');
  api.withdraw.mockRejectedValueOnce(new ApiError(409, 'Conflict', 'application cannot be withdrawn', null));
  const callsBefore = api.listMyApplications.mock.calls.length;

  await user.click(screen.getByRole('button', { name: 'Withdraw' }));

  // The failure reloads the list to show the server's real state, and the message is still there afterwards.
  await waitFor(() => expect(api.listMyApplications.mock.calls.length).toBe(callsBefore + 1));
  // Let the reload finish, then check: the message must still be there.
  await act(async () => {});
  await act(async () => {});
  expect(screen.getByRole('alert').textContent).toBe('application cannot be withdrawn');
});

// A17: a reload asked while one is in flight runs once more after it (T3: a single pending reload)
it('A17: a reload asked while one is in flight runs once more after it answers', async () => {
  const api = fakeApi();
  const h = harness(api);
  serverRows = [appRow('submitted', 'app-1', 'job-1')];
  renderApp(h, fakeClock());
  await loginAs(userEvent.setup(), api, 'candidate', 'ana@example.com');
  await screen.findByText('Status: submitted');

  let answerFirst!: (rows: Application[]) => void;
  api.listMyApplications.mockImplementationOnce(() => new Promise<Application[]>((resolve) => { answerFirst = resolve; }));
  live.signal('app-1');
  const callsWhileInFlight = api.listMyApplications.mock.calls.length;
  live.signal('app-1');
  expect(api.listMyApplications.mock.calls.length).toBe(callsWhileInFlight);

  // The first reload answers with the list as it was; the pending one must still run and bring the change.
  serverRows = [appRow('accepted', 'app-1', 'job-1')];
  await act(async () => answerFirst([appRow('submitted', 'app-1', 'job-1')]));
  await waitFor(() => expect(api.listMyApplications.mock.calls.length).toBe(callsWhileInFlight + 1));
  await waitFor(() => expect(screen.getByText('Status: accepted')).toBeTruthy());
});

// A18: an accepted notification reloads My applications with no state signal (D2 counter)
it('A18: an accepted notification reloads My applications (D2 counter)', async () => {
  const user = userEvent.setup();
  const api = fakeApi();
  const h = harness(api);
  serverRows = [appRow('submitted', 'app-1', 'job-1')];
  renderApp(h, fakeClock());
  await loginAs(user, api, 'candidate', 'ana@example.com');
  await screen.findByText('Status: submitted');
  const callsBefore = api.listMyApplications.mock.calls.length;

  serverRows = [appRow('accepted', 'app-1', 'job-1')];
  live.push({ id: 'notif-d2', type: 'application.accepted', recipient_id: 'cand-1', actor_id: 'rec-1', application_id: 'app-1', job_id: 'job-1', created_at: '', read_at: null, emailed_at: null });

  await waitFor(() => expect(api.listMyApplications.mock.calls.length).toBe(callsBefore + 1));
  await waitFor(() => expect(screen.getByText('Status: accepted')).toBeTruthy());
});

// A19: a Withdraw error is kept when the list reload that follows it also fails
it('A19: a Withdraw error is kept when the list reload after it fails', async () => {
  const user = userEvent.setup();
  const api = fakeApi();
  const h = harness(api);
  serverRows = [appRow('submitted', 'app-1', 'job-1')];
  renderApp(h, fakeClock());
  await loginAs(user, api, 'candidate', 'ana@example.com');
  await screen.findByText('Status: submitted');
  api.withdraw.mockRejectedValueOnce(new ApiError(409, 'Conflict', 'application cannot be withdrawn', null));
  api.listMyApplications.mockRejectedValueOnce(new Error('fail'));

  await user.click(screen.getByRole('button', { name: 'Withdraw' }));

  await waitFor(() => expect(screen.getByRole('alert').textContent).toBe('application cannot be withdrawn'));
  await act(async () => {});
  expect(screen.getByRole('alert').textContent).toBe('application cannot be withdrawn');
});

// A20: a signal during the retry of a failed reload queues one more reload; it does not start a second request now
it('A20: a signal during the retry of a failed reload queues one reload after it', async () => {
  const api = fakeApi();
  const h = harness(api);
  serverRows = [appRow('submitted', 'app-1', 'job-1')];
  renderApp(h, fakeClock());
  await loginAs(userEvent.setup(), api, 'candidate', 'ana@example.com');
  await screen.findByText('Status: submitted');

  let answerRetry!: (rows: Application[]) => void;
  api.listMyApplications.mockRejectedValueOnce(new Error('fail'));
  api.listMyApplications.mockImplementationOnce(() => new Promise<Application[]>((resolve) => { answerRetry = resolve; }));
  const before = api.listMyApplications.mock.calls.length;
  live.signal('app-1');
  await waitFor(() => expect(api.listMyApplications.mock.calls.length).toBe(before + 2));

  live.signal('app-1');
  expect(api.listMyApplications.mock.calls.length).toBe(before + 2);

  await act(async () => answerRetry(serverRows));
  await waitFor(() => expect(api.listMyApplications.mock.calls.length).toBe(before + 3));
});

// A21: when the list cannot be refreshed after an own action, the discreet notice shows, not an error; a later reload clears it
it('A21: a failed list reload after a Withdraw shows the discreet notice, and a later reload clears it', async () => {
  const user = userEvent.setup();
  const api = fakeApi();
  const h = harness(api);
  serverRows = [appRow('submitted', 'app-1', 'job-1')];
  renderApp(h, fakeClock());
  await loginAs(user, api, 'candidate', 'ana@example.com');
  await screen.findByText('Status: submitted');
  api.listMyApplications.mockRejectedValueOnce(new Error('fail'));

  await user.click(screen.getByRole('button', { name: 'Withdraw' }));

  await screen.findByText('No sincronizada');
  expect(screen.queryByRole('alert')).toBeNull();
  live.signal('app-1');
  await waitFor(() => expect(screen.queryByText('No sincronizada')).toBeNull());
});
