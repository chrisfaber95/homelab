package dev.homelab.inbox.forge;

import java.util.ArrayList;
import java.util.List;

/** The last lines of forge's log. Lines are numbered as forge numbers them, so a reader can ask for what it misses. */
public class ForgeLog {

    static final int KEEP = 1000;  // as many as forge keeps itself

    /** Lines from some number on, and the number of the line after them. */
    public record Part(List<Object> lines, long next) {}

    private final List<Object> lines = new ArrayList<>();
    private long next;

    ForgeLog() {}

    synchronized long next() {
        return next;
    }

    /** Lines that begin at number {@code from}. When that isn't where the log ends, forge's log is another one: start over. */
    synchronized void add(List<?> more, long from) {
        if (from != next) {
            lines.clear();
        }
        lines.addAll(more);
        next = from + more.size();
        if (lines.size() > KEEP) {
            lines.subList(0, lines.size() - KEEP).clear();
        }
    }

    /** At most {@code limit} lines from number {@code from} on. Beyond the end (a log that started over): all there is. */
    synchronized Part since(long from, int limit) {
        long first = next - lines.size();
        int begin = from > next ? 0 : (int) Math.max(0, from - first);
        int end = Math.min(lines.size(), begin + limit);
        return new Part(List.copyOf(lines.subList(begin, end)), first + end);
    }
}
