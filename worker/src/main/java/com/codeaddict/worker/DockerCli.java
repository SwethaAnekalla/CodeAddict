package com.codeaddict.worker;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Minimal wrapper around the local docker CLI via ProcessBuilder. Only ever
 * talks to this project's own containers (by name), never to the socket file
 * and never to any other container.
 *
 * Concurrency contract (PR review fix): every command drains stdout and
 * stderr concurrently on two reader threads so a full pipe can never block
 * the child process. Kept output is bounded by one thread-safe 64 KB pool
 * shared by both streams; a stream may use up to the whole pool minus a small
 * reserve kept for the other stream, and that reserve is returned to the pool
 * when the other stream reaches EOF. Bytes past the pool are read and
 * discarded. Every command runs with an explicit timeout; on timeout or
 * interruption the child is destroyed, its streams are closed, and the reader
 * threads are joined (then interrupted) before returning.
 */
final class DockerCli {

    private static final String DOCKER = "docker";

    record CmdResult(int exitCode, String stdout, String stderr,
                     boolean timedOut, boolean truncated, long drainedBytes) {
    }

    record LogsCapture(String text, boolean truncated, long totalBytes) {
    }

    private DockerCli() {
    }

    static CmdResult run(List<String> args) {
        return run(args, Duration.ofSeconds(60));
    }

    static CmdResult run(List<String> args, Duration timeout) {
        return runCommand(command(args), timeout, 64L * 1024);
    }

    /**
     * Executes one command (docker-prefixed by the wrappers above) and drains
     * both streams concurrently under the shared output pool. The raw arg list
     * is used verbatim so tests can exercise this path with a plain java
     * process.
     */
    static CmdResult runCommand(List<String> args, Duration timeout, long capBytes) {
        Process process = null;
        AtomicBoolean truncated = new AtomicBoolean(false);
        AtomicLong drained = new AtomicLong(0);
        DualCap cap = new DualCap(capBytes);
        ByteArrayOutputStream stdoutBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream stderrBuf = new ByteArrayOutputStream();

        Thread stdoutReader = null;
        Thread stderrReader = null;
        boolean timedOut = false;
        boolean interrupted = false;
        try {
            process = new ProcessBuilder(args).start();
            stdoutReader = reader("docker-cli-stdout", process.getInputStream(),
                    stdoutBuf, cap, true, truncated, drained);
            stderrReader = reader("docker-cli-stderr", process.getErrorStream(),
                    stderrBuf, cap, false, truncated, drained);
            stdoutReader.start();
            stderrReader.start();

            boolean finished = process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS);
            if (!finished) {
                timedOut = true;
            }
        } catch (InterruptedException e) {
            interrupted = true;
            Thread.currentThread().interrupt();
        } catch (IOException e) {
            truncated.set(true);
        } finally {
            if (timedOut || interrupted) {
                // Destroy the OS process first so the pipe is broken from the
                // OS side — this unblocks any pending read() in the reader threads
                // on Windows. Closing the Java stream handles afterwards is belt-and-suspenders.
                if (process != null) {
                    process.destroyForcibly();
                }
                closeQuietly(process);
                // Now join with a short deadline; threads should wake quickly once
                // the OS process is dead and the pipe is closed.
                joinThenInterrupt(stdoutReader);
                joinThenInterrupt(stderrReader);
            } else {
                // Normal exit: join readers to flush buffers before returning.
                joinThenInterrupt(stdoutReader);
                joinThenInterrupt(stderrReader);
            }
        }

        int exitCode = timedOut || interrupted ? -1 : safeExitCode(process);
        if (timedOut) {
            truncated.set(true);
            stderrBuf.writeBytes(("docker command timed out after " + timeout + ": "
                    + String.join(" ", args) + "\n").getBytes(StandardCharsets.UTF_8));
        }
        if (interrupted) {
            truncated.set(true);
            stderrBuf.writeBytes(("docker command interrupted: "
                    + String.join(" ", args) + "\n").getBytes(StandardCharsets.UTF_8));
        }
        return new CmdResult(
                exitCode,
                stdoutBuf.toString(StandardCharsets.UTF_8).trim(),
                stderrBuf.toString(StandardCharsets.UTF_8).trim(),
                timedOut,
                truncated.get(),
                drained.get()
        );
    }

    static String firstLine(CmdResult result, String fallback) {
        if (result.exitCode() != 0 || result.stdout().isBlank()) {
            return fallback;
        }
        return result.stdout().lines().findFirst().orElse(fallback);
    }

    /**
     * Reads the logs of one container. Container stdout arrives on the docker
     * CLI stdout stream and container stderr on its stderr stream; both are
     * drained concurrently under the shared pool, so the combined text stays
     * within the cap while Python tracebacks (stderr) keep their reserve.
     */
    static LogsCapture streamLogs(String container, long capBytes, Duration maxWait) {
        CmdResult result = runCommand(command(List.of("logs", container)), maxWait, capBytes);
        String combined = result.stdout() + result.stderr();
        boolean truncated = result.truncated() || result.timedOut();
        if (result.exitCode() != 0) {
            return new LogsCapture(
                    combined + "\n[docker logs failed (exit " + result.exitCode()
                            + (result.timedOut() ? ", timed out" : "") + "): " + result.stderr() + "]",
                    truncated,
                    result.drainedBytes()
            );
        }
        return new LogsCapture(combined, truncated, result.drainedBytes());
    }

    // --- helpers -------------------------------------------------------

    private record ReaderIO(InputStream stream, ByteArrayOutputStream buffer, DualCap cap,
                            boolean stdout, AtomicBoolean truncated, AtomicLong drained) {
    }

    private static Thread reader(String name, InputStream stream, ByteArrayOutputStream buffer,
                                 DualCap cap, boolean stdout, AtomicBoolean truncated,
                                 AtomicLong drained) {
        Thread thread = new Thread(
                () -> drainLoop(new ReaderIO(stream, buffer, cap, stdout, truncated, drained)),
                name);
        thread.setDaemon(true);
        return thread;
    }

    private static void drainLoop(ReaderIO io) {
        byte[] chunk = new byte[8192];
        try (InputStream in = io.stream()) {
            int read;
            while ((read = in.read(chunk)) >= 0) {
                if (read == 0) {
                    continue;
                }
                io.drained().addAndGet(read);
                int allowed = io.stdout() ? io.cap().takeStdout(read) : io.cap().takeStderr(read);
                if (allowed < read) {
                    io.truncated().set(true); // keep reading and discarding so pipes never fill
                }
                if (allowed > 0) {
                    synchronized (io.buffer()) {
                        io.buffer().write(chunk, 0, allowed);
                    }
                }
            }
        } catch (IOException ignored) {
            // stream closed or process destroyed; stop draining
        } finally {
            if (io.stdout()) {
                io.cap().markStdoutDone();
            } else {
                io.cap().markStderrDone();
            }
        }
    }

    /**
     * Thread-safe shared cap for both streams. stdout may draw from the whole
     * pool; stderr may only draw down to a small reserve kept for stdout
     * until stdout reaches EOF (which releases it). This keeps the combined
     * output within one cap while guaranteeing: a stdout-only flood keeps the
     * entire cap, and a stderr flood still leaves room for a late stdout
     * marker or a traceback's stdout counterpart.
     */
    private static final class DualCap {
        private static final long RESERVE_BYTES = 4L * 1024;

        private final AtomicLong pool;
        private final long reserve;
        private final AtomicBoolean stdoutDone = new AtomicBoolean(false);

        DualCap(long capBytes) {
            long cap = Math.max(2, capBytes);
            this.pool = new AtomicLong(cap);
            this.reserve = Math.min(RESERVE_BYTES, cap / 4);
        }

        int takeStdout(int len) {
            return take(len, false);
        }

        int takeStderr(int len) {
            return take(len, !stdoutDone.get());
        }

        void markStdoutDone() {
            stdoutDone.set(true);
        }

        void markStderrDone() {
            // no-op: stderr has no reserve to release
        }

        private int take(int len, boolean holdReserve) {
            while (true) {
                long current = pool.get();
                long guarded = holdReserve ? current - reserve : current;
                long allowed = Math.min(len, Math.max(0, guarded));
                if (pool.compareAndSet(current, current - allowed)) {
                    return (int) allowed;
                }
            }
        }
    }

    private static int safeExitCode(Process process) {
        if (process == null) {
            return -1;
        }
        try {
            return process.exitValue();
        } catch (IllegalThreadStateException e) {
            return -1;
        }
    }

    private static void joinThenInterrupt(Thread thread) {
        if (thread == null) {
            return;
        }
        try {
            thread.join(2_000);
            if (thread.isAlive()) {
                thread.interrupt();
                thread.join(1_000);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void closeQuietly(Process process) {
        if (process == null) {
            return;
        }
        try {
            process.getInputStream().close();
        } catch (IOException ignored) {
            // best effort
        }
        try {
            process.getErrorStream().close();
        } catch (IOException ignored) {
            // best effort
        }
    }

    private static List<String> command(List<String> args) {
        // Prepend the docker binary; ProcessBuilder receives each argument as-is, no shell involved.
        List<String> cmd = new ArrayList<>(args.size() + 1);
        cmd.add(DOCKER);
        cmd.addAll(args);
        return cmd;
    }
}
