// @vitest-environment jsdom
import { it, expect, vi, beforeEach, afterEach, type Mock } from 'vitest';
import { render, screen, act, cleanup, waitFor } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { SessionProvider } from '../src/state/session';
import { LoginForm } from '../src/components/LoginForm';
import { ApiError, type Api, type ApiDeps } from '../src/lib/api';
import type { Role } from '../src/lib/types';

afterEach(cleanup);
beforeEach(() => sessionStorage.clear());

const NOW = Date.UTC(2026, 11, 2);

function b64url(text: string): string {
  return btoa(text).replace(/\+/g, '-').replace(/\//g, '_').replace(/=+$/, '');
}

// Three base64url parts; the payload carries sub, role and exp in seconds, far from the fake now.
function fakeJwt(sub: string, role: Role): string {
  const exp = Math.floor(NOW / 1000) + 30 * 86_400;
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

function renderLogin(h: ReturnType<typeof harness>, clock: ReturnType<typeof fakeClock>) {
  return render(
    <SessionProvider createApiFn={h.createApiFn} fetchFn={noNetwork} timers={clock}>
      <LoginForm />
    </SessionProvider>,
  );
}

async function fillCredentials(user: ReturnType<typeof userEvent.setup>, email: string, password: string) {
  await user.type(screen.getByLabelText('Email'), email);
  await user.type(screen.getByLabelText('Password'), password);
}

it('LoginForm shows the Problem detail on a 401 and a wait in seconds on a 429, and disables the button for that long', async () => {
  const api = fakeApi();
  api.login.mockRejectedValueOnce(new ApiError(401, 'Unauthorized', 'Invalid credentials', null));
  api.login.mockRejectedValueOnce(new ApiError(429, 'Too Many Requests', 'Too many requests', 7));
  const clock = fakeClock();
  renderLogin(harness(api), clock);
  const user = userEvent.setup();

  await fillCredentials(user, 'ana@example.com', 'secret-123');
  await user.click(screen.getByRole('button', { name: 'Log in' }));
  expect((await screen.findByRole('alert')).textContent).toBe('Invalid credentials');

  await user.click(screen.getByRole('button', { name: 'Log in' }));
  await screen.findByText('Too many attempts: wait 7 s');
  expect(screen.getByRole('alert').textContent).toBe('Too many attempts: wait 7 s');

  const submit = (): HTMLButtonElement => screen.getByRole('button', { name: 'Log in' }) as HTMLButtonElement;
  expect(submit().disabled).toBe(true);
  act(() => clock.advance(6999));
  expect(submit().disabled).toBe(true);
  act(() => clock.advance(1));
  expect(submit().disabled).toBe(false);
});

it('LoginForm register sends the chosen role', async () => {
  const api = fakeApi();
  const clock = fakeClock();
  renderLogin(harness(api), clock);
  const user = userEvent.setup();

  await user.click(screen.getByRole('button', { name: 'Create account' }));
  expect(screen.getByRole('heading', { name: 'Create account' })).toBeTruthy();
  await user.selectOptions(screen.getByLabelText('Role'), 'recruiter');
  await fillCredentials(user, 'rec@example.com', 'secret-456');
  await user.click(screen.getByRole('button', { name: 'Sign up' }));

  await waitFor(() => expect(api.login).toHaveBeenCalledTimes(1));
  expect(api.register).toHaveBeenCalledTimes(1);
  expect(api.register).toHaveBeenCalledWith('rec@example.com', 'secret-456', 'recruiter');
  expect(api.login).toHaveBeenCalledWith('rec@example.com', 'secret-456');
  expect(api.register.mock.invocationCallOrder[0]!).toBeLessThan(api.login.mock.invocationCallOrder[0]!);
});
