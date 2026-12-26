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
- Time limit of 5 seconds: on expiry the runner issues `docker kill` on that
  container only.
- Output is streamed from `docker logs` (never buffered fully in memory) and
  capped at 64 KB; the stream is drained past the cap so docker cannot block.
- `--rm` is deliberately not used: the runner inspects the container's exit
  code and `OOMKilled` state, then removes exactly its own container in a
  `finally` block, including on failure paths.

## Samples

1. `hello` — prints one line (expect OK).
2. `infinite-loop` — sleeps forever (expect TIMEOUT + kill).
3. `memory-hog` — allocates past the 256 MB limit (expect OOM_KILLED).
4. `network-access` — tries `example.com:80` (expect real socket error, non-zero exit).
5. `write-outside-tmp` — tries to create a file at `/` (expect real read-only-filesystem error, non-zero exit).
6. `runtime-error` — `1/0` traceback (expect FAILED, exit 1).
7. `endless-print` — floods stdout (expect TIMEOUT; capped output, bounded json-file log).

Each report line prints result kind, exit code, OOM flag, elapsed time, and the
captured output so failure samples show the real underlying error.

## Run it (Windows)

```powershell
$env:JAVA_HOME="C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot"
$env:Path="$env:JAVA_HOME\bin;$env:Path"
cd worker
mvn -q compile exec:java
```

Requires Docker Desktop running with the `python:3.12-slim` image (it is
pulled automatically on the first run if absent).
