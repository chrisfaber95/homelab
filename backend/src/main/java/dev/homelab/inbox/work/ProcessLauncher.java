package dev.homelab.inbox.work;

import dev.homelab.inbox.core.ProcessCommandRunner;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.IntConsumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The real launcher: {@code sudo -n -u claude bin/homelab-kitt-work <conversation> act|read <session> new|resume} (or
 * {@code WORK_CMD} in place of the sudo line, for tests), the way {@code homelab-kitt-assist} was started. stdin stays
 * open between messages; stdout is stream-json, one object per line. stderr goes to a temp file (a full pipe would
 * stall Claude); its tail is logged when the process ends. Nothing here has a time limit.
 */
public final class ProcessLauncher implements WorkLauncher {

    private static final Logger LOG = LoggerFactory.getLogger(ProcessLauncher.class);

    private final List<String> base;
    private final ProcessCommandRunner killer;

    /** {@code base}: the command up to the arguments the launcher adds. */
    public ProcessLauncher(List<String> base) {
        this(base, 10);
    }

    /** {@code killAfterSeconds}: the grace between SIGTERM and SIGKILL when a tree is taken down (tests use a short one). */
    public ProcessLauncher(List<String> base, long killAfterSeconds) {
        this.base = List.copyOf(base);
        this.killer = new ProcessCommandRunner(killAfterSeconds);
    }

    @Override
    public WorkProc start(Launch launch, Consumer<String> onLine, IntConsumer onExit) throws IOException {
        if (Boolean.getBoolean(ProcessCommandRunner.DENY_PROPERTY)) {
            throw new IllegalStateException("real commands are not allowed in tests: " + base.get(0));
        }
        List<String> args = new ArrayList<>(base);
        args.add(String.valueOf(launch.conversation()));
        args.add(launch.act() ? "act" : "read");
        args.add(launch.session());
        args.add(launch.resume() ? "resume" : "new");
        args.add(launch.runWork() ? "work" : "nowork");
        Path err = Files.createTempFile("inbox-work", ".err");
        ProcessBuilder pb = new ProcessBuilder(args);
        pb.redirectError(err.toFile());
        Process p = pb.start();
        OutputStream in = p.getOutputStream();
        Thread reader = new Thread(() -> {
            try (BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    try {
                        onLine.accept(line);
                    } catch (RuntimeException e) {
                        LOG.error("kitt work {}: a line of the session could not be handled", launch.conversation(), e);
                    }
                }
            } catch (IOException e) {
                LOG.debug("kitt work {}: the output closed: {}", launch.conversation(), e.toString());
            }
        }, "work-out-" + launch.conversation());
        reader.setDaemon(true);
        reader.start();
        // The end of the process, not the end of its output: a tool child can hold the pipe open after Claude is gone.
        Thread waiter = new Thread(() -> {
            int code;
            try {
                code = p.waitFor();
                reader.join(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                code = -1;
            }
            String tail = tail(err);
            if (code != 0 && !tail.isEmpty()) {
                LOG.warn("kitt work {}: the session ended with exit {}: {}", launch.conversation(), code, tail);
            }
            try {
                Files.deleteIfExists(err);
            } catch (IOException ignored) {
                // a temp file
            }
            onExit.accept(code);
        }, "work-" + launch.conversation());
        waiter.setDaemon(true);
        waiter.start();
        return new WorkProc() {
            @Override
            public long pid() {
                return p.pid();
            }

            @Override
            public synchronized void write(String line) throws IOException {
                in.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                in.flush();
            }

            @Override
            public boolean alive() {
                return p.isAlive();
            }

            @Override
            public void kill() {
                killer.killTree(p, this::closeInput);
            }

            private void closeInput() {
                try {
                    in.close();
                } catch (IOException ignored) {
                    // already closed
                }
            }
        };
    }

    private static String tail(Path err) {
        try {
            String s = Files.readString(err, StandardCharsets.UTF_8).strip();
            return s.length() > 500 ? s.substring(s.length() - 500) : s;
        } catch (IOException e) {
            return "";
        }
    }
}
