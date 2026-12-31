package dev.homelab.inbox.core;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * The real {@link CommandRunner}: a child process. At the deadline the process gets SIGTERM (a runner forwards it to
 * Claude) and ten seconds later SIGKILL, as {@code helpers.run_runner} does. stderr goes to a temp file, not a pipe: a
 * full stderr pipe would let Claude hang ({@code rounds.stream_claude}).
 */
public class ProcessCommandRunner implements CommandRunner {

    private static final long KILL_AFTER_SECONDS = 10;
    /** How long a killed tree gets to disappear from the process table. */
    private static final long GONE_WITHIN_SECONDS = 5;

    private final long killAfterSeconds;

    public ProcessCommandRunner() {
        this(KILL_AFTER_SECONDS);
    }

    /** {@code killAfterSeconds}: the grace between SIGTERM and SIGKILL at the deadline (tests use a short one). */
    public ProcessCommandRunner(long killAfterSeconds) {
        this.killAfterSeconds = killAfterSeconds;
    }

    /** Set by the Maven test run: the suite must never start a real process through this class. */
    public static final String DENY_PROPERTY = "inbox.commands.deny";

    @Override
    public Finished run(Command c) {
        if (Boolean.getBoolean(DENY_PROPERTY)) {
            throw new IllegalStateException("real commands are not allowed in tests: " + c.args().get(0));
        }
        Path err = null;
        Process p = null;
        try {
            err = Files.createTempFile("inbox-cmd", ".err");
            ProcessBuilder pb = new ProcessBuilder(c.args());
            pb.environment().putAll(c.env());
            if (c.dir() != null) {
                pb.directory(c.dir().toFile());
            }
            pb.redirectError(err.toFile());
            p = pb.start();
            final Process proc = p;
            if (c.stdin() != null) {
                try (var out = p.getOutputStream()) {
                    out.write(c.stdin().getBytes(StandardCharsets.UTF_8));
                } catch (IOException ignored) {
                    // the process ended before it read its input
                }
            } else {
                p.getOutputStream().close();
            }
            StringBuilder stdout = new StringBuilder();
            CompletableFuture<Void> reader = CompletableFuture.runAsync(() -> {
                try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = r.readLine()) != null) {
                        stdout.append(line).append('\n');
                        if (c.onLine() != null) {
                            c.onLine().accept(line);
                        }
                    }
                } catch (IOException ignored) {
                    // the stream closed with the process
                }
            });
            boolean timedOut = false;
            if (!p.waitFor(c.timeout().toMillis(), TimeUnit.MILLISECONDS)) {
                timedOut = true;
                killTree(p);
            }
            reader.join();
            return new Finished(p.exitValue(), stdout.toString(), Files.readString(err, StandardCharsets.UTF_8), timedOut);
        } catch (IOException e) {
            return new Finished(-1, "", String.valueOf(e.getMessage()), false);
        } catch (InterruptedException e) {
            if (p != null) { // stopped from outside (an idea run that is stopped or cut short): the process goes with it
                killTree(p);
            }
            Thread.currentThread().interrupt();
            return new Finished(-1, "", "interrupted", false);
        } finally {
            if (err != null) {
                try {
                    Files.deleteIfExists(err);
                } catch (IOException ignored) {
                    // a temp file
                }
            }
        }
    }

    /**
     * The process and everything it started must be gone (H-040): a plain {@code destroy} reached only the {@code sudo}
     * wrapper and left Claude running. The tree is listed first (children are re-parented once their parent dies), the
     * root gets SIGTERM (sudo relays it, and {@code homelab-kitt-assist} takes its process group down), and after the
     * grace period every process still left gets SIGKILL. Processes of another user cannot be signalled from here; those
     * that remain are reported through the log.
     */
    public void killTree(Process root) {
        killTree(root, () -> { });
    }

    /** As {@link #killTree(Process)}; {@code askToStop} (closing stdin) runs once the tree is listed: a root that exits at
     * once on it has no descendants left to find. */
    public void killTree(Process root, Runnable askToStop) {
        java.util.Set<ProcessHandle> tree = new java.util.LinkedHashSet<>();
        root.descendants().forEach(tree::add);
        askToStop.run();
        root.destroy();
        try {
            if (!root.waitFor(killAfterSeconds, TimeUnit.SECONDS)) {
                root.descendants().forEach(tree::add);
                root.destroyForcibly();
                root.waitFor();
            }
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(killAfterSeconds);
            while (System.nanoTime() < until && tree.stream().anyMatch(ProcessHandle::isAlive)) {
                Thread.sleep(50); // the trap of the wrapper is still working through its group
            }
            for (int round = 0; round < 3; round++) {
                // A copy: adding the descendants to `tree` while streaming over it threw the
                // ConcurrentModificationException that failed a stopped run (2026-12-15).
                for (ProcessHandle h : java.util.List.copyOf(tree)) {
                    if (h.isAlive()) {
                        h.descendants().forEach(tree::add);
                        h.destroyForcibly();
                    }
                }
                long gone = System.nanoTime() + TimeUnit.SECONDS.toNanos(GONE_WITHIN_SECONDS);
                while (System.nanoTime() < gone && tree.stream().anyMatch(ProcessHandle::isAlive)) {
                    Thread.sleep(50);
                }
                if (tree.stream().noneMatch(ProcessHandle::isAlive)) {
                    return;
                }
            }
        } catch (InterruptedException e) {
            root.destroyForcibly();
            tree.forEach(ProcessHandle::destroyForcibly);
            Thread.currentThread().interrupt();
            return;
        }
        org.slf4j.LoggerFactory.getLogger(ProcessCommandRunner.class).warn("still running after the kill: {}",
                tree.stream().filter(ProcessHandle::isAlive).map(h -> String.valueOf(h.pid())).toList());
    }
}
