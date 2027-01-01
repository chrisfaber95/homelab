package dev.homelab.inbox.announce;

import dev.homelab.inbox.announce.AnnounceTexts.Composed;
import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.events.BoxEvent;
import dev.homelab.inbox.events.BoxEvents;
import dev.homelab.inbox.voice.VoiceSettings;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** When kitt was last open, and what it says when it opens again. */
final class Visits {

    private static final Logger LOG = LoggerFactory.getLogger(Visits.class);

    private final BoxEvents events;
    private final AnnounceStore store;
    private final AnnounceSettings settings;
    private final VoiceSettings voice;
    private final ConversationStore conversation;
    private final Clock clock;
    private final Supplier<Briefings> briefings;
    private final Presence presence = new Presence();
    private final Object visitLock = new Object();

    /** {@code briefings} may give null: the morning briefing is attached later. */
    Visits(BoxEvents events, AnnounceStore store, AnnounceSettings settings, VoiceSettings voice,
           ConversationStore conversation, Clock clock, Supplier<Briefings> briefings) {
        this.events = events;
        this.store = store;
        this.settings = settings;
        this.voice = voice;
        this.conversation = conversation;
        this.clock = clock;
        this.briefings = briefings;
    }

    Presence presence() {
        return presence;
    }

    /** A stream opened: returns its token. The first stream of a visit remembers when kitt was last open. */
    String streamOpened() {
        synchronized (visitLock) {
            boolean first = presence.count() == 0;
            String token = presence.opened();
            if (first) {
                store.put("visit_previous", store.get("last_seen").orElse(""));
                store.put("last_seen", events.now());
            }
            return token;
        }
    }

    void streamClosed(String token) {
        synchronized (visitLock) {
            if (presence.closed(token)) {
                store.put("last_seen", events.now());
            }
        }
    }

    /**
     * What kitt says when it opens: nothing ({@code greet: false}) within the same visit, within 30 minutes of the last one
     * on the same day, or while "Kitt speaks up" is off; otherwise what changed since the last visit grouped by kind,
     * without what was announced while kitt was open (or in an earlier greeting). Spoken with voice on; the greeting is
     * not counted in the cap and is not held back by quiet hours, since Chris just opened kitt. It may carry the
     * morning briefing that went to Discord (see {@link Briefings}).
     */
    Map<String, Object> greeting(String hint) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (!settings.speaksUp()) {
            out.put("greet", false);
            out.put("reason", "Kitt speaks up is off");
            return out;
        }
        synchronized (visitLock) {
            String prev = presence.count() > 0 ? store.get("visit_previous").orElse("") : store.get("last_seen").orElse("");
            String today = settings.day();
            Instant now = Instant.now(clock);
            Instant since = prev.isEmpty() ? null : Instant.parse(prev);
            boolean away = since == null || Duration.between(since, now).toMinutes() >= Announcer.GREETING_AWAY_MINUTES;
            boolean firstToday = !today.equals(store.get("greeted_day").orElse(""));
            String key = prev.isEmpty() ? "none" : prev;
            if (!(away || firstToday) || key.equals(store.get("greeted_for").orElse(""))) {
                out.put("greet", false);
                return out;
            }
            List<BoxEvent> changed = changedSince(since, now);
            String lang = settings.effectiveLanguage(hint);
            Composed c = AnnounceTexts.greeting(changed, lang);
            String text = c.text();
            Briefings b = briefings.get();
            LocalDate day = LocalDate.parse(today);
            Optional<String> brief = b == null ? Optional.empty() : b.unplayed(day);
            if (brief.isPresent()) {
                text = text + " " + brief.get();
                b.played(day);
            }
            store.put("greeted_day", today);
            store.put("greeted_for", key);
            out.put("greet", true);
            out.put("text", text);
            out.put("language", lang);
            out.put("spoken", voice.enabled());
            out.put("changed", changed.size());
            out.put("kinds", c.counts());
            out.put("briefing", brief.isPresent());
            out.put("away_minutes", since == null ? null : Duration.between(since, now).toMinutes());
            try {
                conversation.append("box", "announcer", "notification", text, null, "greeting:" + today + ":kitt");
            } catch (RuntimeException e) {
                LOG.warn("announcer: the greeting is not in the conversation: {}", e.toString());
            }
            return out;
        }
    }

    /** The events to greet with, oldest first: from the last visit on, at most 48 hours back, each claimed for the greeting. */
    private List<BoxEvent> changedSince(Instant since, Instant now) {
        Instant floor = now.minus(Duration.ofHours(48));
        Instant from = since == null || since.isBefore(floor) ? floor : since;
        List<BoxEvent> changed = new ArrayList<>();
        String stamp = events.now();
        for (BoxEvent e : events.recent(500)) {
            if (e.test() || !Instant.from(OffsetDateTime.parse(e.at())).isAfter(from)) {
                continue;
            }
            Optional<String> claim = store.claimOf(e.id());
            if (claim.isPresent() && (claim.get().equals("kitt") || claim.get().equals("greeting"))) {
                continue;
            }
            store.claim(e.id(), "greeting", stamp);  // no-op for one claimed before (Discord, off)
            changed.add(e);
        }
        changed.sort(Comparator.comparing(BoxEvent::at));
        return changed;
    }
}
