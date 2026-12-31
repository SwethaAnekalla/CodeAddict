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
 * <p>Concurrency contract: every command drains stdout and stderr
 * concurrently on two reader threads so a full pipe can never block the child
 * process. Kept output is bounded by one thread-safe 64 KB pool shared by both
 * streams; a stream may use up to the whole pool minus a small reserve kept
 * for the other stream until that other stream reaches EOF. Bytes past the
 * pool are read and discarded. Every command runs with an explicit timeout;
 * on timeout or interruption the child is destroyed, its streams are closed,
 * and the reader threads are joined (then interrupted) before returning.
 *
 * <p>Beyond the shared pool, stderr always keeps a small tail buffer (the
 * last {@link #STDERR_TAIL_BYTES} of stderr), so the real end of stderr —
 * typically where an uncaught exception is reported — survives even when
 * stdout has flooded the whole pool. Per-stream drained/retained counters
 * feed reliable OUTPUT_LIMIT detection: truncation is concluded from bytes
 * actually drained past the cap, never from the size of the stored log alone
 * (docker log rotation can itself shrink what `docker logs` returns).
 */
final class DockerCli {

    private static final String DOCKER = "docker";
    static final long DEFAULT_CAP_BYTES = 64L * 1024;
    static final long STDERR_TAIL_BYTES = 8L * 1024;

    record CmdResult(int exitCode, String stdout, String stderr,
                     boolean timedOut, boolean truncated, long drainedBytes,
                     boolean stdoutTruncated, boolean stderrTruncated,
                     long stdoutDrainedBytes, long stderrDrainedBytes,
                     String stderrTail) {

        /** Compatibility constructor used by tests and legacy call sites. */
        CmdResult(int exitCode, String stdout, String stderr,
                  boolean timedOut, boolean truncated, long drainedBytes) {
            this(exitCode, stdout, stderr, timedOut, truncated, drainedBytes,
                    truncated, false, drainedBytes, 0, stderr);
        }
    }

    record LogsCapture(String text, boolean truncated, long drainedBytes,
                       long retainedBytes, boolean limitExceeded) {

        LogsCapture(String text, boolean truncated, long drainedBytes) {
            this(text, truncated, drainedBytes,
                    text.getBytes(StandardCharsets.UTF_8).length, truncated);
        }
    }

    private DockerCli() {
    }

    static CmdResult run(List<String> args) {
        return run(args, Duration.ofSeconds(60));
    }

    static CmdResult run(List<String> args, Duration timeout) {
        return runCommand(command(args), timeout, DEFAULT_CAP_BYTES);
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
        StreamStats stdoutStats = new StreamStats();
        StreamStats stderrStats = new StreamStats();
        DualCap cap = new DualCap(capBytes);
        TailBuffer stderrTail = new TailBuffer(STDERR_TAIL_BYTES);
        ByteArrayOutputStream stdoutBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream stderrBuf = new ByteArrayOutputStream();

        Thread stdoutReader = null;
        Thread stderrReader = null;
        boolean timedOut = false;
        boolean interrupted = false;
        boolean ioError = false;
        try {
            process = new ProcessBuilder(args).start();
            stdoutReader = reader("docker-cli-stdout", process.getInputStream(),
                    stdoutBuf, cap, true, truncated, stdoutStats, null);
            stderrReader = reader("docker-cli-stderr", process.getErrorStream(),
                    stderrBuf, cap, false, truncated, stderrStats, stderrTail);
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
            ioError = true;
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
        if (ioError) {
            stderrBuf.writeBytes(("docker command could not be started: "
                    + String.join(" ", args) + "\n").getBytes(StandardCharsets.UTF_8));
        }

        boolean stdoutTruncated = stdoutStats.isTruncated() || timedOut || interrupted || ioError;
        boolean stderrTruncated = stderrStats.isTruncated() || timedOut || interrupted || ioError;

        String stdoutText = stdoutBuf.toString(StandardCharsets.UTF_8).trim();
        String stderrPrefix = stderrBuf.toString(StandardCharsets.UTF_8).trim();
        String tailText = stderrTail.toString(StandardCharsets.UTF_8).trim();
        String stderrText = stderrPrefix;
        if (stderrTruncated && !tailText.isBlank() && !stderrPrefix.endsWith(tailText)) {
            stderrText = stderrPrefix + "\n[... stderr truncated; tail kept ...]\n" + tailText;
        }

        return new CmdResult(
                exitCode,
                stdoutText,
                stderrText,
                timedOut,
                truncated.get(),
                stdoutStats.drained + stderrStats.drained,
                stdoutTruncated,
                stderrTruncated,
                stdoutStats.drained,
                stderrStats.drained,
                tailText
        );
    }

    static String firstLine(CmdResult result, String fallback) {
        if (result.exitCode() != 0 || result.stdout().isBlank()) {
            return fallback;
        }
        return result.stdout().lines().findFirst().orElse(fallback);
    }

    static LogsCapture toLogsCapture(CmdResult result) {
        String combined = result.stdout() + result.stderr();
        boolean truncated = result.truncated() || result.timedOut();
        long retained = combined.getBytes(StandardCharsets.UTF_8).length;
        // Slack absorbs trimmed newlines/whitespace so a small, fully retained
        // output is never mistaken for a cap overrun; a real flood exceeds the
        // 64 KB cap by far more than this margin.
        final long TRIM_SLACK_BYTES = 64;
        boolean limitExceeded = truncated
                || result.drainedBytes() > retained + TRIM_SLACK_BYTES;
        if (result.exitCode() != 0) {
            return new LogsCapture(
                    combined + "\n[docker logs failed (exit " + result.exitCode()
                            + (result.timedOut() ? ", timed out" : "") + "): " + result.stderr() + "]",
                    truncated,
                    result.drainedBytes(),
                    retained,
                    limitExceeded);
        }
        return new LogsCapture(combined, truncated, result.drainedBytes(), retained, limitExceeded);
    }

    // --- helpers -------------------------------------------------------

    private record ReaderIO(InputStream stream, ByteArrayOutputStream buffer, DualCap cap,
                            boolean stdout, AtomicBoolean truncated, StreamStats stats,
                            TailBuffer tail) {
    }

    private static final class StreamStats {
        volatile long drained;
        volatile long retained;

        boolean isTruncated() {
            return drained > retained;
        }
    }

    /**
     * Fixed-size ring buffer that always retains the newest bytes written to
     * it, discarding the oldest. Used for stderr so the tail (where the JVM
     * and Python print uncaught exceptions) is kept even when the shared
     * output pool has been exhausted by a stdout flood.
     */
    static final class TailBuffer {
        private final byte[] buf;
        private int pos;
        private boolean full;

        TailBuffer(long capacityBytes) {
            this.buf = new byte[(int) Math.max(1, capacityBytes)];
        }

        synchronized void append(byte[] chunk, int off, int len) {
            for (int i = off; i < off + len; i++) {
                buf[pos] = chunk[i];
                pos = (pos + 1) % buf.length;
                if (pos == 0) {
                    full = true;
                }
            }
            if (len >= buf.length) {
                full = true;
            }
        }

        synchronized String toString(java.nio.charset.Charset charset) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(buf.length);
            if (full) {
                out.write(buf, pos, buf.length - pos);
            }
            if (full) {
                out.write(buf, 0, pos);
            } else {
                out.write(buf, 0, pos);
            }
            return out.toString(charset);
        }
    }

    private static Thread reader(String name, InputStream stream, ByteArrayOutputStream buffer,
                                 DualCap cap, boolean stdout, AtomicBoolean truncated,
                                 StreamStats stats, TailBuffer tail) {
        Thread thread = new Thread(
                () -> drainLoop(new ReaderIO(stream, buffer, cap, stdout, truncated, stats, tail)),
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
                io.stats().drained += read;
                int allowed = io.stdout() ? io.cap().takeStdout(read) : io.cap().takeStderr(read);
                if (allowed < read) {
                    io.truncated().set(true); // keep reading and discarding so pipes never fill
                }
                if (allowed > 0) {
                    synchronized (io.buffer()) {
                        io.buffer().write(chunk, 0, allowed);
                    }
                }
                if (io.tail() != null) {
                    io.tail().append(chunk, 0, read);
                }
            }
        } catch (IOException ignored) {
            // stream closed or process destroyed; stop draining
        } finally {
            io.stats().retained = io.buffer().size();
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

        private final AtomicLong pool = new AtomicLong();
        private final long reserve;
        private final AtomicBoolean stdoutDone = new AtomicBoolean(false);

        DualCap(long capBytes) {
            long cap = Math.max(2, capBytes);
            this.pool.set(cap);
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
