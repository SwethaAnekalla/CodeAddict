package com.codeaddict.worker;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Minimal wrapper around the local docker CLI via ProcessBuilder. Only ever
 * talks to this project's own containers (by name), never to the socket file
 * and never to any other container.
 */
final class DockerCli {

    private static final String DOCKER = "docker";
    private static final long SAFETY_BYTE_LIMIT = 512L * 1024 * 1024;

    record CmdResult(int exitCode, String stdout, String stderr) {
    }

    record LogsCapture(String text, boolean truncated, long totalBytes) {
    }

    private DockerCli() {
    }

    static CmdResult run(List<String> args) {
        Process process = null;
        try {
            process = new ProcessBuilder(command(args)).start();
            String stdout = readFully(process.getInputStream(), 1 << 16);
            String stderr = readFully(process.getErrorStream(), 1 << 16);
            boolean finished = process.waitFor(60, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                return new CmdResult(-1, stdout, "docker command timed out: " + String.join(" ", args));
            }
            return new CmdResult(process.exitValue(), stdout.trim(), stderr.trim());
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            return new CmdResult(-1, "", "docker command failed: " + String.join(" ", args) + " -> " + e);
        }
    }

    static String firstLine(CmdResult result, String fallback) {
        if (result.exitCode() != 0 || result.stdout().isBlank()) {
            return fallback;
        }
        return result.stdout().lines().findFirst().orElse(fallback);
    }

    /**
     * Streams "docker logs" for one container into a capped buffer. Container
     * stdout arrives on the docker CLI stdout stream and container stderr on
     * the docker CLI stderr stream; both are drained (so docker can never block
     * on a full pipe), stderr is appended into any remaining cap room so
     * Python tracebacks stay visible, and everything past the cap is discarded.
     */
    static LogsCapture streamLogs(String container, long capBytes, Duration maxWait)
            throws IOException {
        Process process = new ProcessBuilder(command(List.of("logs", container))).start();
        long deadline = System.nanoTime() + maxWait.toNanos();
        long total = 0;
        boolean truncated = false;

        ByteArrayOutputStream kept = new ByteArrayOutputStream();
        ByteArrayOutputStream stderrTail = new ByteArrayOutputStream();

        try (InputStream out = process.getInputStream();
             InputStream err = process.getErrorStream()) {
            byte[] buf = new byte[8192];
            int read;
            while ((read = out.read(buf)) >= 0) {
                if (read == 0) {
                    continue;
                }
                total += read;
                appendCapped(kept, buf, read, capBytes);
                if (kept.size() >= capBytes) {
                    truncated = true;
                }
                if (total > SAFETY_BYTE_LIMIT || System.nanoTime() > deadline) {
                    truncated = true;
                    break;
                }
            }
            while ((read = err.read(buf)) >= 0) {
                if (read == 0) {
                    continue;
                }
                total += read;
                appendCapped(stderrTail, buf, read, capBytes);
                if (total > SAFETY_BYTE_LIMIT || System.nanoTime() > deadline) {
                    truncated = true;
                    break;
                }
            }
        } catch (IOException e) {
            truncated = true;
        }

        byte[] errBytes = stderrTail.toByteArray();
        int room = (int) Math.max(0, capBytes - kept.size());
        int take = Math.min(room, errBytes.length);
        kept.write(errBytes, 0, take);
        if (errBytes.length > take) {
            truncated = true;
        }

        try {
            process.waitFor(30, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return new LogsCapture(kept.toString(StandardCharsets.UTF_8), truncated, total);
    }

    private static void appendCapped(ByteArrayOutputStream kept, byte[] chunk, int read, long capBytes) {
        int room = (int) Math.max(0, capBytes - kept.size());
        int take = Math.min(room, read);
        if (take > 0) {
            kept.write(chunk, 0, take);
        }
    }

    private static List<String> command(List<String> args) {
        // Prepend the binary; ProcessBuilder receives each argument as-is, no shell involved.
        List<String> cmd = new ArrayList<>(args.size() + 1);
        cmd.add(DOCKER);
        cmd.addAll(args);
        return cmd;
    }

    private static String readFully(InputStream in, int cap) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int read;
        while ((read = in.read(buf)) >= 0) {
            if (out.size() + read > cap) {
                int room = cap - out.size();
                if (room > 0) {
                    out.write(buf, 0, room);
                }
                continue; // keep draining so the process cannot block on a full pipe
            }
            out.write(buf, 0, read);
        }
        return out.toString(StandardCharsets.UTF_8);
    }
}
