import type {
  AppNotification,
  Application,
  Job,
  JobPage,
  NotificationPage,
  PublicUser,
  Role,
  SearchPage,
} from './types';

// A non-2xx answer (status from the gateway), or status 0 when the request never got an answer.
export class ApiError extends Error {
  status: number;
  title: string;
  detail: string;
  retryAfter: number | null;

  constructor(status: number, title: string, detail: string, retryAfter: number | null) {
    super(title);
    this.name = 'ApiError';
    this.status = status;
    this.title = title;
    this.detail = detail;
    this.retryAfter = retryAfter;
  }
}

export interface ApiDeps {
  fetchFn: typeof fetch;
  getToken: () => string | null;
  onUnauthorized: () => void;
}

// Same shape as services/notifications/src/notifications/inbox.py:13-15 (NOTIFICATION_ID), anchored.
export const NOTIFICATION_ID_PATTERN =
  /^[0-9]{8}T[0-9]{9}Z_[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;
const UUID_PATTERN = /^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/;

type QueryValue = string | number | null | undefined;

// Leaves out null, undefined and empty values: the gateway answers 400 to `cursor=` and `offset=`.
function withQuery(path: string, params: Record<string, QueryValue>): string {
  const search = new URLSearchParams();
  for (const [key, value] of Object.entries(params)) {
    if (value === null || value === undefined || value === '') continue;
    search.append(key, String(value));
  }
  const query = search.toString();
  return query === '' ? path : `${path}?${query}`;
}

function checkId(id: string, pattern: RegExp, what: string): string {
  if (!pattern.test(id)) {
    throw new Error(`invalid ${what} id`);
  }
  return id;
}

function isRecord(value: unknown): value is Record<string, unknown> {
  return typeof value === 'object' && value !== null;
}

function retryAfterOf(response: Response): number | null {
  const raw = response.headers.get('Retry-After');
  if (raw === null || raw.trim() === '') return null;
  const seconds = Number(raw);
  return Number.isFinite(seconds) ? seconds : null;
}

// Builds the ApiError from a problem+json body. A body that is not JSON keeps the defaults.
async function errorFrom(response: Response): Promise<ApiError> {
  let title = response.statusText || `HTTP ${response.status}`;
  let detail = '';
  try {
    const parsed: unknown = JSON.parse(await response.text());
    if (isRecord(parsed)) {
      if (typeof parsed.title === 'string') title = parsed.title;
      if (typeof parsed.detail === 'string') detail = parsed.detail;
    }
  } catch {
    // not JSON: keep the defaults
  }
  return new ApiError(response.status, title, detail, retryAfterOf(response));
}

export function createApi(deps: ApiDeps) {
  // Taken out of `deps` so it is called as a plain function (browsers reject a fetch with another `this`).
  const doFetch = deps.fetchFn;

  // `endsSession` is false for login and register: a 401 there means wrong credentials, not an expired session.
  async function request<T>(
    method: 'GET' | 'POST',
    path: string,
    body?: unknown,
    endsSession = true,
  ): Promise<T> {
    const headers: Record<string, string> = {};
    const token = deps.getToken();
    if (typeof token === 'string' && token !== '') {
      headers['Authorization'] = `Bearer ${token}`;
    }
    const init: RequestInit = { method, headers };
    if (body !== undefined) {
      headers['Content-Type'] = 'application/json';
      init.body = JSON.stringify(body);
    }

    let response: Response;
    try {
      response = await doFetch(path, init);
    } catch {
      throw new ApiError(0, 'Network error', 'The request did not reach the server', null);
    }

    if (response.status === 401 && endsSession) {
      deps.onUnauthorized();
    }
    if (!response.ok) {
      throw await errorFrom(response);
    }
    return (await response.json()) as T;
  }

  return {
    register(email: string, password: string, role: Role): Promise<{ id: string; email: string; role: Role }> {
      return request('POST', '/auth/register', { email, password, role }, false);
    },

    login(email: string, password: string): Promise<{ access_token: string; expires_in: number }> {
      return request('POST', '/auth/login', { email, password }, false);
    },

    listJobs(opts: { limit?: number; cursor?: string | null }): Promise<JobPage> {
      return request('GET', withQuery('/jobs/', { limit: opts.limit, cursor: opts.cursor }));
    },

    getJob(id: string): Promise<Job> {
      return request('GET', `/jobs/${checkId(id, UUID_PATTERN, 'job')}`);
    },

    search(opts: { q: string; limit?: number; offset?: number }): Promise<SearchPage> {
      return request('GET', withQuery('/search/', { q: opts.q, limit: opts.limit, offset: opts.offset }));
    },

    apply(jobId: string): Promise<Application> {
      return request('POST', '/applications/', { job_id: checkId(jobId, UUID_PATTERN, 'job') });
    },

    getUser(id: string): Promise<PublicUser> {
      return request('GET', `/users/${checkId(id, UUID_PATTERN, 'user')}`);
    },

    listMyApplications(limit = 50): Promise<Application[]> {
      return request('GET', withQuery('/applications/', { limit }));
    },

    getApplication(id: string): Promise<Application> {
      return request('GET', `/applications/${checkId(id, UUID_PATTERN, 'application')}`);
    },

    withdraw(id: string): Promise<Application> {
      return request('POST', `/applications/${checkId(id, UUID_PATTERN, 'application')}/withdraw`);
    },

    decide(id: string, decision: 'accepted' | 'rejected'): Promise<Application> {
      return request('POST', `/applications/${checkId(id, UUID_PATTERN, 'application')}/decision`, {
        decision,
      });
    },

    listNotifications(opts: { limit?: number; cursor?: string | null }): Promise<NotificationPage> {
      return request('GET', withQuery('/notifications/', { limit: opts.limit, cursor: opts.cursor }));
    },

    markRead(id: string): Promise<AppNotification> {
      return request(
        'POST',
        `/notifications/${checkId(id, NOTIFICATION_ID_PATTERN, 'notification')}/read`,
      );
    },
  };
}

export type Api = ReturnType<typeof createApi>;
