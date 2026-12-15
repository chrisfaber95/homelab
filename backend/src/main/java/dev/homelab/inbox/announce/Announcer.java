package dev.homelab.inbox.announce;

import dev.homelab.inbox.announce.AnnounceTexts.Composed;
import dev.homelab.inbox.announce.AnnounceTexts.Offer;
import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.events.BoxEvent;
import dev.homelab.inbox.events.BoxEvents;
import dev.homelab.inbox.events.EventKind;
import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.voice.VoiceSettings;
import dev.homelab.inbox.voice.VoiceTurns;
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
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Turns box events into kitt's announcements (H-035). It listens for {@link ChangeBus.Kind#EVENT}, collects events into a
 * group, and when the group's window has passed ({@code windowSeconds} after its first event; a red health check flushes at
 * once) delivers one announcement for the group:
 * <ul>
 *   <li>every event is claimed first ({@code announced:<id>}, inserted once), so no event is announced twice, not after a
 *       restart, a reload or with several tabs; an event the greeting already carried is dropped from the group;
 *   <li>"Kitt speaks up" off: nothing is sent anywhere, the events are claimed as {@code off};
 *   <li>a tab open (an announcement stream, {@link Presence}): the announcement is a conversation entry marked {@code :kitt}
 *       and goes down the stream; none open: the entry is marked {@code :discord} and the Discord bot posts it;
 *   <li>spoken: only with kitt open and voice on; a red health check always, anything else not in quiet hours or the quiet
 *       control and while fewer than {@link #CAP} announcements were spoken that day;
 *   <li>test events (the fake feed) are shown on the stream only: never spoken, counted, written to the conversation or
 *       sent to Discord.
 * </ul>
 * No Claude call anywhere: the words come from {@link AnnounceTexts}.
 */
public class Announcer {

    public static final int CAP = 8;
    public static final int GREETING_AWAY_MINUTES = 30;
    private static final Logger LOG = LoggerFactory.getLogger(Announcer.class);

    /** An announcement for the open streams; {@code speaker} is the one stream token that may speak it, or null. */
    public record Delivery(Map<String, Object> announcement, String speaker) {}

    private final BoxEvents events;
    private final AnnounceStore store;
    private final AnnounceSettings settings;
    private final VoiceSettings voice;
    private final ConversationStore conversation;
    private final Clock clock;
    private final String kittUrl;
    private final long windowSeconds;
    private final Presence presence = new Presence();
    private final List<Consumer<Delivery>> listeners = new CopyOnWriteArrayList<>();
    private final AtomicLong seq = new AtomicLong();
    private final Object lock = new Object();
    private final Object visitLock = new Object();
    private final List<BoxEvent> pending = new ArrayList<>();
    private Instant windowStart;
    private volatile Briefings briefings;
    private volatile Predicate<String> resultPosted = id -> false;

    public Announcer(BoxEvents events, AnnounceStore store, AnnounceSettings settings, VoiceSettings voice,
                     ConversationStore conversation, Clock clock, String kittUrl, long windowSeconds) {
        this.events = events;
        this.store = store;
        this.settings = settings;
        this.voice = voice;
        this.conversation = conversation;
        this.clock = clock;
        this.kittUrl = kittUrl.endsWith("/") ? kittUrl.substring(0, kittUrl.length() - 1) : kittUrl;
        this.windowSeconds = windowSeconds;
    }

    public Presence presence() {
        return presence;
    }

    public AnnounceSettings settings() {
        return settings;
    }

    public void listen(Consumer<Delivery> l) {
        listeners.add(l);
    }

    /**
     * Which events already have their own line in the conversation (task, PR and CI results of work kitt started,
     * {@code results.ResultFollowups}): they are still grouped, shown on the stream and spoken under the same rules, but
     * the announcement does not write a second conversation entry for them.
     */
    public void results(Predicate<String> posted) {
        this.resultPosted = posted;
    }

    /** The briefing task sets this; see {@link Briefings}. */
    public void briefings(Briefings b) {
        this.briefings = b;
    }

    // ---- events in ----

    public void onChange(ChangeBus.Change c) {
        if (c.kind() == ChangeBus.Kind.EVENT) {
            events.find(c.key()).ifPresent(this::add);
        }
    }

    /** After a restart: events of the last 15 minutes nobody announced yet go into a new group. */
    public void recover() {
        Instant cutoff = Instant.now(clock).minus(Duration.ofMinutes(15));
        for (BoxEvent e : events.recent(200)) {
            if (!e.test() && Instant.from(OffsetDateTime.parse(e.at())).isAfter(cutoff) && store.claimOf(e.id()).isEmpty()) {
                add(e);
            }
        }
    }

    void add(BoxEvent e) {
        synchronized (lock) {
            if (pending.isEmpty()) {
                windowStart = Instant.now(clock);
            }
            if (pending.stream().noneMatch(p -> p.id().equals(e.id()))) {
                pending.add(e);
            }
            if (e.kind() == EventKind.HEALTH_RED) {
                flush();
            } else if (e.test() && Boolean.TRUE.equals(e.payload().get("flush"))) {
                flushTests();  // the post-deploy check does not wait for the window (bin/homelab-voice-check)
            }
        }
    }

    /** Called on a timer: delivers the group when its window has passed. */
    public void tick() {
        synchronized (lock) {
            if (!pending.isEmpty() && !Instant.now(clock).isBefore(windowStart.plusSeconds(windowSeconds))) {
                flush();
            }
        }
    }

    /** Delivers the pending test events now and leaves the real ones waiting for their window. */
    private void flushTests() {
        List<BoxEvent> test = pending.stream().filter(BoxEvent::test).toList();
        pending.removeAll(test);
        if (!test.isEmpty()) {
            try {
                deliver(test);
            } catch (RuntimeException ex) {
                LOG.error("announcer: could not deliver {} test events: {}", test.size(), ex.toString());
            }
        }
    }

    private void flush() {
        List<BoxEvent> all = new ArrayList<>(pending);
        pending.clear();
        List<BoxEvent> real = all.stream().filter(e -> !e.test()).toList();
        List<BoxEvent> test = all.stream().filter(BoxEvent::test).toList();
        for (List<BoxEvent> group : List.of(real, test)) {
            if (!group.isEmpty()) {
                try {
                    deliver(group);
                } catch (RuntimeException e) {
                    LOG.error("announcer: could not deliver a group of {}: {}", group.size(), e.toString());
                }
            }
        }
    }

    // ---- one group out ----

    private void deliver(List<BoxEvent> group) {
        String now = events.now();
        if (!settings.speaksUp()) {
            group.forEach(e -> store.claim(e.id(), "off", now));
            return;
        }
        boolean test = group.get(0).test();
        String target = test || presence.count() > 0 ? "kitt" : "discord";
        List<BoxEvent> fresh = group.stream().filter(e -> store.claim(e.id(), target, now)).toList();
        if (fresh.isEmpty()) {
            return;
        }
        String lang = settings.effectiveLanguage(null);
        Composed c = AnnounceTexts.compose(fresh, lang);
        boolean needsNow = fresh.stream().anyMatch(e -> e.kind() == EventKind.HEALTH_RED);
        boolean spoken = !test && target.equals("kitt") && voice.enabled()
                && (needsNow || (!settings.quiet() && store.countSpoken(settings.day(), CAP)));
        String id = "a" + Instant.now(clock).toEpochMilli() + "-" + seq.incrementAndGet();
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("id", id);
        a.put("at", now);
        a.put("test", test);
        a.put("language", lang);
        a.put("kinds", c.counts());
        a.put("events", fresh.stream().map(BoxEvent::id).toList());
        a.put("text", c.text());
        a.put("remark", c.remark());
        a.put("needs_now", needsNow);
        a.put("spoken", spoken);
        a.put("target", target);
        a.put("offers", c.offers().stream().map(Offer::toMap).toList());
        a.put("link", kittUrl + "/?announcement=" + id);
        store.save(a);
        List<BoxEvent> plain = test ? List.of() : fresh.stream().filter(e -> !resultPosted.test(e.id())).toList();
        if (!plain.isEmpty()) {
            // the conversation is where it appears on screen; the ref says where it was delivered, which is what the
            // Discord bot filters on: only ":discord" is posted. A result already has its own line there.
            String entry = plain.size() == fresh.size() ? c.text() : AnnounceTexts.compose(plain, lang).text();
            conversation.append("box", "announcer", "notification", entry, a.get("link").toString(),
                    "announce:" + id + ":" + target);
        }
        store.prune(Instant.now(clock).minus(Duration.ofDays(AnnounceStore.KEEP_DAYS)).toString());
        if (target.equals("kitt")) {
            Delivery d = new Delivery(a, spoken ? presence.speaker() : null);
            listeners.forEach(l -> l.accept(d));
        }
    }

    // ---- presence and the greeting ----

    /** A stream opened: returns its token. The first stream of a visit remembers when kitt was last open. */
    public String streamOpened() {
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

    public void streamClosed(String token) {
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
    public Map<String, Object> greeting(String hint) {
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
            boolean away = since == null || Duration.between(since, now).toMinutes() >= GREETING_AWAY_MINUTES;
            boolean firstToday = !today.equals(store.get("greeted_day").orElse(""));
            String key = prev.isEmpty() ? "none" : prev;
            if (!(away || firstToday) || key.equals(store.get("greeted_for").orElse(""))) {
                out.put("greet", false);
                return out;
            }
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
            String lang = settings.effectiveLanguage(hint);
            Composed c = AnnounceTexts.greeting(changed, lang);
            String text = c.text();
            Briefings b = briefings;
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

    // ---- the morning briefing ----

    /**
     * Delivers the morning briefing like an announcement, but outside the cap and the quiet hours (Chris chose its time):
     * with a kitt tab open it is a conversation entry marked {@code :kitt} and goes down the stream (spoken when voice is
     * on); otherwise the entry is marked {@code :discord} and the Discord bot posts it, and the greeting plays it the
     * first time kitt is opened ({@link Briefings}). Returns {@code kitt} or {@code discord}.
     */
    public String deliverBriefing(String day, String text, String lang) {
        String target = presence.count() > 0 ? "kitt" : "discord";
        String id = "b" + Instant.now(clock).toEpochMilli() + "-" + seq.incrementAndGet();
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("id", id);
        a.put("at", events.now());
        a.put("test", false);
        a.put("briefing", true);
        a.put("language", lang);
        a.put("kinds", Map.of());
        a.put("events", List.of());
        a.put("text", text);
        a.put("remark", null);
        a.put("needs_now", false);
        a.put("spoken", target.equals("kitt") && voice.enabled());
        a.put("target", target);
        a.put("offers", List.of());
        a.put("link", kittUrl + "/?announcement=" + id);
        store.save(a);
        conversation.append("box", "announcer", "notification", text, a.get("link").toString(), "briefing:" + day + ":" + target);
        if (target.equals("kitt")) {
            Delivery d = new Delivery(a, (boolean) a.get("spoken") ? presence.speaker() : null);
            listeners.forEach(l -> l.accept(d));
        }
        return target;
    }

    /**
     * Speaks the short version of an idea run's result (H-038). The full text is in the conversation already
     * ({@code IdeaDelivery} wrote it), so this makes an announcement only when something is to be spoken: a kitt tab is
     * open, voice is on, and neither quiet hours nor the quiet control are in force. Like the briefing it is outside the
     * daily cap (Chris asked for it) and not held back by the "Kitt speaks up" switch. Returns whether it was spoken.
     */
    public boolean speakIdea(String runId, String shortText, String lang, boolean cutShort) {
        if (presence.count() == 0 || !voice.enabled() || settings.quiet()) {
            return false;
        }
        String id = "i" + Instant.now(clock).toEpochMilli() + "-" + seq.incrementAndGet();
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("id", id);
        a.put("at", events.now());
        a.put("test", false);
        a.put("idea_run", runId);
        a.put("cut_short", cutShort);
        a.put("language", lang);
        a.put("kinds", Map.of());
        a.put("events", List.of());
        a.put("text", shortText);
        a.put("remark", null);
        a.put("needs_now", false);
        a.put("spoken", true);
        a.put("target", "kitt");
        a.put("offers", List.of());
        a.put("link", kittUrl + "/?announcement=" + id);
        store.save(a);
        Delivery d = new Delivery(a, presence.speaker());
        listeners.forEach(l -> l.accept(d));
        return true;
    }

    /**
     * Kitt says the weekly dinner plan is ready (H-039), like the briefing at the time Chris set: with a kitt tab open and
     * voice on it goes down the stream and is spoken, outside the daily cap and quiet hours (only the quiet control and
     * "Kitt speaks up" hold it back). The card itself is in the conversation already. Returns whether it was spoken.
     */
    public boolean speakPlanReady(String en, String nl) {
        if (!settings.speaksUp() || settings.quietControlActive() || presence.count() == 0 || !voice.enabled()) {
            return false;
        }
        String lang = settings.effectiveLanguage(null);
        String id = "m" + Instant.now(clock).toEpochMilli() + "-" + seq.incrementAndGet();
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("id", id);
        a.put("at", events.now());
        a.put("test", false);
        a.put("meal_plan", true);
        a.put("language", lang);
        a.put("kinds", Map.of());
        a.put("events", List.of());
        a.put("text", lang.equals("nl") ? nl : en);
        a.put("remark", null);
        a.put("needs_now", false);
        a.put("spoken", true);
        a.put("target", "kitt");
        a.put("offers", List.of());
        a.put("link", kittUrl + "/?announcement=" + id);
        store.save(a);
        Delivery d = new Delivery(a, presence.speaker());
        listeners.forEach(l -> l.accept(d));
        return true;
    }

    // ---- kitt's own actions (H-036) ----

    /**
     * What kitt needs to decide how to tell Chris about an action it took on its own: the H-035 rules as they stand now.
     */
    public Map<String, Object> rulesNow() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("speaks_up", settings.speaksUp());
        m.put("quiet_active", settings.quietControlActive());
        m.put("in_quiet_hours", settings.inQuietHours());
        m.put("spoken_today", store.spoken(settings.day()));
        m.put("daily_cap", CAP);
        return m;
    }

    /**
     * Posts the message kitt wrote after acting on its own, like an announcement: {@code channel} kitt puts it on the
     * stream (spoken only when kitt asked for it, voice is on, and the quiet control, quiet hours and the daily cap allow;
     * the box checks them again), {@code discord} writes it to the conversation for the Discord bot. A test message
     * (the post-deploy check) is shown on the stream only: never spoken, counted or sent to Discord. {@code offers} are
     * kept as given ({@code id}, {@code label}); kitt answers undo and stop itself. Returns {@code id}, {@code target}, {@code spoken}.
     */
    public Map<String, Object> deliverOwn(Map<String, String> text, boolean wantSpoken, String channel,
                                          List<Map<String, Object>> offers, String entry, boolean test) {
        String lang = settings.effectiveLanguage(null);
        String body = text.getOrDefault(lang, text.getOrDefault("en", text.values().stream().findFirst().orElse("")));
        String target = test || channel.equals("kitt") ? "kitt" : "discord";
        boolean spoken = !test && wantSpoken && target.equals("kitt") && voice.enabled() && !settings.quiet()
                && store.countSpoken(settings.day(), CAP);
        String id = "o" + Instant.now(clock).toEpochMilli() + "-" + seq.incrementAndGet();
        Map<String, Object> a = new LinkedHashMap<>();
        a.put("id", id);
        a.put("at", events.now());
        a.put("test", test);
        a.put("own", true);
        a.put("entry", entry);
        a.put("language", lang);
        a.put("kinds", Map.of());
        a.put("events", List.of());
        a.put("text", body);
        a.put("remark", null);
        a.put("needs_now", false);
        a.put("spoken", spoken);
        a.put("target", target);
        a.put("offers", offers);
        a.put("link", kittUrl + "/?announcement=" + id);
        store.save(a);
        if (!test) {
            conversation.append("box", "announcer", "notification", body, a.get("link").toString(), "own:" + id + ":" + target);
        }
        if (target.equals("kitt")) {
            Delivery d = new Delivery(a, spoken ? presence.speaker() : null);
            listeners.forEach(l -> l.accept(d));
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("target", target);
        out.put("spoken", spoken);
        return out;
    }

    // ---- reads for the stream and the routes ----

    /** What a (re)connecting stream starts with: the newest announcements, none of them to be spoken again. */
    public Map<String, Object> snapshot() {
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map<String, Object> a : store.recent(20)) {
            Map<String, Object> copy = new LinkedHashMap<>(a);
            copy.put("spoken", false);
            copy.put("replayed", true);
            list.add(copy);
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("announcements", list);
        m.put("settings", settings.state());
        return m;
    }

    // ---- offers ----

    /** What the offers can do on the box; the door implements it with kitt's permissions. */
    public interface OfferPorts {
        Outcome retry(long task);

        /** Starts an inbox task with this text. */
        Outcome startTask(String text);
    }

    public record Outcome(int status, Map<String, Object> body) {
        public static Outcome error(int status, String message) {
            return new Outcome(status, Map.of("error", message));
        }

        public boolean ok() {
            return status == 200;
        }
    }

    /**
     * Runs one offer of an announcement. It runs only after an explicit confirm: {@code tap}, or {@code voice} when
     * "Approve by voice" is on and {@code answer} is a spoken yes (H-033's rules; the read-back and the 30 s are the app's).
     * Nothing runs without it. An offer is taken once. "open it" starts nothing: it names the brief to open in the
     * existing approval, which has its own confirm.
     */
    public Outcome offer(String announcementId, String offerId, String confirm, String answer, OfferPorts ports) {
        if (confirm == null || confirm.isBlank()) {
            return Outcome.error(400, "an offer needs an explicit confirm: a tap, or a spoken yes");
        }
        if (confirm.equals("voice")) {
            if (!voice.approveByVoice()) {
                return Outcome.error(403, "approving by voice is off, so an offer takes a tap");
            }
            if (answer == null || !VoiceTurns.isYes(answer)) {
                return Outcome.error(403, "only a spoken yes confirms an offer");
            }
        } else if (!confirm.equals("tap")) {
            return Outcome.error(400, "confirm is tap or voice");
        }
        Map<String, Object> a = announcementId == null ? null : store.find(announcementId).orElse(null);
        Map<?, ?> offer = null;
        if (a != null && a.get("offers") instanceof List<?> l) {
            for (Object o : l) {
                if (o instanceof Map<?, ?> m && offerId != null && offerId.equals(m.get("id"))) {
                    offer = m;
                }
            }
        }
        if (offer == null) {
            return Outcome.error(404, "no such offer");
        }
        BoxEvent e = events.find(String.valueOf(offer.get("event"))).orElse(null);
        if (e == null) {
            return Outcome.error(404, "the event of this offer is gone");
        }
        String action = String.valueOf(offer.get("action"));
        String once = announcementId + ":" + offerId;
        if (!store.once(once)) {
            return Outcome.error(409, "this offer was already taken");
        }
        Outcome r;
        try {
            r = switch (action) {
                case "retry" -> e.payload().get("task") instanceof Number n ? ports.retry(n.longValue())
                        : Outcome.error(400, "the event names no task");
                case "open_it" -> new Outcome(200, Map.of("action", "open_it", "brief", String.valueOf(e.payload().get("brief")),
                        "approvals", "/api/approvals"));
                case "revert_pr" -> ports.startTask(revertText(e));
                default -> Outcome.error(400, "unknown offer");
            };
        } catch (RuntimeException ex) {
            store.forget(once);
            throw ex;
        }
        if (!r.ok()) {
            store.forget(once);  // nothing ran: it may be offered again
        }
        return r;
    }

    private static String revertText(BoxEvent e) {
        Map<String, Object> m = e.payload();
        String repo = String.valueOf(m.get("repo"));
        return "The deploy of " + repo + " failed at commit " + m.get("sha") + " (" + m.get("message") + "). Prepare a revert "
                + "PR for the change that broke it, on a branch of " + (m.get("slug") == null ? repo : m.get("slug"))
                + ". Open the PR and do not merge it.";
    }
}
