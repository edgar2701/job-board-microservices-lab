// @vitest-environment jsdom
import { it, expect, vi, afterEach, type Mock } from 'vitest';
import { render, screen, cleanup, act } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { SessionProvider } from '../src/state/session';
import { ApplicationReview } from '../src/components/ApplicationReview';
import { ApiError, type Api } from '../src/lib/api';
import type { Application, Job, PublicUser } from '../src/lib/types';

afterEach(cleanup);

const NOW = Date.UTC(2026, 11, 2);
const APP_ID = '0b6f9c1e-1111-4222-8333-444455556666';
const APP2_ID = '0b6f9c1e-2222-4222-8333-444455556666';
const JOB_ID = '00000000-0000-4000-8000-000000000001';
const CANDIDATE_ID = '5c1d2e3f-aaaa-4bbb-8ccc-ddddeeeeffff';
const CANDIDATE2_ID = '5c1d2e3f-bbbb-4bbb-8ccc-ddddeeeeffff';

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

function application(id: string, status: Application['status'], candidateId: string): Application {
  return {
    id,
    job_id: JOB_ID,
    candidate_id: candidateId,
    recruiter_id: 'u-recruiter',
    status,
    created_at: '2026-12-02T10:00:00Z',
    updated_at: '2026-12-02T10:00:00Z',
  };
}

function publicUser(displayName: string, bio: string | null): PublicUser {
  return {
    id: CANDIDATE_ID,
    display_name: displayName,
    bio,
    created_at: '2026-12-01T10:00:00Z',
    updated_at: '2026-12-01T10:00:00Z',
  };
}

function job(title: string): Job {
  return {
    id: JOB_ID,
    owner_id: 'u-recruiter',
    title,
    description: 'd',
    company: 'Acme',
    location: 'Remote',
    status: 'open',
    created_at: '2026-12-01T10:00:00Z',
    closed_at: null,
  };
}

// Defaults: an applicant with a profile, a job with a title, a submitted application.
function fakeApi(): FakeApi {
  return {
    login: vi.fn<Api['login']>(async () => ({ access_token: 'not-a-jwt', expires_in: 3600 })),
    listJobs: vi.fn<Api['listJobs']>(async () => ({ items: [], next_cursor: null })),
    getJob: vi.fn<Api['getJob']>(async () => job('Backend Engineer')),
    search: vi.fn<Api['search']>(async () => ({ items: [], limit: 10, offset: 0 })),
    apply: vi.fn<Api['apply']>(async () => {
      throw new Error('not used');
    }),
    listMyApplications: vi.fn<Api['listMyApplications']>(async () => []),
    getApplication: vi.fn<Api['getApplication']>(async (id) => application(id, 'submitted', CANDIDATE_ID)),
    withdraw: vi.fn<Api['withdraw']>(async () => {
      throw new Error('not used');
    }),
    decide: vi.fn<Api['decide']>(async (id, decision) => application(id, decision, CANDIDATE_ID)),
    listNotifications: vi.fn<Api['listNotifications']>(async () => ({ items: [], next_cursor: null })),
    markRead: vi.fn<Api['markRead']>(async () => {
      throw new Error('not used');
    }),
    getUser: vi.fn<Api['getUser']>(async () => publicUser('Ada Lovelace', 'Writes notes.')),
  };
}

// Any real request would fail the test: no network in this file.
const noNetwork = (): Promise<Response> => Promise.reject(new Error('no network in tests'));

function tree(api: FakeApi, applicationId: string, refreshKey?: number) {
  return (
    <SessionProvider createApiFn={(): Api => api} fetchFn={noNetwork} timers={fakeClock()}>
      <ApplicationReview applicationId={applicationId} onClose={vi.fn()} refreshKey={refreshKey} />
    </SessionProvider>
  );
}

function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

const accept = (): HTMLButtonElement => screen.getByRole('button', { name: 'Accept' }) as HTMLButtonElement;
const reject = (): HTMLButtonElement => screen.getByRole('button', { name: 'Reject' }) as HTMLButtonElement;

it('ApplicationReview Accept posts accepted and then shows the status and disables both buttons', async () => {
  const api = fakeApi();
  render(tree(api, APP_ID));
  const user = userEvent.setup();

  await screen.findByText('Status: submitted');
  expect(api.getApplication).toHaveBeenCalledWith(APP_ID);
  expect(accept().disabled).toBe(false);
  expect(reject().disabled).toBe(false);

  await user.click(accept());

  await screen.findByText('Status: accepted');
  expect(api.decide).toHaveBeenCalledTimes(1);
  expect(api.decide).toHaveBeenCalledWith(APP_ID, 'accepted');
  expect(accept().disabled).toBe(true);
  expect(reject().disabled).toBe(true);
});

it('shows the applicant display name, bio and the job title as plain text', async () => {
  const api = fakeApi();
  api.getUser.mockResolvedValue(publicUser('<b>Ada</b> Lovelace', 'Writes <i>notes</i>'));
  const { container } = render(tree(api, APP_ID));

  await screen.findByText('<b>Ada</b> Lovelace');
  expect(screen.getByText('Writes <i>notes</i>')).toBeTruthy();
  expect(screen.getByText(/Backend Engineer/)).toBeTruthy();
  expect(container.querySelector('b')).toBeNull();
  expect(container.querySelector('i')).toBeNull();
  expect(api.getUser).toHaveBeenCalledWith(CANDIDATE_ID);
  expect(api.getJob).toHaveBeenCalledWith(JOB_ID);
});

it('never shows an email, even when an answer carries one', async () => {
  const api = fakeApi();
  api.getUser.mockResolvedValue({ ...publicUser('Ada Lovelace', null), email: 'ada@example.com' } as PublicUser);
  render(tree(api, APP_ID));

  await screen.findByText('Ada Lovelace');
  expect(screen.queryByText(/ada@example\.com/)).toBeNull();
});

it('a missing profile (404) shows a fallback, and Accept still works', async () => {
  const api = fakeApi();
  api.getUser.mockRejectedValue(new ApiError(404, 'Not Found', '', null));
  render(tree(api, APP_ID));
  const user = userEvent.setup();

  await screen.findByText(/no profile/i);
  await screen.findByText('Status: submitted');
  expect(accept().disabled).toBe(false);

  await user.click(accept());

  await screen.findByText('Status: accepted');
  expect(api.decide).toHaveBeenCalledWith(APP_ID, 'accepted');
});

it('a failed job lookup shows a fallback, and Reject still works', async () => {
  const api = fakeApi();
  api.getJob.mockRejectedValue(new ApiError(500, 'Internal Server Error', '', null));
  render(tree(api, APP_ID));
  const user = userEvent.setup();

  await screen.findByText(/job .*could not be loaded/i);
  await screen.findByText('Status: submitted');

  await user.click(reject());

  await screen.findByText('Status: rejected');
  expect(api.decide).toHaveBeenCalledWith(APP_ID, 'rejected');
});

it('Accept works while the profile lookup has not answered yet', async () => {
  const api = fakeApi();
  api.getUser.mockReturnValue(new Promise<PublicUser>(() => {}));
  render(tree(api, APP_ID));
  const user = userEvent.setup();

  await screen.findByText('Status: submitted');
  await user.click(accept());

  await screen.findByText('Status: accepted');
  expect(api.decide).toHaveBeenCalledWith(APP_ID, 'accepted');
});

it('a late profile answer for the previous application is ignored', async () => {
  const api = fakeApi();
  const late = deferred<PublicUser>();
  api.getUser.mockImplementation(async (id) => {
    if (id === CANDIDATE_ID) return late.promise;
    return publicUser('Grace Hopper', null);
  });
  const { rerender } = render(tree(api, APP_ID));

  await screen.findByText('Status: submitted');
  api.getApplication.mockImplementation(async (id) => application(id, 'submitted', CANDIDATE2_ID));
  rerender(tree(api, APP2_ID));
  await screen.findByText('Grace Hopper');

  late.resolve(publicUser('Ada Lovelace', null));
  await new Promise((resolve) => setTimeout(resolve, 0));
  expect(screen.queryByText('Ada Lovelace')).toBeNull();
  expect(screen.getByText('Grace Hopper')).toBeTruthy();
});

// W5: review: a refreshKey change reloads the application and shows the new status
it('W5: a refreshKey change reloads the application and shows the new status', async () => {
  const api = fakeApi();
  api.getApplication.mockResolvedValueOnce(application(APP_ID, 'submitted', CANDIDATE_ID));
  api.getApplication.mockResolvedValueOnce(application(APP_ID, 'accepted', CANDIDATE_ID));
  const { rerender } = render(tree(api, APP_ID, 1));

  await screen.findByText('Status: submitted');
  expect(api.getApplication).toHaveBeenCalledTimes(1);

  rerender(tree(api, APP_ID, 2));
  await screen.findByText('Status: accepted');
  expect(api.getApplication).toHaveBeenCalledTimes(2);
});

// W6: review: a refresh during a decision does not revert the status the decision set
it('W6: a refresh during a decision does not revert the status the decision set', async () => {
  const api = fakeApi();
  const decideDeferred = deferred<Application>();
  const reloadDeferred = deferred<Application>();
  api.decide.mockImplementation(() => decideDeferred.promise);
  api.getApplication.mockImplementation(() => reloadDeferred.promise);
  api.getApplication.mockResolvedValueOnce(application(APP_ID, 'submitted', CANDIDATE_ID));
  const { rerender } = render(tree(api, APP_ID, 1));
  const user = userEvent.setup();

  await screen.findByText('Status: submitted');
  expect(accept().disabled).toBe(false);

  // Start a decision (Accept clicked, promise pending)
  await act(async () => {
    await user.click(accept());
  });
  expect(accept().disabled).toBe(true);

  // A refreshKey change triggers a reload while the decision is in flight
  rerender(tree(api, APP_ID, 2));

  // The decision resolves first
  act(() => {
    decideDeferred.resolve(application(APP_ID, 'accepted', CANDIDATE_ID));
  });
  await screen.findByText('Status: accepted');

  // The reload resolves with the old status, but must not revert it. The async act lets its .then run before the check.
  await act(async () => {
    reloadDeferred.resolve(application(APP_ID, 'submitted', CANDIDATE_ID));
  });
  expect(screen.getByText('Status: accepted')).toBeTruthy();
  expect(accept().disabled).toBe(true);
  expect(reject().disabled).toBe(true);
});

// A recovery: the initial load fails, a later reload succeeds; the review completes (error cleared, job and applicant shown)
it('the review recovers from a failed initial load when a later reload succeeds', async () => {
  const api = fakeApi();
  api.getApplication.mockRejectedValueOnce(new ApiError(500, 'Internal Server Error', '', null));
  const { rerender } = render(tree(api, APP_ID, 1));

  await screen.findByRole('alert');
  rerender(tree(api, APP_ID, 2));

  await screen.findByText('Status: submitted');
  expect(screen.queryByRole('alert')).toBeNull();
  await screen.findByText('Job: Backend Engineer');
  await screen.findByText('Ada Lovelace');
});
