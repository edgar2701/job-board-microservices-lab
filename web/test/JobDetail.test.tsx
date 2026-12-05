// @vitest-environment jsdom
import { it, expect, vi, afterEach, beforeEach, type Mock } from 'vitest';
import { render, screen, cleanup } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { SessionProvider } from '../src/state/session';
import { JobDetail } from '../src/components/JobDetail';
import { ApiError, type Api } from '../src/lib/api';
import type { Application, Job, Role } from '../src/lib/types';

afterEach(cleanup);
beforeEach(() => sessionStorage.clear());

const NOW = Date.UTC(2026, 11, 2);
const JOB_ID = '00000000-0000-4000-8000-000000000001';
const OTHER_JOB_ID = '00000000-0000-4000-8000-000000000002';
const APP_ID = '0b6f9c1e-1111-4222-8333-444455556666';

// Manual clock: nothing fires until advance() is called.
function fakeClock() {
  const current = NOW;
  return {
    now: () => current,
    setTimer(): unknown {
      return 0;
    },
    clearTimer(): void {
      // nothing is armed
    },
  };
}

function b64url(text: string): string {
  return btoa(text).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

function fakeJwt(sub: string, role: Role): string {
  const exp = Math.floor(NOW / 1000) + 30 * 86_400;
  return [b64url('{"alg":"HS256","typ":"JWT"}'), b64url(JSON.stringify({ sub, role, exp })), 'not-checked'].join('.');
}

type FakeApi = { [K in keyof Api]: Mock<Api[K]> };

function job(id: string, title: string): Job {
  return {
    id,
    owner_id: '00000000-0000-4000-8000-0000000000aa',
    title,
    description: 'A job description.',
    company: 'Acme',
    location: 'Remote',
    status: 'open',
    created_at: '2026-12-01T10:00:00Z',
    closed_at: null,
  };
}

function application(jobId: string, status: Application['status']): Application {
  return {
    id: APP_ID,
    job_id: jobId,
    candidate_id: 'u-candidate',
    recruiter_id: 'u-recruiter',
    status,
    created_at: '2026-12-02T10:00:00Z',
    updated_at: '2026-12-02T10:00:00Z',
  };
}

function fakeApi(): FakeApi {
  return {
    register: vi.fn<Api['register']>(async () => ({ id: 'u-new', email: 'new@example.com', role: 'candidate' })),
    login: vi.fn<Api['login']>(async () => ({ access_token: 'not-a-jwt', expires_in: 3600 })),
    listJobs: vi.fn<Api['listJobs']>(async () => ({ items: [], next_cursor: null })),
    getJob: vi.fn<Api['getJob']>(async (id) => job(id, 'Backend Engineer')),
    search: vi.fn<Api['search']>(async () => ({ items: [], limit: 10, offset: 0 })),
    apply: vi.fn<Api['apply']>(async (jobId) => application(jobId, 'submitted')),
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

// Hands the fake Api to the provider.
function harness(api: FakeApi) {
  return {
    createApiFn: (): Api => api,
  };
}

// Any real request would fail the test: no network in this file.
const noNetwork = (): Promise<Response> => Promise.reject(new Error('no network in tests'));

// A promise the test settles by hand, to control when a request answers.
function deferred<T>() {
  let resolve!: (value: T) => void;
  let reject!: (reason: unknown) => void;
  const promise = new Promise<T>((res, rej) => {
    resolve = res;
    reject = rej;
  });
  return { promise, resolve, reject };
}

function storeSession(role: Role): void {
  sessionStorage.setItem('jb.token', fakeJwt(role === 'candidate' ? 'u-candidate' : 'u-recruiter', role));
}

function renderDetail(api: FakeApi, id: string, role: Role = 'candidate') {
  storeSession(role);
  const h = harness(api);
  const ui = (jobId: string) => (
    <SessionProvider createApiFn={h.createApiFn} fetchFn={noNetwork} timers={fakeClock()}>
      <JobDetail id={jobId} onBack={vi.fn()} />
    </SessionProvider>
  );
  return { ...render(ui(id)), rerenderWith: (jobId: string) => ui(jobId) };
}

const applyButton = (name: RegExp | string) => screen.getByRole('button', { name });

it('candidate: the Apply button is disabled while the applications check is pending', async () => {
  const api = fakeApi();
  const check = deferred<Application[]>();
  api.listMyApplications.mockReturnValue(check.promise);
  renderDetail(api, JOB_ID);

  await screen.findByRole('heading', { name: 'Backend Engineer' });
  const button = applyButton(/checking/i) as HTMLButtonElement;
  expect(button.disabled).toBe(true);

  const user = userEvent.setup();
  await user.click(button);
  expect(api.apply).not.toHaveBeenCalled();

  check.resolve([]);
  await screen.findByRole('button', { name: 'Apply' });
});

it('candidate: the check loads the applications with limit 100, the largest page the API allows', async () => {
  const api = fakeApi();
  renderDetail(api, JOB_ID);

  await screen.findByRole('button', { name: 'Apply' });
  expect(api.listMyApplications).toHaveBeenCalledTimes(1);
  expect(api.listMyApplications).toHaveBeenCalledWith(100);
});

it.each([
  ['submitted', 'Already applied'],
  ['accepted', 'Already applied: accepted'],
  ['rejected', 'Already applied: rejected'],
  ['withdrawn', 'Application withdrawn'],
] as const)('candidate with a %s application sees a disabled "%s" button and cannot apply', async (status, label) => {
  const api = fakeApi();
  api.listMyApplications.mockResolvedValue([application(JOB_ID, status)]);
  renderDetail(api, JOB_ID);

  const button = (await screen.findByRole('button', { name: label })) as HTMLButtonElement;
  expect(button.disabled).toBe(true);

  const user = userEvent.setup();
  await user.click(button);
  expect(api.apply).not.toHaveBeenCalled();
});

it('candidate: an application for another job does not disable Apply', async () => {
  const api = fakeApi();
  api.listMyApplications.mockResolvedValue([application(OTHER_JOB_ID, 'submitted')]);
  renderDetail(api, JOB_ID);

  const button = (await screen.findByRole('button', { name: 'Apply' })) as HTMLButtonElement;
  expect(button.disabled).toBe(false);
});

it('candidate with no application can apply, and the button then shows Application sent', async () => {
  const api = fakeApi();
  renderDetail(api, JOB_ID);

  const user = userEvent.setup();
  await user.click(await screen.findByRole('button', { name: 'Apply' }));

  expect(api.apply).toHaveBeenCalledWith(JOB_ID);
  const sent = (await screen.findByRole('button', { name: 'Application sent' })) as HTMLButtonElement;
  expect(sent.disabled).toBe(true);
});

it('candidate: when the applications check fails, Apply stays usable', async () => {
  const api = fakeApi();
  api.listMyApplications.mockRejectedValue(new ApiError(500, 'Internal Server Error', '', null));
  renderDetail(api, JOB_ID);

  const button = (await screen.findByRole('button', { name: 'Apply' })) as HTMLButtonElement;
  expect(button.disabled).toBe(false);

  const user = userEvent.setup();
  await user.click(button);
  expect(api.apply).toHaveBeenCalledWith(JOB_ID);
});

it('candidate: an apply answer 409 "already applied" switches to the disabled Already applied state', async () => {
  const api = fakeApi();
  api.apply.mockRejectedValue(new ApiError(409, 'Conflict', 'already applied to this job', null));
  renderDetail(api, JOB_ID);

  const user = userEvent.setup();
  await user.click(await screen.findByRole('button', { name: 'Apply' }));

  const button = (await screen.findByRole('button', { name: 'Already applied' })) as HTMLButtonElement;
  expect(button.disabled).toBe(true);
  expect(screen.queryByRole('alert')).toBeNull();
});

it('candidate: an apply answer 409 "job closed" keeps the server detail as the error', async () => {
  const api = fakeApi();
  api.apply.mockRejectedValue(new ApiError(409, 'Conflict', 'job closed', null));
  renderDetail(api, JOB_ID);

  const user = userEvent.setup();
  await user.click(await screen.findByRole('button', { name: 'Apply' }));

  expect((await screen.findByRole('alert')).textContent).toBe('job closed');
  const button = applyButton('Apply') as HTMLButtonElement;
  expect(button.disabled).toBe(false);
});

it('recruiter: no applications request is made and no Apply button is shown', async () => {
  const api = fakeApi();
  renderDetail(api, JOB_ID, 'recruiter');

  await screen.findByRole('heading', { name: 'Backend Engineer' });
  expect(api.listMyApplications).not.toHaveBeenCalled();
  expect(screen.queryByRole('button', { name: /apply/i })).toBeNull();
});

it('a late applications answer for the previous job does not change the button of the next job', async () => {
  const api = fakeApi();
  const firstCheck = deferred<Application[]>();
  api.listMyApplications.mockReturnValueOnce(firstCheck.promise).mockResolvedValueOnce([]);
  const view = renderDetail(api, JOB_ID);

  await screen.findByRole('heading', { name: 'Backend Engineer' });
  view.rerender(view.rerenderWith(OTHER_JOB_ID));
  await screen.findByRole('button', { name: 'Apply' });

  firstCheck.resolve([application(JOB_ID, 'submitted')]);
  await new Promise((resolve) => setTimeout(resolve, 0));

  const button = (await screen.findByRole('button', { name: 'Apply' })) as HTMLButtonElement;
  expect(button.disabled).toBe(false);
});
