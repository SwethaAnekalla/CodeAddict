# CodeAddict

A coding-practice web app built by a team of two. The backend provides Flyway-managed
MySQL persistence, admin seeding, and JWT-based authentication under `/api/v1/auth`,
hardened with account lockout, per-IP rate limiting, strict JSON input handling, and
login timing mitigation. The frontend provides the React shell plus login, register,
and profile pages.

## Layout

- `backend/` — Java 21, Spring Boot, Maven wrapper. Feature packages:
  `com.codeaddict.user` (users domain/persistence/seeding), `com.codeaddict.auth`
  (JWT, CSRF/login/register/me endpoints, rate limiting, client-IP resolution,
  lockout policy), and `com.codeaddict.common` (config, Argon2/UTC/time beans,
  error envelope, request IDs).
- `frontend/` — React + TypeScript + Vite + Tailwind CSS + React Router.
- `worker/` — README-only placeholder for the future code-execution service.
- `docs/` — BRD and TDD PDFs (read-only reference only; never edit these files).

## Prerequisites (Windows)

- JDK 21 installed, with `JAVA_HOME` pointing at its installation root (for
  example, Temurin 21 on Windows: `C:\Program Files\Eclipse Adoptium\jdk-21.x.x-hotspot`)
- Docker Desktop running, with the project MySQL container listening on
  `localhost:3307` (check with `docker ps` — the port mapping must show
  `127.0.0.1:3307->3306/tcp`). This project never connects to port 3306 or any
  remote database.
- Node.js 20+ (LTS or newer) for the frontend.

Every new terminal must point `JAVA_HOME` at your JDK 21 installation first
(adjust the path to wherever JDK 21 lives on your machine):

```powershell
$env:JAVA_HOME="C:\path\to\jdk-21"
$env:Path="$env:JAVA_HOME\bin;$env:Path"
```

## Backend

Spring Boot does not load `.env` files automatically. Set the database, JWT, and
admin-seed values as environment variables in your PowerShell session before
starting the backend (names listed in `.env.example`; never commit real secrets).
`DB_URL` must point at the Docker MySQL on 3307 and name a database the credentials
may create/modify, e.g. `codeaddict`. On first boot Flyway applies V1 (`users` table),
V2 (one-row `admin_seed_lock` mutex table), and V3 (`failed_login_window_start` column);
the seeder then takes `SELECT ... FOR UPDATE` on the mutex row before deciding, so
concurrent instances can never exceed the two-admin cap, and inserts one ADMIN account
(Argon2id-hashed password; the raw value is never logged) if `ADMIN_EMAIL`/`ADMIN_PASSWORD`
are valid.

```powershell
cd backend
$env:SERVER_PORT="8081"
$env:DB_URL="jdbc:mysql://localhost:3307/codeaddict"
$env:DB_USERNAME="<your-db-user>"
$env:DB_PASSWORD="<your-db-password>"
$env:JWT_SECRET="<random-string-at-least-32-characters-long>"
$env:ADMIN_EMAIL="admin@example.com"
$env:ADMIN_PASSWORD="<choose-a-password-with-a-digit>"
$env:ADMIN_NAME="Admin"
.\mvnw.cmd spring-boot:run
```

The app listens on `http://localhost:8081`. `JWT_SECRET` is required and must be at
least 32 characters or startup fails.

Run the tests (Testcontainers starts its own throwaway `mysql:8.0` container;
your 3307 database and other containers are never touched, so Docker Desktop must be
running):

```powershell
cd backend
.\mvnw.cmd test
```

## Auth API endpoints and `/api/v1` base path

All auth endpoints live under `AuthController.BASE_PATH = /api/v1/auth`. Legacy
`/api/auth/*` paths are no longer mapped by `AuthController` (requests to them fall
through to security/default handling rather than reaching auth logic; an
unauthenticated request without a CSRF token is rejected by security before any 404).
`GET /actuator/health` is unchanged.

| Method | Path | Auth / CSRF requirements | Notes |
| --- | --- | --- | --- |
| `GET` | `/api/v1/auth/csrf` | Public | Returns `{ "csrfToken": ... }` and sets the non-HttpOnly `XSRF-TOKEN` cookie |
| `POST` | `/api/v1/auth/register` | Public; CSRF required | Registers a new account; 5/IP/hour rate limit |
| `POST` | `/api/v1/auth/login` | Public; CSRF required | Verifies credentials; 20/IP/min rate limit; account lockout |
| `POST` | `/api/v1/auth/logout` | CSRF required (endpoint itself is `permitAll`) | Clears JWT cookie and returns 204 No Content |
| `GET` | `/api/v1/auth/me` | Authenticated (JWT session cookie) | Returns current user profile; unauthenticated gets 401 `AUTHENTICATION_REQUIRED` |

CSRF protection uses `CookieCsrfTokenRepository` and is enabled for state-changing
requests; clients must obtain a token from `/api/v1/auth/csrf` (cookie `XSRF-TOKEN` or
the `csrfToken` response field) and send it in the `X-XSRF-TOKEN` header (see
`frontend/src/auth.ts`). Missing/invalid CSRF tokens return 403 `CSRF_FAILED`; missing
authentication on protected endpoints returns 401 `AUTHENTICATION_REQUIRED`. Error
responses use the envelope `{ "error": { "code", "message", "request_id", ... } }`.

### Unknown JSON fields (HTTP 400)

`spring.jackson.deserialization.fail-on-unknown-properties=true` is enabled globally,
and `LoginRequest` / `RegisterRequest` also declare `@JsonIgnoreProperties(ignoreUnknown = false)`.
Sending an unrecognized JSON property (for example `"admin": true`) on
`POST /api/v1/auth/login` or `POST /api/v1/auth/register`:

- Returns HTTP 400 with the standard error envelope: `error.code` =
  `VALIDATION_FAILED`, `error.message` = `"Malformed or invalid request"`, and
  `error.request_id` matching the `X-Request-ID` response header (`error.fields` is
  omitted because there are no per-field validation errors).
- Never leaks unknown field names, Jackson exception class names, or stack traces in
  the response body.
- Produces no side effects: no login/authentication, no user persisted, and no failed
  login attempt counted.

Normal Bean Validation errors (missing/invalid email, weak password, missing
`privacyNoticeAccepted`, etc.) continue to return HTTP 400 `VALIDATION_FAILED` with
their field-specific messages.

### Account lockout (per account, persisted in MySQL)

Configured under `app.lockout` (environment variables in parentheses):

- `LOCKOUT_MAX_ATTEMPTS` (default `5`): consecutive failures allowed within a window.
- `LOCKOUT_WINDOW` (default `10m`): fixed (non-rolling) window starting at the first
  failure. Later failures do not slide `failed_login_window_start` forward.
- `LOCKOUT_DURATION` (default `15m`): lock duration once `maxAttempts` is reached.

Behavior:

- On the Nth failure inside the window, the user is locked (`lockedUntil = now + duration`),
  `failedLoginWindowStart` is reset to `null`, and the API responds HTTP 429 with code
  `ACCOUNT_LOCKED`, `retry_after_seconds` (rounded up to whole seconds, minimum 1), and a
  matching `Retry-After` response header.
- While locked, login attempts return 429 `ACCOUNT_LOCKED` (even with the correct password).
  Locked attempts skip password-hash verification and do **not** extend `lockedUntil`.
- Once the lock expires, the next attempt starts a fresh failure window automatically.
- A successful login resets failure count, failure window start, and lock state.
- Only `ACTIVE` accounts accumulate failure counts. Non-active/deactivated accounts
  return generic 401 `INVALID_CREDENTIALS` and are never locked by password failures;
  account status is checked before lock state, so a lock placed before deactivation is
  not revealed as `429 ACCOUNT_LOCKED`.
- Unknown emails never lock anything and return the identical 401 `INVALID_CREDENTIALS`
  (`"Invalid email or password"`) as a wrong password on a real account.
- All lockout/window timestamps are evaluated against an injected `java.time.Clock`
  (`Clock.systemUTC()` in production; a mutable clock in tests), never wall-clock
  calls scattered through the service.

**BRD/TDD alignment and TDD internal discrepancy:** The defaults are a **10-minute
window, 15-minute lock, maximum 5 attempts**, matching **BRD FR-002** (Priority M: "5
failed attempts in 10 minutes lock the account for 15 minutes") and **TDD §5.1**. TDD
is internally inconsistent here: §12.2 defers to §12.7, whose table says "5 failures in
15 minutes, then a 15-minute lock", but §12.7 is explicitly **PROPOSED** ("Exact values
are PROPOSED and require tuning evidence (B-08)") in an unapproved DRAFT TDD. Until BRD
change control and B-08 tuning approve otherwise, code defaults follow the Priority-M
BRD. `LOCKOUT_WINDOW` remains runtime-configurable if product/BRD owners later approve
15m. The comment in Flyway migration `V3__failed_login_window_start.sql` mentions the
10-minute BRD text; V3 (like V1 and V2) is intentionally **not edited** so Flyway
checksums on existing databases remain valid. Window length is purely a runtime
configuration value compared against the `failed_login_window_start` column, so no
schema migration is required.

### Per-IP rate limiting (login and registration)

Configured under `app.rate-limit`:

- `POST /api/v1/auth/login`: `LOGIN_RATE_LIMIT_MAX_REQUESTS` (default `20`) per
  `LOGIN_RATE_LIMIT_WINDOW` (default `1m`) per client IP.
- `POST /api/v1/auth/register`: `REGISTER_RATE_LIMIT_MAX_REQUESTS` (default `5`) per
  `REGISTER_RATE_LIMIT_WINDOW` (default `1h`) per client IP.

Behavior:

- `RateLimitFilter` is registered in the Spring Security filter chain **before
  `CsrfFilter`** (and is disabled in the plain Servlet container `FilterRegistrationBean`
  so it never runs twice). Exceeding an IP limit is rejected before CSRF handling,
  JSON parsing, Bean Validation, database writes, or Argon2 hashing.
- Exceeded limits return HTTP 429 with code `RATE_LIMITED` and message
  `"Too many requests. Please try again later."`, plus `retry_after_seconds` and a
  `Retry-After` header. CORS `exposedHeaders` includes `Retry-After` alongside
  `X-Request-ID` so browser clients can read it.
- Windows are fixed and non-sliding: rejected requests do not extend the window, and
  `retry_after_seconds` reports the time remaining in the current window.
- Login rate limits count every attempt (successful, wrong password, unknown email,
  400 validation error, or 429 account lockout that passed the filter).
- Only `POST` to `/api/v1/auth/login` and `/api/v1/auth/register` is rate-limited, matched
  on the **decoded** request path via `PathPatternRequestMatcher` (the same matching
  model used by Spring Security and Spring MVC), so percent-encoded variants such as
  `/api/v1/auth/%6cogin` share the exact same bucket and cannot bypass limits. Other
  endpoints (`csrf`, `me`, `logout`), non-mapped variants such as trailing slashes, and
  non-`POST` requests (`GET`, `OPTIONS` preflight) are not limited.
- Distinction from account lockout: `RATE_LIMITED` is keyed by client IP and stored
  in memory; `ACCOUNT_LOCKED` is keyed by user account and persisted in MySQL. A
  locked account behind an allowed IP gets `ACCOUNT_LOCKED`; an over-limit IP gets
  `RATE_LIMITED` before credentials are checked.

**BRD/TDD requirements vs team decisions:** HTTP 429 with a retry indication comes from
BRD §31 ("Rate limit exceeded HTTP 429 with a retry time") and TDD §12.7 ("Limit breaches
return 429 with a retry hint"); HTTP 429 `ACCOUNT_LOCKED` with a retry time is also in TDD
§5.1 and §7.1. TDD §14.1 is only an error-code taxonomy (listing `RATE_LIMITED`). Neither
BRD nor TDD names the literal header `Retry-After` or body field `retry_after_seconds` —
those are this project's wire names implementing the required retry hint. For numeric
limits, **TDD §12.7 proposes `Login attempts per IP: 20 per minute`** (PROPOSED), which
matches the `20/min` login default here. **5 registration requests/hour/IP** is a team
decision: neither BRD nor TDD gives a numeric per-IP registration threshold (TDD §12.7's
`3 per hour` entry is password resets per account, out of MVP scope under BRD AUTH-08).

#### Client IP resolution and `TRUSTED_PROXIES` (anti-spoofing)

`TRUSTED_PROXIES` (property `app.rate-limit.trusted-proxies`) is a comma-separated list
of IP literals or IPv4/IPv6 CIDR ranges (for example `127.0.0.1,10.0.0.0/8,2001:db8::/32`).
Bare IPs are treated as `/32` (IPv4) or `/128` (IPv6). Invalid entries or out-of-range
prefixes fail fast with `IllegalArgumentException` at startup.

- **Default (`TRUSTED_PROXIES` empty):** no proxy is trusted. The limiter keys solely on
  the direct TCP peer (`request.getRemoteAddr()`). Both `X-Forwarded-For` and
  `X-Real-IP` are ignored, so direct clients cannot spoof their IP or rotate fake
  headers to bypass limits.
- **Behind a trusted reverse proxy:** `X-Forwarded-For` is only considered when the
  immediate peer `remoteAddr` matches a trusted IP/CIDR. `ClientIpResolver` walks the
  comma-separated `X-Forwarded-For` chain **right to left**, skipping trusted proxy
  hops and selecting the first untrusted IP. This ignores attacker-prepended leftmost
  entries while honoring the client address appended by your trusted proxy.
- If `X-Forwarded-For` is missing/blank, contains only trusted IPs, or contains a
  malformed hop before an untrusted client is found, resolution safely falls back to
  `remoteAddr`.
- Header values are parsed as strict IP literals (IPv4 or IPv6, optional brackets for
  IPv6); hostnames, ports-in-IPv4, and leading-zero octets are rejected, and addresses
  are canonicalized for map keys.
- Operational rule: set `TRUSTED_PROXIES` only to IP addresses/CIDR ranges of reverse
  proxies you control (load balancer, ingress, nginx) that you expect to sit directly
  in front of the backend.

#### In-memory / single-instance limitation

`IpRateLimiter` uses an in-process `ConcurrentHashMap`. When a map grows beyond 10,000
keys, expired windows are swept at most **once per minute** per map (guarded by an atomic
last-cleanup timestamp so concurrent requests do not all trigger full scans). Only
expired entries are removed — active counters are never evicted early, so flooding the
map cannot reset an attacker's live bucket. Counters are therefore:

- scoped to a single JVM instance — replicas do not share counters, so an effective
  limit across N replicas is roughly N times the configured per-instance value;
- reset on application restart.

This is intentional to avoid new infrastructure dependencies (no Bucket4j or Redis
added). Multi-instance production deployments should enforce shared rate limits at an
API gateway/load balancer or replace `IpRateLimiter` with a shared store.

### Unknown-email login timing protection

To reduce user enumeration via response timing:

- `AuthService` precomputes a single Argon2id `dummyPasswordHash` once at startup using
  the application's real `PasswordEncoder` (cost parameters match real user hashes).
- When an email is not found, `AuthService` runs `passwordEncoder.matches(rawPassword,
  dummyPasswordHash)` before returning `AuthResult.failedCredentials()` — the same
  401 `INVALID_CREDENTIALS` (`"Invalid email or password"`) result returned for a
  wrong password on an existing account.
- The dummy hash is computed from a fixed non-user constant string (never an existing
  password) once per application startup; Argon2 salting produces a fresh hash value
  each startup. It is never assigned to a `User`, never persisted, never logged, and
  never returned in any response.
- **Caveat (honest scope):** this mitigation reduces average timing differences for
  unknown-email lookups, but it does **not** eliminate timing differences and is **not**
  a constant-time guarantee (database lookup/index timing, row-lock acquisition, JIT
  compilation, GC pauses, and network jitter still vary).

## Frontend

```powershell
cd frontend
npm install
npm run build
npm run dev
```

`npm run build` runs `tsc --noEmit` (typecheck) and `vite build`. There is currently no
frontend unit-test runner configured in `package.json` (no `npm test` script); frontend
verification uses the TypeScript typecheck and production build.

Open the URL Vite prints (default `http://localhost:5173`). Vite's dev server proxies
`/api` requests to `http://localhost:8081` (see `frontend/vite.config.ts`), so
`frontend/src/auth.ts` uses a relative `API_BASE_PATH = '/api/v1'` for all auth calls
(`/api/v1/auth/csrf`, `/register`, `/login`, `/me`, `/logout`).

### Retry time display

When the backend returns `429 ACCOUNT_LOCKED` or `429 RATE_LIMITED`, the JSON envelope
includes `error.retry_after_seconds` and a matching `Retry-After` response header (also
CORS-exposed). `frontend/src/auth.ts` preserves this value on the thrown error (falling back
to the `Retry-After` header) and appends a human-readable retry time to the error message
shown by `LoginPage` and `RegisterPage`; existing error handling and styling are unchanged.

### Login page password visibility toggle

`frontend/src/pages/LoginPage.tsx` includes a show/hide toggle for the password field:

- The input has an associated `<label htmlFor="login-password">` (clicking the label
  focuses the input) and keeps `required` and its existing Tailwind classes (`pr-20`
  prevents text from overlapping the toggle button).
- The toggle is a `<button type="button">` so clicking it never submits the form.
- Accessibility: `aria-controls="login-password"` links it to the input and
  `aria-label` toggles between `"Show password"` and `"Hide password"` (matching the
  visible `Show` / `Hide` text), which screen readers announce on change.
- Submit and validation behavior are unchanged; password state is only cleared on a
  successful login navigation.

## Reference documents and branches

- BRD and TDD PDFs under `docs/BRD/` and `docs/TDD/` are reference-only specifications.
  They are never edited in code changes; where code follows a documented team decision
  for a value not fixed by an approved BRD/TDD requirement (such as the per-IP
  registration threshold), it is documented above.
- Never commit directly to `main`. Current authentication and security hardening work
  lives on `feature/auth-register-jwt` (PR #3 targeting `main`).

### Verified deviations from TDD v1.3 (DRAFT, not approved)

These are intentional implementation choices verified against the current code. Security
behavior has **not** been changed to match the draft TDD; each item requires explicit team
decision before any alignment change:

| Area | Implementation | TDD v1.3 | Decision required |
| --- | --- | --- | --- |
| Unauthenticated error code | `401 AUTHENTICATION_REQUIRED` (`SecurityConfig` authentication entry point) | §5.2 lists `401 UNAUTHENTICATED` | Keep `AUTHENTICATION_REQUIRED` or rename to `UNAUTHENTICATED` (client-visible code) |
| JWT lifetime | `JWT_EXPIRATION_MS` default `3600000` (1 hour), env-configurable (`application.yml`) | §5.2 and §18 state a 2-hour access token (AUTH-02, PROPOSED) | Confirm 1h default or raise to 2h; shorter lifetime is not a weakening |
| Logout authentication | `/api/v1/auth/logout` is `permitAll`, clears the JWT cookie and returns 204 (`SecurityConfig`) | §7.1 lists logout as `session` with `401` | Confirm stateless `permitAll` logout or require a valid session |

The error envelope shape (`{"error":{"code","message","request_id",...}}`) follows TDD §14.2,
and the 10-minute failed-attempt window follows the approved BRD FR-002 and TDD §5.1 as
documented under Account lockout above.
