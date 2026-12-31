import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';
import { dirname, resolve } from 'node:path';
import ts from 'typescript';

const here = dirname(fileURLToPath(import.meta.url));
const sourcePath = resolve(here, '../src/auth.ts');
const source = readFileSync(sourcePath, 'utf8');
const compiled = ts.transpileModule(source, {
  compilerOptions: { module: ts.ModuleKind.ESNext, target: ts.ScriptTarget.ES2022 },
}).outputText;
const auth = await import(`data:text/javascript;base64,${Buffer.from(compiled).toString('base64')}`);

function jsonResponse(status, body) {
  return new Response(body === undefined ? '' : JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

function mockFetch(handler) {
  const calls = [];
  globalThis.fetch = async (input, init) => {
    calls.push({ url: String(input), init });
    return handler(String(input), init);
  };
  return calls;
}

test('logout with 401 UNAUTHENTICATED resolves without notifying unauthorized listeners', async () => {
  let notified = 0;
  const unsubscribe = auth.onUnauthorized(() => {
    notified += 1;
  });
  const calls = mockFetch((url) => {
    if (url.endsWith('/api/v1/auth/csrf')) {
      return jsonResponse(200, { csrfToken: 'csrf-token' });
    }
    return jsonResponse(401, {
      error: { code: 'UNAUTHENTICATED', message: 'Authentication required', request_id: 'req_1' },
    });
  });

  try {
    await auth.logout();
    assert.equal(notified, 0);
    assert.deepEqual(
      calls.map((call) => call.url),
      ['/api/v1/auth/csrf', '/api/v1/auth/logout'],
    );
    assert.equal(calls[1].init.headers['X-XSRF-TOKEN'], 'csrf-token');
  } finally {
    unsubscribe();
  }
});

test('logout with 204 resolves and uses /api/v1/auth/logout with CSRF header', async () => {
  let notified = 0;
  const unsubscribe = auth.onUnauthorized(() => {
    notified += 1;
  });
  const calls = mockFetch((url) => {
    if (url.endsWith('/api/v1/auth/csrf')) {
      return jsonResponse(200, { csrfToken: 'csrf-token' });
    }
    return new Response(null, { status: 204 });
  });

  try {
    await auth.logout();
    assert.equal(notified, 0);
    assert.equal(calls[1].url, '/api/v1/auth/logout');
    assert.equal(calls[1].init.method, 'POST');
    assert.equal(calls[1].init.headers['X-XSRF-TOKEN'], 'csrf-token');
  } finally {
    unsubscribe();
  }
});

test('logout propagates non-401 errors', async () => {
  mockFetch((url) => {
    if (url.endsWith('/api/v1/auth/csrf')) {
      return jsonResponse(200, { csrfToken: 'csrf-token' });
    }
    return jsonResponse(403, {
      error: { code: 'CSRF_FAILED', message: 'Invalid CSRF token', request_id: 'req_2' },
    });
  });

  await assert.rejects(auth.logout(), (err) => {
    assert.equal(err.status, 403);
    assert.equal(err.code, 'CSRF_FAILED');
    return true;
  });
});

test('me with 401 UNAUTHENTICATED notifies unauthorized listeners', async () => {
  let notified = 0;
  const unsubscribe = auth.onUnauthorized(() => {
    notified += 1;
  });
  mockFetch(() =>
    jsonResponse(401, {
      error: { code: 'UNAUTHENTICATED', message: 'Authentication required', request_id: 'req_3' },
    }),
  );

  try {
    await assert.rejects(auth.me(), (err) => {
      assert.equal(err.status, 401);
      assert.equal(err.code, 'UNAUTHENTICATED');
      return true;
    });
    assert.equal(notified, 1);
  } finally {
    unsubscribe();
  }
});
