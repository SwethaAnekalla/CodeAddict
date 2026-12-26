# CodeAddict

A coding-practice web app built by a team of two. Day 2 setup delivers the
repository skeleton, the Spring Boot backend with Flyway-managed `users` table
and admin seeding, and the React shell with placeholder pages. Authentication,
problems, and the execution worker are out of scope for this phase.

## Layout

- `backend/` — Java 21, Spring Boot (pinned), Maven wrapper. Feature packages:
  `com.codeaddict.user` (users domain/persistence/seeding) and
  `com.codeaddict.common` (security, Argon2 encoder, UTC, utilities). The
  `auth` feature package arrives with the auth phase.
- `frontend/` — React + TypeScript + Vite + Tailwind CSS + React Router.
- `worker/` — README-only placeholder for the future code-execution service.
- `docs/` — BRD and TDD (reference only; do not edit).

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

Spring Boot does not load `.env` files automatically. Set the database and
admin-seed values as environment variables in your PowerShell session before
starting the backend (names listed in `.env.example`; never commit real
secrets).
`DB_URL` must point at the Docker MySQL on 3307 and name a database the
credentials may create/modify, e.g. `codeaddict`. On first boot Flyway creates the `users` table (V1) and the one-row
`admin_seed_lock` mutex table (V2); the seeder then takes `SELECT ... FOR UPDATE`
on that row before deciding, so concurrent instances can never exceed the
two-admin cap, and inserts one ADMIN account (Argon2id-hashed password; the
raw value is never logged) if `ADMIN_EMAIL`/`ADMIN_PASSWORD` are valid.

```powershell
cd backend
$env:SERVER_PORT="8081"
$env:DB_URL="jdbc:mysql://localhost:3307/codeaddict"
$env:DB_USERNAME="<your-db-user>"
$env:DB_PASSWORD="<your-db-password>"
$env:ADMIN_EMAIL="admin@example.com"
$env:ADMIN_PASSWORD="<choose-a-password-with-a-digit>"
$env:ADMIN_NAME="Admin"
.\mvnw.cmd spring-boot:run
```

The app listens on `http://localhost:8081`. Only `GET /actuator/health` is
permitted; every other endpoint is denied in this phase.

Run the tests (Testcontainers starts its own throwaway `mysql:8.0` container;
your 3307 database and other containers are never touched):

```powershell
cd backend
.\mvnw.cmd test
```

## Frontend

```powershell
cd frontend
npm install
npm run dev
```

Open the URL Vite prints (default `http://localhost:5173`). The layout renders
a Sidebar, Header, and main content with placeholder pages for Dashboard,
Problems, Submissions, Mistakes, Revisions, and Profile, and remains usable at
360px viewport width (the sidebar collapses into a header toggle).

## Branches

Day-2 work lives on `chore/day2-setup`; never commit to `main` directly.
