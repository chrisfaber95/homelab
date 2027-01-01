package dev.homelab.inbox.door;

import dev.homelab.inbox.door.KittStreams.Out;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** One open stream per kind, and what {@link KittStreams} remembers of it: where it is and what it was sent last. */
final class StreamSubs {

    private StreamSubs() {}

    abstract static class Sub {
        final String kind;
        final Out out;
        final AtomicBoolean closed = new AtomicBoolean();
        /** Set once the snapshot was sent: an update before it is skipped, the snapshot already holds it. */
        volatile boolean ready;

        Sub(String kind, Out out) {
            this.kind = kind;
            this.out = out;
        }
    }

    static final class HomeSub extends Sub {
        volatile Runnable leave;
        Map<String, String> items;
        String header;

        HomeSub(Out out) {
            super("home", out);
        }
    }

    static final class ChatSub extends Sub {
        long next;
        /** The kitt tab that opened it ({@code ?tab=}, H-037): typed answers are spoken in that tab only. */
        String tab;
        /** The run state last sent as {@code working} (H-041), as JSON: an update goes out only when it changed. */
        String working;

        ChatSub(Out out) {
            super("chat", out);
        }
    }

    /** The announcement stream (H-035): its open count is kitt's presence for the announcer. */
    static final class AnnounceSub extends Sub {
        String token;
        /** What its snapshot says of kitt itself ({@link TabStatus}), read before the snapshot is sent. */
        volatile Map<String, Object> status = Map.of();

        AnnounceSub(Out out) {
            super("announce", out);
        }
    }

    /** The sessions and jobs streams (H-040): what each sub last saw, by item id, as JSON; the next state is diffed against it. */
    static final class ListSub extends Sub {
        Map<String, String> seen = new LinkedHashMap<>();

        ListSub(String kind, Out out) {
            super(kind, out);
        }
    }

    static final class LogSub extends Sub {
        String key;
        int next;

        LogSub(Out out) {
            super("logs", out);
        }
    }
}
