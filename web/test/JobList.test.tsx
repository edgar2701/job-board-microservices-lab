// @vitest-environment jsdom
import { it, expect, vi, beforeEach, afterEach, type Mock } from 'vitest';
import { render, screen, cleanup, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { SessionProvider } from '../src/state/session';
import { JobList } from '../src/components/JobList';
import type { Api, ApiDeps } from '../src/lib/api';
import type { Job } from '../src/lib/types';

afterEach(cleanup);
beforeEach(() => sessionStorage.clear());

const NOW = Date.UTC(2026, 11, 2);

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
    register: vi.fn<Api['register']>(async () => ({ id: 'u-new', email: 'new@example.com', role: 'candidate' })),
    login: vi.fn<Api['login']>(async () => ({ access_token: 'not-a-jwt', expires_in: 3600 })),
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

function uuid(n: number): string {
  return `00000000-0000-4000-8000-${String(n).padStart(12, '0')}`;
}

// Titles "Job 01" .. "Job 12": the accessible name of each job button is its title.
function job(n: number, title = `Job ${String(n).padStart(2, '0')}`): Job {
  return {
    id: uuid(n),
    owner_id: 'u-recruiter',
    title,
    description: 'Description of the job',
    company: 'Acme',
    location: 'Remote',
    status: 'open',
    created_at: '2026-12-01T10:00:00Z',
    closed_at: null,
  };
}

function range(from: number, to: number): number[] {
  return Array.from({ length: to - from + 1 }, (_, i) => from + i);
}

function jobButtons() {
  return screen.queryAllByRole('button', { name: /^Job \d{2}$/ });
}

function renderList(h: ReturnType<typeof harness>, clock: ReturnType<typeof fakeClock>) {
  const onOpen = vi.fn();
  render(
    <SessionProvider createApiFn={h.createApiFn} fetchFn={noNetwork} timers={clock}>
      <JobList onOpen={onOpen} />
    </SessionProvider>,
  );
  return { onOpen };
}

it('JobList renders 10 items and "Load more" appends the next page and disappears when next_cursor is null', async () => {
  const api = fakeApi();
  api.listJobs.mockResolvedValueOnce({ items: range(1, 10).map((n) => job(n)), next_cursor: 'cursor-2' });
  api.listJobs.mockResolvedValueOnce({ items: [job(11), job(12)], next_cursor: null });
  renderList(harness(api), fakeClock());
  const user = userEvent.setup();

  await screen.findByRole('button', { name: 'Load more' });
  expect(jobButtons()).toHaveLength(10);
  expect(api.listJobs).toHaveBeenNthCalledWith(1, expect.objectContaining({ limit: 10 }));

  await user.click(screen.getByRole('button', { name: 'Load more' }));
  await waitFor(() => expect(jobButtons()).toHaveLength(12));
  expect(api.listJobs).toHaveBeenCalledTimes(2);
  expect(api.listJobs).toHaveBeenNthCalledWith(2, expect.objectContaining({ cursor: 'cursor-2' }));
  expect(screen.queryByRole('button', { name: 'Load more' })).toBeNull();
});

it('JobList double click on Load more requests once', async () => {
  const api = fakeApi();
  api.listJobs.mockResolvedValueOnce({ items: range(1, 10).map((n) => job(n)), next_cursor: 'cursor-2' });
  // The second page never answers: a second click must not ask again while the first is pending.
  api.listJobs.mockReturnValueOnce(new Promise(() => {}));
  renderList(harness(api), fakeClock());
  const user = userEvent.setup();

  await screen.findByRole('button', { name: 'Load more' });
  await user.dblClick(screen.getByRole('button', { name: 'Load more' }));

  const pageRequests = api.listJobs.mock.calls.filter(([opts]) => opts.cursor === 'cursor-2');
  expect(pageRequests).toHaveLength(1);
  expect(api.listJobs).toHaveBeenCalledTimes(2);
});

it('JobList shows the hostile title as text: the DOM has no img element and the text equals the title', async () => {
  const HOSTILE = '<img src=x onerror=alert(1)> Backend <b>Engineer</b>';
  const api = fakeApi();
  api.listJobs.mockResolvedValueOnce({ items: [job(1, HOSTILE), job(2)], next_cursor: null });
  const { container } = render(
    <SessionProvider createApiFn={harness(api).createApiFn} fetchFn={noNetwork} timers={fakeClock()}>
      <JobList onOpen={vi.fn()} />
    </SessionProvider>,
  );

  const button = await screen.findByRole('button', { name: HOSTILE });
  expect(button.textContent).toBe(HOSTILE);
  expect(container.querySelector('img')).toBeNull();
  expect(container.querySelector('b')).toBeNull();
  expect(container.textContent).toContain(HOSTILE);
});

it('JobList search shows "No results" for an empty page, and clearing the box shows the list again', async () => {
  const api = fakeApi();
  api.listJobs.mockResolvedValue({ items: [job(1), job(2)], next_cursor: null });
  api.search.mockResolvedValueOnce({ items: [], limit: 10, offset: 0 });
  renderList(harness(api), fakeClock());
  const user = userEvent.setup();

  await screen.findByRole('button', { name: 'Job 01' });
  await user.type(screen.getByLabelText('Search'), 'zzzz');
  await user.click(screen.getByRole('button', { name: 'Search' }));

  await screen.findByText('No results');
  expect(api.search).toHaveBeenCalledWith(expect.objectContaining({ q: 'zzzz' }));
  expect(screen.queryByRole('button', { name: 'Job 01' })).toBeNull();

  await user.clear(screen.getByLabelText('Search'));
  await user.click(screen.getByRole('button', { name: 'Search' }));

  await screen.findByRole('button', { name: 'Job 01' });
  expect(screen.queryByText('No results')).toBeNull();
  expect(jobButtons()).toHaveLength(2);
});
