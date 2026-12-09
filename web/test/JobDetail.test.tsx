// @vitest-environment jsdom
import { it, expect, vi, afterEach, beforeEach, type Mock } from 'vitest';
import { render, screen, cleanup, act } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { SessionProvider, type SessionProviderProps } from '../src/state/session';
import { JobDetail, type JobDetailProps } from '../src/components/JobDetail';
import { ApiError, type Api } from '../src/lib/api';
import type { Application, Job, Role } from '../src/lib/types';

afterEach(cleanup);
beforeEach(() => sessionStorage.clear());

const NOW = Date.UTC(2026, 11, 2);
const JOB_ID = '00000000-0000-4000-8000-000000000001';
const OTHER_JOB_ID = '00000000-0000-4000-8000-000000000002';
const APP_ID = '0b6f9c1e-1111-4222-8333-444455556666';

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

function harness(api: FakeApi) {
  return {
    createApiFn: (): Api => api,
  };
}

const noNetwork = (): Promise<Response> => Promise.reject(new Error('no network in tests'));

function storeSession(role: Role): void {
  sessionStorage.setItem('jb.token', fakeJwt(role === 'candidate' ? 'u-candidate' : 'u-recruiter', role));
}

function renderDetail(
  api: FakeApi,
  id: string,
  role: Role = 'candidate',
  applications: JobDetailProps['applications'] = undefined,
) {
  storeSession(role);
  const h = harness(api);
  const ui = (jobId: string, apps: JobDetailProps['applications'] = applications) => (
    <SessionProvider createApiFn={h.createApiFn} fetchFn={noNetwork} timers={{ now: () => NOW, setTimer: () => 0, clearTimer: () => undefined } as SessionProviderProps['timers']}>
      <JobDetail id={jobId} onBack={vi.fn()} applications={apps} />
    </SessionProvider>
  );
  return {
    ...render(ui(id)),
    rerenderWith: (jobId: string) => ui(jobId),
    rerenderApplications: (apps: JobDetailProps['applications']) => ui(id, apps),
  };
}

const applyButton = (name: RegExp | string) => screen.getByRole('button', { name });

function applicationsProp(items: Application[], loaded = true, failed = false): JobDetailProps['applications'] {
  return { items, loaded, failed, onApplied: vi.fn() };
}

it('candidate: the Apply button is disabled while the applications check is pending', async () => {
  const api = fakeApi();
  renderDetail(api, JOB_ID, 'candidate', { items: [], loaded: false, failed: false, onApplied: vi.fn() });

  await screen.findByRole('heading', { name: 'Backend Engineer' });
  const button = applyButton(/checking/i) as HTMLButtonElement;
  expect(button.disabled).toBe(true);

  const user = userEvent.setup();
  await user.click(button);
  expect(api.apply).not.toHaveBeenCalled();
});

it.each([
  ['submitted', 'Already applied'],
  ['accepted', 'Already applied: accepted'],
  ['rejected', 'Already applied: rejected'],
  ['withdrawn', 'Application withdrawn'],
] as const)('candidate with a %s application sees a disabled "%s" button and cannot apply', async (status, label) => {
  const api = fakeApi();
  renderDetail(api, JOB_ID, 'candidate', applicationsProp([application(JOB_ID, status)]));

  const button = (await screen.findByRole('button', { name: label })) as HTMLButtonElement;
  expect(button.disabled).toBe(true);

  const user = userEvent.setup();
  await user.click(button);
  expect(api.apply).not.toHaveBeenCalled();
});

it('candidate: an application for another job does not disable Apply', async () => {
  const api = fakeApi();
  renderDetail(api, JOB_ID, 'candidate', applicationsProp([application(OTHER_JOB_ID, 'submitted')]));

  const button = (await screen.findByRole('button', { name: 'Apply' })) as HTMLButtonElement;
  expect(button.disabled).toBe(false);
});

it('candidate with no application can apply, and the button then shows Application sent', async () => {
  const api = fakeApi();
  renderDetail(api, JOB_ID, 'candidate', applicationsProp([]));

  const user = userEvent.setup();
  await user.click(await screen.findByRole('button', { name: 'Apply' }));

  expect(api.apply).toHaveBeenCalledWith(JOB_ID);
  const sent = (await screen.findByRole('button', { name: 'Application sent' })) as HTMLButtonElement;
  expect(sent.disabled).toBe(true);
});

it('candidate: when the applications check fails, Apply stays usable', async () => {
  const api = fakeApi();
  renderDetail(api, JOB_ID, 'candidate', applicationsProp([], true, true));

  const button = (await screen.findByRole('button', { name: 'Apply' })) as HTMLButtonElement;
  expect(button.disabled).toBe(false);

  const user = userEvent.setup();
  await user.click(button);
  expect(api.apply).toHaveBeenCalledWith(JOB_ID);
});

it('candidate: an apply answer 409 "already applied" switches to the disabled Already applied state', async () => {
  const api = fakeApi();
  api.apply.mockRejectedValue(new ApiError(409, 'Conflict', 'already applied to this job', null));
  renderDetail(api, JOB_ID, 'candidate', applicationsProp([]));

  const user = userEvent.setup();
  await user.click(await screen.findByRole('button', { name: 'Apply' }));

  const button = (await screen.findByRole('button', { name: 'Already applied' })) as HTMLButtonElement;
  expect(button.disabled).toBe(true);
  expect(screen.queryByRole('alert')).toBeNull();
});

it('candidate: an apply answer 409 "job closed" keeps the server detail as the error', async () => {
  const api = fakeApi();
  api.apply.mockRejectedValue(new ApiError(409, 'Conflict', 'job closed', null));
  renderDetail(api, JOB_ID, 'candidate', applicationsProp([]));

  const user = userEvent.setup();
  await user.click(await screen.findByRole('button', { name: 'Apply' }));

  expect((await screen.findByRole('alert')).textContent).toBe('job closed');
  const button = applyButton('Apply') as HTMLButtonElement;
  expect(button.disabled).toBe(false);
});

it('recruiter: no applications request is made and no Apply button is shown', async () => {
  const api = fakeApi();
  renderDetail(api, JOB_ID, 'recruiter', undefined);

  await screen.findByRole('heading', { name: 'Backend Engineer' });
  expect(api.listMyApplications).not.toHaveBeenCalled();
  expect(screen.queryByRole('button', { name: /apply/i })).toBeNull();
});

it('a late apply answer for the previous job does not change the next job\'s button', async () => {
  const api = fakeApi();
  // The Apply for JOB_ID is answered only after the user has moved on to OTHER_JOB_ID.
  let answerApply!: () => void;
  api.apply.mockImplementation(() => new Promise<Application>((resolve) => {
    answerApply = () => resolve(application(JOB_ID, 'submitted'));
  }));
  const view = renderDetail(api, JOB_ID, 'candidate', applicationsProp([]));
  const user = userEvent.setup();
  await user.click(await screen.findByRole('button', { name: 'Apply' }));

  view.rerender(view.rerenderWith(OTHER_JOB_ID));
  await screen.findByRole('button', { name: 'Apply' });
  await act(async () => {
    answerApply();
  });

  const button = (await screen.findByRole('button', { name: 'Apply' })) as HTMLButtonElement;
  expect(button.disabled).toBe(false);
  expect(screen.queryByRole('button', { name: 'Application sent' })).toBeNull();
});

it('candidate: after an own Apply, a withdrawal made elsewhere shows Application withdrawn, not a stale Application sent', async () => {
  const api = fakeApi();
  const view = renderDetail(api, JOB_ID, 'candidate', applicationsProp([]));
  const user = userEvent.setup();
  await user.click(await screen.findByRole('button', { name: 'Apply' }));
  await screen.findByRole('button', { name: 'Application sent' });

  view.rerender(view.rerenderApplications(applicationsProp([application(JOB_ID, 'withdrawn')])));

  await screen.findByRole('button', { name: 'Application withdrawn' });
  expect(screen.queryByRole('button', { name: 'Application sent' })).toBeNull();
});

it('candidate: a 409 "already applied" shows the status the list has now (accepted), not a generic label', async () => {
  const api = fakeApi();
  api.apply.mockRejectedValue(new ApiError(409, 'Conflict', 'already applied to this job', null));
  const view = renderDetail(api, JOB_ID, 'candidate', applicationsProp([]));
  const user = userEvent.setup();
  await user.click(await screen.findByRole('button', { name: 'Apply' }));
  await screen.findByRole('button', { name: 'Already applied' });

  view.rerender(view.rerenderApplications(applicationsProp([application(JOB_ID, 'accepted')])));

  await screen.findByRole('button', { name: 'Already applied: accepted' });
  expect(screen.queryByRole('button', { name: 'Already applied' })).toBeNull();
});
