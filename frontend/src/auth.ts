const API_BASE_PATH = '/api/v1';
const UNAUTHENTICATED_CODE = 'UNAUTHENTICATED';

export type User = {
  id: number;
  accountKey: string;
  email: string;
  displayName: string;
  role: 'STUDENT' | 'ADMIN';
  status: 'ACTIVE' | 'DEACTIVATED' | 'DELETED';
};

export type UnauthorizedListener = () => void;

const unauthorizedListeners = new Set<UnauthorizedListener>();

export function onUnauthorized(listener: UnauthorizedListener): () => void {
  unauthorizedListeners.add(listener);
  return () => {
    unauthorizedListeners.delete(listener);
  };
}

function notifyUnauthorized(): void {
  for (const listener of unauthorizedListeners) {
    listener();
  }
}

export type ApiError = {
  error?: {
    code?: string;
    message?: string;
    request_id?: string;
    retry_after_seconds?: number;
    fields?: Array<{ field: string; message: string }>;
  };
  message?: string;
  fieldErrors?: Record<string, string>;
};

export type AuthError = Error & {
  fieldErrors?: Record<string, string>;
  status?: number;
  code?: string;
  requestId?: string;
  retryAfterSeconds?: number;
};

export function formatAuthErrorMessage(err: unknown, fallback: string): string {
  const message = err instanceof Error && err.message ? err.message : fallback;
  const authError = err as AuthError | null | undefined;
  const retryAfterSeconds = authError?.retryAfterSeconds;
  if (
    (authError?.code === 'ACCOUNT_LOCKED' || authError?.code === 'RATE_LIMITED') &&
    typeof retryAfterSeconds === 'number' &&
    Number.isFinite(retryAfterSeconds) &&
    retryAfterSeconds > 0
  ) {
    const seconds = Math.ceil(retryAfterSeconds);
    return `${message} Retry in ${seconds === 1 ? '1 second' : `${seconds} seconds`}.`;
  }
  return message;
}

async function parseResponse<T>(res: Response): Promise<T> {
  const text = await res.text();
  let data: unknown = null;
  if (text) {
    try {
      data = JSON.parse(text) as unknown;
    } catch {
      data = null;
    }
  }
  if (!res.ok) {
    const err = (data ?? {}) as ApiError;
    const body = err.error;
    const message = body?.message || err.message || 'Request failed';
    const fieldErrors: Record<string, string> = {};
    for (const entry of body?.fields ?? []) {
      if (entry.field && !(entry.field in fieldErrors)) {
        fieldErrors[entry.field] = entry.message;
      }
    }
    const headerRetryAfter = Number(res.headers.get('Retry-After'));
    const bodyRetryAfter = body?.retry_after_seconds;
    const retryAfterSeconds =
      typeof bodyRetryAfter === 'number' && Number.isFinite(bodyRetryAfter) && bodyRetryAfter > 0
        ? bodyRetryAfter
        : Number.isFinite(headerRetryAfter) && headerRetryAfter > 0
          ? headerRetryAfter
          : undefined;
    const error = new Error(message) as AuthError;
    error.fieldErrors = Object.keys(fieldErrors).length > 0 ? fieldErrors : err.fieldErrors;
    error.status = res.status;
    error.code = body?.code;
    error.requestId = body?.request_id;
    error.retryAfterSeconds = retryAfterSeconds;
    throw error;
  }
  return data as T;
}

async function fetchCsrfToken(): Promise<string> {
  const res = await fetch(`${API_BASE_PATH}/auth/csrf`, { credentials: 'include' });
  const data = await parseResponse<{ csrfToken: string }>(res);
  return data.csrfToken;
}

async function request<T>(path: string, method: string, body?: unknown): Promise<T> {
  const headers: Record<string, string> = {};
  if (body !== undefined) {
    headers['Content-Type'] = 'application/json';
  }
  if (method !== 'GET' && method !== 'HEAD') {
    headers['X-XSRF-TOKEN'] = await fetchCsrfToken();
  }
  const res = await fetch(path, {
    method,
    headers,
    credentials: 'include',
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  if (res.status === 401 && !path.startsWith(`${API_BASE_PATH}/auth/logout`)) {
    let errorCode: string | undefined;
    try {
      errorCode = (JSON.parse(await res.clone().text()) as ApiError).error?.code;
    } catch {
      errorCode = undefined;
    }
    if (
      (errorCode === undefined || errorCode === UNAUTHENTICATED_CODE) &&
      !path.startsWith(`${API_BASE_PATH}/auth/login`) &&
      !path.startsWith(`${API_BASE_PATH}/auth/csrf`)
    ) {
      notifyUnauthorized();
    }
  }
  return parseResponse<T>(res);
}

export async function register(input: {
  name: string;
  email: string;
  password: string;
  privacyNoticeAccepted: boolean;
}): Promise<User> {
  return request<User>(`${API_BASE_PATH}/auth/register`, 'POST', input);
}

export async function login(input: { email: string; password: string }): Promise<User> {
  return request<User>(`${API_BASE_PATH}/auth/login`, 'POST', input);
}

export async function me(): Promise<User> {
  return request<User>(`${API_BASE_PATH}/auth/me`, 'GET');
}

export async function logout(): Promise<void> {
  try {
    await request<void>(`${API_BASE_PATH}/auth/logout`, 'POST');
  } catch (err) {
    if ((err as AuthError | null | undefined)?.status === 401) {
      return;
    }
    throw err;
  }
}
