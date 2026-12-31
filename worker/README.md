# CodeAddict Worker (sandbox prototype)

Plain Java 21 / Maven prototype — no Spring, no database. It executes
hard-coded Python and Java samples inside throwaway containers by invoking
the local `docker` CLI through `ProcessBuilder`.

## Safety model per run

- One sample at a time; brand-new containers per run (no reuse). Java needs
  two (compile, then run); Python keeps its single container.
- Flags (every container, both languages):
  `--user 10001:10001 --cap-drop ALL --security-opt no-new-privileges:true
  --network none --read-only --tmpfs /tmp:rw,noexec,nosuid,size=16m --pids-limit 64
  --memory 256m --memory-swap 256m --cpus 1 --label codeaddict.job=<id>`
  plus `--log-opt max-size=1m --log-opt max-file=1` to bound log flooding on
  the Docker side. No hardening flag is ever loosened and nothing runs as
  root; if the non-root user cannot write the mounted job folder the run
  stops and reports SYSTEM_ERROR instead.
- Mounts: only the per-job folder under `worker/target/sandbox/<job>/` is
  mounted. The **compile** container is the only one with a writable mount
  (the job folder, so javac can emit `classes/`); the **run** containers see
  their folder read-only (Java: `classes/` at `/work:ro`; Python: code at
  `/code:ro`). The Docker socket is never mounted; port 3306 is never used.
- Images: `python:3.12-slim` and `eclipse-temurin:21-jdk` (source file
  `Main.java`, class `Main`). Image pulls get their own budget (`docker run`
  allows 10 minutes); inspect/kill/logs/rm commands carry shorter, explicit
  timeouts.
- Time limits: Python sample 5 s; Java compile container 10 s; Java run 2 s
  (configurable for the JVM only via `-Dcodeaddict.java.timelimit.ms=…` or
  `CODEADDICT_JAVA_TIME_LIMIT_MS`, JVM start included).
- Memory: container 256 MB with `--memory-swap 256m` (no extra swap); the
  Java heap is set to `-Xmx192m`, below the container limit, and reported in
  every Java run's output line. Output is capped at 64 KB.
- Deadline discipline: every inspect call is given only the time remaining
  before the phase deadline, so a slow daemon cannot push the total runtime
  past the limit. At the deadline the runner does one final state check with
  a short independent timeout using the container's StartedAt / FinishedAt to
  decide whether the sample actually finished in time. Only if it did not (or
  the state cannot be read) is docker kill issued and TIME_LIMIT reported.
- Every docker CLI call drains stdout and stderr concurrently with two
  reader threads under one thread-safe 64 KB shared pool: stdout may use the
  entire pool, while stderr may only draw down to a 4 KB reserve held for
  stdout until stdout reaches EOF. Bytes past the pool are read and discarded
  so neither pipe can ever fill and block the child. On timeout or
  interruption the child is destroyed, streams closed, and reader threads
  joined/interrupted.
- **stderr tail buffer:** the last 8 KB of stderr are always retained in a
  ring buffer regardless of the shared pool, so the real end of stderr —
  where uncaught exceptions are reported — survives even a stdout flood that
  consumed the whole pool.
- **Live output counting:** output metrics (drained bytes, truncation, and the
  retained text) come from a `docker logs -f` follower that starts the moment
  the container exists and ends when the container exits or is killed.
  Because the follower consumes bytes as the program writes them, json-file
  rotation (`max-size=1m max-file=1`) cannot shrink the count: a program that
  emitted 2 MB is classified OUTPUT_LIMIT even when rotation leaves well under
  64 KB stored for a post-hoc `docker logs`. A post-hoc `docker logs` call
  remains only as a fallback when the live follower itself fails, and that
  failure is reported as a host error. A regression test simulates rotation
  leaving ~50 KB stored while the live count sees 2 MB and requires
  OUTPUT_LIMIT.
- Output from `docker logs` is capped at 64 KB. OUTPUT_LIMIT detection uses
  the live follower's per-stream drained/retained counters, so both a ~100 KB
  finite output and a ~2 MB finite output are reliably classified
  OUTPUT_LIMIT when the program exits normally.
- `--rm` is deliberately not used: the runner inspects each container's exit
  code and `OOMKilled` state, then removes exactly its own containers (by
  the ID returned by `docker run -d`, falling back to the unique container
  name) in a `finally` block, with retries, a short polling window for
  late-created containers, and verification via `docker inspect` that the
  container is gone. The per-job folder on the host is deleted in the same
  `finally` block. Any cleanup failure is exposed in `RunOutcome.cleanupError()`
  without altering the execution result.
- Result codes: `OK`, `COMPILE_ERROR`, `RUNTIME_ERROR` (exception class
  reported), `TIME_LIMIT`, `MEMORY_LIMIT` (container OOM kill, or a
  JVM-reported `java.lang.OutOfMemoryError` on a non-zero exit — a program
  that merely prints that text and exits normally is not classified
  MEMORY_LIMIT), `OUTPUT_LIMIT`, and `SYSTEM_ERROR` (docker/compiler
  infrastructure failures, including a javac run that exceeds the 10 s compile
  limit, which is reported clearly and never as a compile error).
- **Program input (TDD 8.4):** samples may carry optional stdin. The worker
  writes it to a per-job `input.txt`, mounts it read-only into the run
  container only at `/input.txt`, and redirects the program's stdin there via
  a fixed, worker-built `sh -c` line (`exec java … -cp /work Main <
  /input.txt` / `exec python /code/main.py < /input.txt`) — never by placing
  input or student code inside the shell string. The input is capped at 1 MB
  measured in UTF-8 bytes; over-cap input aborts as SYSTEM_ERROR before any
  container starts. Null, blank, or absent input mounts and redirects
  nothing, so programs that read stdin get an immediate EOF and never hang.
  The input file disappears with the per-job folder in the runner's finally
  block. Both languages run as uid 10001 and read the file through that
  read-only mount with unchanged hardening flags. A backend-level 4 KB Run
  input limit is a later concern.
- Compile errors keep `Main.java:<line>:` line numbers, have container paths
  removed, and are trimmed to 2,000 characters (head and tail kept).
- Follow-ups (deliberately out of scope here): extracting the exception
  class for Python `RUNTIME_ERROR` results, and the backend's 4 KB Run-level
  stdin limit.
- **What runMs and the time limit each measure:** `runMs` is host wall-clock
  around the whole run phase — the `docker run -d` CLI round trip, container
  creation, status polling (50 ms granularity), exit-code/OOM/timing probes,
  and joining the live log follower — so it always exceeds the container's
  own lifetime. The time limit is enforced against the container's execution
  window: the phase records a wall-clock deadline Instant when the phase
  starts, and TIME_LIMIT is reported only when the container is still
  running at that deadline, or its Docker FinishedAt is missing or after the
  deadline Instant. A host-measured `runMs` slightly above the limit with a
  container FinishedAt within the deadline is therefore a correct OK.
  `WorkerPrototype` also exposes a `repeat-java-hello` mode that prints, per
  run, the Docker-reported StartedAt and FinishedAt, the duration between
  them, `runMs`, and the result.

## Samples

Python (unchanged limits): `hello`, `infinite-loop` (TIME_LIMIT),
`memory-hog` (MEMORY_LIMIT), `network-access`, `write-outside-tmp`
(real denial errors), `runtime-error` (RUNTIME_ERROR), `endless-print`
(TIME_LIMIT with capped output).

Java: `java-hello`, `java-compile-error` (COMPILE_ERROR with line number),
`java-infinite-loop` (TIME_LIMIT at 2 s), `java-memory-hog`
(MEMORY_LIMIT via JVM OutOfMemoryError), `java-output-flood-100k` and
`java-output-flood-2m` (OUTPUT_LIMIT, both exiting normally),
`java-runtime-exception` (RUNTIME_ERROR with exception class),
`java-network-access`, `java-write-outside-tmp` (real denial errors).

Stdin samples (both languages): `*-echo-stdin` (exact multi-line,
non-ASCII UTF-8 echo), `*-stdin-empty` (immediate EOF, no hang),
`*-stdin-large-unread` (~1 MB input ignored), `*-stdin-large-read`
(fully read; reports the exact UTF-8 byte count). Running the prototype
with `-Dexec.args=verify-stdin-echo` executes and checks all of these
against real Docker and prints PASS/FAIL per check.

Each report line prints language, compile time (Java), run time, result,
exit code, OOM flag, exception class when present, bytes drained vs. bytes
retained under the 64 KB cap, any cleanup error, and the retained output so
failure samples show the real underlying error.

## Run it (Windows)

```powershell
$env:JAVA_HOME="C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot"
$env:Path="$env:JAVA_HOME\bin;$env:Path"
cd worker
mvn -q compile exec:java
```

Requires Docker Desktop running with the `python:3.12-slim` and
`eclipse-temurin:21-jdk` images (both are pulled automatically on the first
run if absent).
