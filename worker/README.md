# CodeAddict Worker (sandbox prototype)

Plain Java 21 / Maven prototype — no Spring, no database. It executes
hard-coded Python samples inside throwaway `python:3.12-slim` containers by
invoking the local `docker` CLI through `ProcessBuilder`.

## Safety model per run

- One sample at a time; one brand-new container per run (no reuse).
- Flags: `--user 10001:10001 --cap-drop ALL --security-opt no-new-privileges:true
  --network none --read-only --tmpfs /tmp:rw,noexec,nosuid,size=16m --pids-limit 64
  --memory 256m --memory-swap 256m --cpus 1 --label codeaddict.job=<id>`
  plus `--log-opt max-size=1m --log-opt max-file=1` to bound log flooding on
  the Docker side.
- Only the per-run code folder (under `worker/target/sandbox/<job>/`) is
  mounted, read-only, at `/code`. The Docker socket is never mounted; port 3306
  is never used.
- Time limit of 5 seconds applies to the sample only. Image pulls get their own
  longer budget (`docker run` allows 10 minutes); inspect/kill/logs/rm commands
  carry shorter, explicit timeouts.
- Every docker CLI call drains stdout and stderr concurrently with two reader
  threads under one thread-safe 64 KB shared pool: stdout may use the entire
  pool, while stderr may only draw down to a 4 KB reserve held for stdout
  until stdout reaches EOF. A stdout-only flood therefore keeps the full 64 KB,
  and a stderr flood still leaves room for a late stdout marker or traceback
  counterpart. Bytes past the pool are read and discarded so neither pipe can
  ever fill and block the child. On timeout or interruption the child is
  destroyed, streams closed, and reader threads joined/interrupted.
- Output from `docker logs` is capped at 64 KB; container stderr (tracebacks)
  is merged into the combined, capped text.
- `--rm` is deliberately not used: the runner inspects the container's exit
  code and `OOMKilled` state, then removes exactly its own container in a
  `finally` block, including on timeout, OOM, runtime-error, and `docker run`
  failure paths. Cleanup targets the container ID returned by `docker run -d`
  (falling back to the unique container name), retries with a short polling
  window when the daemon creates a container late or removal does not take
  effect immediately, and verifies via `docker inspect` that the container is
  actually gone. Any cleanup failure is exposed in `RunOutcome.cleanupError()`
  and reported in that sample's output without altering the execution result;
  a timed-out sample is still killed and its own container removed.

## Samples

1. `hello` — prints one line (expect OK).
2. `infinite-loop` — sleeps forever (expect TIMEOUT + kill).
3. `memory-hog` — allocates past the 256 MB limit (expect OOM_KILLED).
4. `network-access` — tries `example.com:80` (expect real socket error, non-zero exit).
5. `write-outside-tmp` — tries to create a file at `/` (expect real read-only-filesystem error, non-zero exit).
6. `runtime-error` — `1/0` traceback (expect FAILED, exit 1).
7. `endless-print` — floods stdout (expect TIMEOUT; capped output, bounded json-file log).

Each report line prints result kind, exit code, OOM flag, elapsed time, bytes
drained from `docker logs` vs. bytes retained under the 64 KB cap, any cleanup
error, and the retained output so failure samples show the real underlying error.

## Run it (Windows)

```powershell
$env:JAVA_HOME="C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot"
$env:Path="$env:JAVA_HOME\bin;$env:Path"
cd worker
mvn -q compile exec:java
```

Requires Docker Desktop running with the `python:3.12-slim` image (it is
pulled automatically on the first run if absent).
