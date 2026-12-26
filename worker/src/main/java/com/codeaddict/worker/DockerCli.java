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
 * the child process. Kept output is bounded by one shared, thread-safe byte
 * budget (64 KB by default) across both streams; everything past the budget
 * is read and discarded. Every command runs with an explicit timeout; on
 * timeout or interruption the child is destroyed, its streams are closed,
 * and the reader threads are joined (then interrupted) before returning.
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
     * both streams concurrently under a shared output budget. Raw arg list is
     * used verbatim so tests can exercise this path with a plain java
     * process.
     */
    static CmdResult runCommand(List<String> args, Duration timeout, long capBytes) {
        Process process = null;
        AtomicBoolean truncated = new AtomicBoolean(false);
        AtomicLong drained = new AtomicLong(0);
        SharedBudget stdoutBudget = new SharedBudget(capBytes / 2);
        SharedBudget stderrBudget = new SharedBudget(capBytes / 2);
        ByteArrayOutputStream stdoutBuf = new ByteArrayOutputStream();
        ByteArrayOutputStream stderrBuf = new ByteArrayOutputStream();

        Thread stdoutReader = null;
        Thread stderrReader = null;
        boolean timedOut = false;
        boolean interrupted = false;
        try {
            process = new ProcessBuilder(args).start();
            stdoutReader = reader("docker-cli-stdout", process.getInputStream(),
                    stdoutBuf, stdoutBudget, truncated, drained);
            stderrReader = reader("docker-cli-stderr", process.getErrorStream(),
                    stderrBuf, stderrBudget, truncated, drained);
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
                closeQuietly(process);
                if (process != null) {
                    process.destroyForcibly();
                }
            }
            joinThenInterrupt(stdoutReader);
            joinThenInterrupt(stderrReader);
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
     * drained concurrently under one shared budget, so the combined text
     * stays within the cap while Python tracebacks (stderr) remain visible.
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

    private record ReaderIO(InputStream stream, ByteArrayOutputStream buffer,
                            SharedBudget budget, AtomicBoolean truncated,
                            AtomicLong drained) {
    }

    private static Thread reader(String name, InputStream stream, ByteArrayOutputStream buffer,
                                 SharedBudget budget, AtomicBoolean truncated, AtomicLong drained) {
        Thread thread = new Thread(() -> drainLoop(new ReaderIO(stream, buffer, budget, truncated, drained)),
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
                int allowed = io.budget().take(read);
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
        }
    }

    /** Thread-safe shared cap across both streams. */
    private static final class SharedBudget {
        private final AtomicLong remaining;

        SharedBudget(long capBytes) {
            this.remaining = new AtomicLong(Math.max(0, capBytes));
        }

        /** Returns how many bytes of this chunk may be kept; 0..len. */
        int take(int len) {
            while (true) {
                long current = remaining.get();
                long allowed = Math.min(len, Math.max(0, current));
                if (remaining.compareAndSet(current, current - allowed)) {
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
