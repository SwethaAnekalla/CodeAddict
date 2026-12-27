export type User = {
  id: number;
  accountKey: string;
  email: string;
  displayName: string;
  role: 'STUDENT' | 'ADMIN';
  status: 'ACTIVE' | 'DEACTIVATED' | 'DELETED';
};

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
    const error = new Error(message) as Error & {
      fieldErrors?: Record<string, string>;
      status?: number;
      code?: string;
      requestId?: string;
    };
    error.fieldErrors = Object.keys(fieldErrors).length > 0 ? fieldErrors : err.fieldErrors;
    error.status = res.status;
    error.code = body?.code;
    error.requestId = body?.request_id;
    throw error;
  }
  return data as T;
}

async function fetchCsrfToken(): Promise<string> {
  const res = await fetch('/api/auth/csrf', { credentials: 'include' });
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
  return parseResponse<T>(res);
}

export async function register(input: {
  name: string;
  email: string;
  password: string;
  privacyNoticeAccepted: boolean;
}): Promise<User> {
  return request<User>('/api/auth/register', 'POST', input);
}

export async function login(input: { email: string; password: string }): Promise<User> {
  return request<User>('/api/auth/login', 'POST', input);
}

export async function me(): Promise<User> {
  return request<User>('/api/auth/me', 'GET');
}

export async function logout(): Promise<void> {
  await request<void>('/api/auth/logout', 'POST');
}
