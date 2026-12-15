package dev.homelab.inbox.work;

import java.io.IOException;

/** One running {@code claude} session process of a conversation, as the working sessions see it (H-041). */
public interface WorkProc {

    /** The process id (of the wrapper that started claude; the tree below it goes with it on {@link #kill}). */
    long pid();

    /** One line (a stream-json message) to the process's stdin. */
    void write(String line) throws IOException;

    boolean alive();

    /** Takes the whole process tree down (H-040: no orphans) and waits until it is gone. */
    void kill();
}
