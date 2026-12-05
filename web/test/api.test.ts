import { describe, it, expect, vi } from 'vitest';
import { createApi, ApiError } from '../src/lib/api';

interface Call {
  url: string;
  init: RequestInit;
}

// A fake fetch: records every call and answers with what `respond` returns.
function fakeFetch(respond: (call: Call) => Response | Promise<Response>) {
  const calls: Call[] = [];
  const fetchFn = async (input: RequestInfo | URL, init?: RequestInit): Promise<Response> => {
    const call: Call = { url: String(input), init: init ?? {} };
    calls.push(call);
    return respond(call);
  };
  return { fetchFn: fetchFn as typeof fetch, calls };
}

function json(body: unknown, status = 200, headers: Record<string, string> = {}): Response {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json', ...headers },
  });
}

function setup(
  respond: (call: Call) => Response | Promise<Response>,
  getToken: () => string | null = () => null,
) {
  const { fetchFn, calls } = fakeFetch(respond);
  const onUnauthorized = vi.fn();
  const api = createApi({ fetchFn, getToken, onUnauthorized });
  return { api, calls, onUnauthorized };
}

// Resolves with the thrown value, or fails the test if the call succeeds.
async function rejectionOf(run: () => Promise<unknown>): Promise<unknown> {
  try {
    await run();
  } catch (error) {
    return error;
  }
  throw new Error('expected the call to fail');
}

const JOB_ID = '0b6f1c2e-3d4a-4b5c-8d6e-7f8a9b0c1d2e';
const APP_ID = '1c7a2d3f-4e5b-4c6d-9e7f-8a9b0c1d2e3f';
const NOTIF_ID = '20261201T120000000Z_0b6f1c2e-3d4a-4b5c-8d6e-7f8a9b0c1d2e';

const application = {
  id: APP_ID,
  job_id: JOB_ID,
  candidate_id: 'cand-1',
  recruiter_id: 'recr-1',
  status: 'submitted',
  created_at: '2026-12-01T12:00:00Z',
  updated_at: '2026-12-01T12:00:00Z',
};

describe('api', () => {
  it('login posts JSON to /auth/login and returns the body', async () => {
    const { api, calls } = setup(() => json({ access_token: 'tok-1', expires_in: 900 }));

    const out = await api.login('ana@example.com', 'pw-123');

    expect(out).toEqual({ access_token: 'tok-1', expires_in: 900 });
    expect(calls).toHaveLength(1);
    expect(calls[0]!.url).toBe('/auth/login');
    expect(calls[0]!.init.method).toBe('POST');
    expect(JSON.parse(String(calls[0]!.init.body))).toEqual({ email: 'ana@example.com', password: 'pw-123' });
  });

  it('a token is sent as Bearer only when getToken returns one', async () => {
    let token: string | null = null;
    const { api, calls } = setup(() => json({ items: [], next_cursor: null }), () => token);

    await api.listJobs({});
    expect(new Headers(calls[0]!.init.headers).has('Authorization')).toBe(false);

    token = 'tok-abc';
    await api.listJobs({});
    expect(new Headers(calls[1]!.init.headers).get('Authorization')).toBe('Bearer tok-abc');
  });

  it('a 401 calls onUnauthorized exactly once and throws ApiError 401', async () => {
    const { api, onUnauthorized } = setup(
      () => json({ title: 'Unauthorized', detail: 'token expired' }, 401),
      () => 'tok-1',
    );

    const error = await rejectionOf(() => api.getJob(JOB_ID));

    expect(error).toBeInstanceOf(ApiError);
    expect((error as ApiError).status).toBe(401);
    expect(onUnauthorized).toHaveBeenCalledTimes(1);
  });

  it('a 429 throws ApiError with retryAfter 7 from "Retry-After: 7"', async () => {
    const { api } = setup(() =>
      json({ title: 'Too Many Requests', detail: 'too many open streams' }, 429, { 'Retry-After': '7' }),
    );

    const error = await rejectionOf(() => api.getJob(JOB_ID));

    expect(error).toBeInstanceOf(ApiError);
    expect((error as ApiError).status).toBe(429);
    expect((error as ApiError).retryAfter).toBe(7);
  });

  it('a problem+json body fills title and detail', async () => {
    const body = JSON.stringify({ title: 'Conflict', detail: 'You already applied to this job' });
    const { api } = setup(
      () => new Response(body, { status: 409, headers: { 'Content-Type': 'application/problem+json' } }),
    );

    const error = (await rejectionOf(() => api.apply(JOB_ID))) as ApiError;

    expect(error).toBeInstanceOf(ApiError);
    expect(error.status).toBe(409);
    expect(error.title).toBe('Conflict');
    expect(error.detail).toBe('You already applied to this job');
  });

  it('a rejected fetch throws ApiError with status 0', async () => {
    const { api } = setup(async () => {
      throw new TypeError('Failed to fetch');
    });

    const error = await rejectionOf(() => api.getJob(JOB_ID));

    expect(error).toBeInstanceOf(ApiError);
    expect((error as ApiError).status).toBe(0);
  });

  it('listJobs puts limit and an encoded cursor in the query', async () => {
    const { api, calls } = setup(() => json({ items: [], next_cursor: null }));

    await api.listJobs({ limit: 10, cursor: 'abc+/= x&y' });

    const url = new URL(calls[0]!.url, 'http://localhost');
    expect(url.pathname).toBe('/jobs/');
    expect(url.searchParams.get('limit')).toBe('10');
    expect(url.searchParams.get('cursor')).toBe('abc+/= x&y');
  });

  it('search encodes q with spaces, &, quotes and unicode', async () => {
    const q = 'backend "senior" & Zürich';
    const { api, calls } = setup(() => json({ items: [], limit: 10, offset: 0 }));

    await api.search({ q });

    const url = new URL(calls[0]!.url, 'http://localhost');
    expect(url.pathname).toBe('/search/');
    expect(url.searchParams.get('q')).toBe(q);
  });

  it('getJob rejects an id with / or ? before any fetch', async () => {
    const { api, calls } = setup(() => json({}));

    expect(await rejectionOf(() => api.getJob('abc/def'))).toBeInstanceOf(Error);
    expect(await rejectionOf(() => api.getJob('abc?x=1'))).toBeInstanceOf(Error);
    expect(calls).toHaveLength(0);
  });

  it('apply posts {"job_id": id} to /applications/', async () => {
    const { api, calls } = setup(() => json(application, 201));

    const out = await api.apply(JOB_ID);

    expect(out.id).toBe(APP_ID);
    expect(calls).toHaveLength(1);
    expect(calls[0]!.url).toBe('/applications/');
    expect(calls[0]!.init.method).toBe('POST');
    expect(JSON.parse(String(calls[0]!.init.body))).toEqual({ job_id: JOB_ID });
  });

  it('decide posts {"decision":"accepted"} to /applications/<id>/decision', async () => {
    const { api, calls } = setup(() => json({ ...application, status: 'accepted' }));

    await api.decide(APP_ID, 'accepted');

    expect(calls).toHaveLength(1);
    expect(calls[0]!.url).toBe(`/applications/${APP_ID}/decision`);
    expect(calls[0]!.init.method).toBe('POST');
    expect(JSON.parse(String(calls[0]!.init.body))).toEqual({ decision: 'accepted' });
  });

  it('markRead rejects a malformed id before any fetch', async () => {
    const { api, calls } = setup(() => json({}));

    expect(await rejectionOf(() => api.markRead('not-an-id'))).toBeInstanceOf(Error);
    expect(await rejectionOf(() => api.markRead(NOTIF_ID.toUpperCase()))).toBeInstanceOf(Error);
    expect(await rejectionOf(() => api.markRead(`${NOTIF_ID}/x`))).toBeInstanceOf(Error);
    expect(calls).toHaveLength(0);

    // A well-formed id does reach the gateway, so the pattern is not rejecting everything.
    await api.markRead(NOTIF_ID);
    expect(calls).toHaveLength(1);
    expect(calls[0]!.url).toBe(`/notifications/${NOTIF_ID}/read`);
  });

  it('every POST with a body sends Content-Type application/json', async () => {
    const { api, calls } = setup(() => json(application, 201));

    await api.register('ana@example.com', 'pw-123', 'candidate');
    await api.login('ana@example.com', 'pw-123');
    await api.apply(JOB_ID);
    await api.decide(APP_ID, 'rejected');

    const withBody = calls.filter((c) => c.init.body !== undefined && c.init.body !== null);
    expect(withBody).toHaveLength(4);
    for (const call of withBody) {
      expect(call.init.method).toBe('POST');
      expect(new Headers(call.init.headers).get('Content-Type')).toBe('application/json');
    }
  });

  it('a null or empty cursor and offset are left out of the URL', async () => {
    const { api, calls } = setup(() => json({ items: [], next_cursor: null, limit: 10, offset: 0 }));

    await api.listJobs({ limit: 10, cursor: null });
    await api.listJobs({ limit: 10, cursor: '' });
    await api.listNotifications({ limit: 20, cursor: null });
    await api.listNotifications({ limit: 20, cursor: '' });
    await api.search({ q: 'backend' });
    await api.search({ q: 'backend', offset: undefined });

    expect(calls).toHaveLength(6);
    for (const call of calls) {
      const url = new URL(call.url, 'http://localhost');
      expect(url.searchParams.has('cursor')).toBe(false);
      expect(url.searchParams.has('offset')).toBe(false);
    }
  });

  it('a 401 from login throws ApiError 401 and does not call onUnauthorized', async () => {
    const { api, onUnauthorized } = setup(() => json({ title: 'Unauthorized', detail: 'bad credentials' }, 401));

    const error = await rejectionOf(() => api.login('ana@example.com', 'wrong'));

    expect(error).toBeInstanceOf(ApiError);
    expect((error as ApiError).status).toBe(401);
    expect(onUnauthorized).not.toHaveBeenCalled();
  });

  it('an empty-string token sends no Authorization header', async () => {
    const { api, calls } = setup(() => json({ items: [], next_cursor: null }), () => '');

    await api.listJobs({});

    expect(new Headers(calls[0]!.init.headers).has('Authorization')).toBe(false);
  });
  it('getUser gets /users/{id} and rejects an id that is not a UUID before any request', async () => {
    const USER_ID = '5c1d2e3f-aaaa-4bbb-8ccc-ddddeeeeffff';
    const { api, calls } = setup(() =>
      json({ id: USER_ID, display_name: 'Ada', bio: null, created_at: '2026-12-01T10:00:00Z', updated_at: '2026-12-01T10:00:00Z' }),
    );

    const out = await api.getUser(USER_ID);

    expect(out.display_name).toBe('Ada');
    expect(calls).toHaveLength(1);
    expect(calls[0]!.url).toBe(`/users/${USER_ID}`);
    expect(calls[0]!.init.method).toBe('GET');
    expect(() => api.getUser('../jobs/')).toThrow('invalid user id');
    expect(calls).toHaveLength(1);
  });

});
