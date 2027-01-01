package dev.homelab.inbox.announce;

import dev.homelab.inbox.announce.Announcer.Delivery;
import dev.homelab.inbox.conversation.ConversationStore;
import java.time.Clock;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/** Makes an announcement, saves it, and sends it: as a conversation entry and down the open streams. */
final class Deliveries {

    private final AnnounceStore store;
    private final ConversationStore conversation;
    private final Presence presence;
    private final Clock clock;
    private final String kittUrl;
    private final List<Consumer<Delivery>> listeners = new CopyOnWriteArrayList<>();
    private final AtomicLong seq = new AtomicLong();

    Deliveries(AnnounceStore store, ConversationStore conversation, Presence presence, Clock clock, String kittUrl) {
        this.store = store;
        this.conversation = conversation;
        this.presence = presence;
        this.clock = clock;
        this.kittUrl = kittUrl.endsWith("/") ? kittUrl.substring(0, kittUrl.length() - 1) : kittUrl;
    }

    void listen(Consumer<Delivery> l) {
        listeners.add(l);
    }

    /** What is said, to whom, and whether aloud; {@code target} is {@code kitt} or {@code discord}. */
    record Message(String text, String lang, String target, boolean spoken, boolean test) {}

    /**
     * An announcement with the fields every kind has; {@code prefix} starts its id and says which kind it is.
     * {@code extra} are the fields of this kind alone. The caller may still change it before {@link #save}.
     */
    Map<String, Object> make(String prefix, String at, Message m, Map<String, Object> extra) {
        String id = prefix + Instant.now(clock).toEpochMilli() + "-" + seq.incrementAndGet();
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("id", id);
        a.put("at", at);
        a.put("test", m.test());
        a.putAll(extra);
        a.put("language", m.lang());
        a.put("kinds", Map.of());
        a.put("events", List.of());
        a.put("text", m.text());
        a.put("remark", null);
        a.put("needs_now", false);
        a.put("spoken", m.spoken());
        a.put("target", m.target());
        a.put("offers", List.of());
        a.put("link", kittUrl + "/?announcement=" + id);
        return a;
    }

    void save(Map<String, Object> a) {
        store.save(a);
    }

    /** The conversation is where it appears on screen; {@code ref} ends in the target, which the Discord bot filters on. */
    void note(Map<String, Object> a, String text, String ref) {
        conversation.append("box", "announcer", "notification", text, a.get("link").toString(), ref);
    }

    /** Down the open streams when kitt is its target; one of them may speak it. */
    void stream(Map<String, Object> a) {
        if ("kitt".equals(a.get("target"))) {
            Delivery d = new Delivery(a, (boolean) a.get("spoken") ? presence.speaker() : null);
            listeners.forEach(l -> l.accept(d));
        }
    }
}
