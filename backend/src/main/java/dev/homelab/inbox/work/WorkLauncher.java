package dev.homelab.inbox.work;

import java.io.IOException;
import java.util.function.Consumer;
import java.util.function.IntConsumer;

/** Starts the process of a session. Tests pass a launcher that starts a fake claude; the real one is {@link ProcessLauncher}. */
public interface WorkLauncher {

    /**
     * What to start: the box conversation, the Claude session id, whether the session exists already ({@code resume}) and
     * whether the lookup may act (the switch "Kitt's lookup may act" at the time the process starts), and whether it may start subagents ("Kitt may run work": off keeps the Agent tools out of the process).
     */
    record Launch(long conversation, String session, boolean resume, boolean act, boolean runWork) {

        /** With the switch "Kitt may run work" on. */
        public Launch(long conversation, String session, boolean resume, boolean act) {
            this(conversation, session, resume, act, true);
        }
    }

    /** Starts the process; every stdout line goes to {@code onLine}, and {@code onExit} gets the exit code when it ends. */
    WorkProc start(Launch launch, Consumer<String> onLine, IntConsumer onExit) throws IOException;
}
