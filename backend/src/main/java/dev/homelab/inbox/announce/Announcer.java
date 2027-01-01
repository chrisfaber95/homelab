package dev.homelab.inbox.announce;

import dev.homelab.inbox.announce.AnnounceTexts.Composed;
import dev.homelab.inbox.announce.AnnounceTexts.Offer;
import dev.homelab.inbox.announce.Deliveries.Message;
import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.events.BoxEvent;
import dev.homelab.inbox.events.BoxEvents;
import dev.homelab.inbox.events.EventKind;
import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.voice.VoiceSettings;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.function.Predicate;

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
 * No Claude call anywhere: the words come from {@link AnnounceTexts}. The parts: {@link EventGroup}, {@link Deliveries},
 * {@link Visits} (presence and the greeting) and {@link Offers}.
 */
public class Announcer {

    public static final int CAP = 8;
    public static final int GREETING_AWAY_MINUTES = 30;

    /** An announcement for the open streams; {@code speaker} is the one stream token that may speak it, or null. */
    public record Delivery(Map<String, Object> announcement, String speaker) {}

    private final BoxEvents events;
    private final AnnounceStore store;
    private final AnnounceSettings settings;
    private final VoiceSettings voice;
    private final Clock clock;
    private final Visits visits;
    private final Presence presence;
    private final Deliveries deliveries;
    private final EventGroup group;
    private final Offers offers;
    private volatile Briefings briefings;
    private volatile Predicate<String> resultPosted = id -> false;

    public Announcer(BoxEvents events, AnnounceStore store, AnnounceSettings settings, VoiceSettings voice,
                     ConversationStore conversation, Clock clock, String kittUrl, long windowSeconds) {
        this.events = events;
        this.store = store;
        this.settings = settings;
        this.voice = voice;
        this.clock = clock;
        this.visits = new Visits(events, store, settings, voice, conversation, clock, () -> briefings);
        this.presence = visits.presence();
        this.deliveries = new Deliveries(store, conversation, presence, clock, kittUrl);
        this.group = new EventGroup(clock, windowSeconds, this::deliver);
        this.offers = new Offers(events, store, voice);
    }

    public Presence presence() {
        return presence;
    }

    public AnnounceSettings settings() {
        return settings;
    }

    public void listen(Consumer<Delivery> l) {
        deliveries.listen(l);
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
            events.find(c.key()).ifPresent(group::add);
        }
    }

    /** After a restart: events of the last 15 minutes nobody announced yet go into a new group. */
    public void recover() {
        Instant cutoff = Instant.now(clock).minus(Duration.ofMinutes(15));
        for (BoxEvent e : events.recent(200)) {
            if (!e.test() && Instant.from(OffsetDateTime.parse(e.at())).isAfter(cutoff) && store.claimOf(e.id()).isEmpty()) {
                group.add(e);
            }
        }
    }

    /** Called on a timer: delivers the group when its window has passed. */
    public void tick() {
        group.tick();
    }

    // ---- one group out ----

    private void deliver(List<BoxEvent> waiting) {
        String now = events.now();
        if (!settings.speaksUp()) {
            waiting.forEach(e -> store.claim(e.id(), "off", now));
            return;
        }
        boolean test = waiting.get(0).test();
        String target = test || presence.count() > 0 ? "kitt" : "discord";
        List<BoxEvent> fresh = waiting.stream().filter(e -> store.claim(e.id(), target, now)).toList();
        if (fresh.isEmpty()) {
            return;
        }
        String lang = settings.effectiveLanguage(null);
        Composed c = AnnounceTexts.compose(fresh, lang);
        boolean needsNow = fresh.stream().anyMatch(e -> e.kind() == EventKind.HEALTH_RED);
        boolean spoken = !test && target.equals("kitt") && voice.enabled()
                && (needsNow || (!settings.quiet() && store.countSpoken(settings.day(), CAP)));
        Map<String, Object> a = deliveries.make("a", now, new Message(c.text(), lang, target, spoken, test), Map.of());
        a.put("kinds", c.counts());
        a.put("events", fresh.stream().map(BoxEvent::id).toList());
        a.put("remark", c.remark());
        a.put("needs_now", needsNow);
        a.put("offers", c.offers().stream().map(Offer::toMap).toList());
        deliveries.save(a);
        List<BoxEvent> plain = test ? List.of() : fresh.stream().filter(e -> !resultPosted.test(e.id())).toList();
        if (!plain.isEmpty()) {  // a result already has its own line in the conversation
            String entry = plain.size() == fresh.size() ? c.text() : AnnounceTexts.compose(plain, lang).text();
            deliveries.note(a, entry, "announce:" + a.get("id") + ":" + target);
        }
        store.prune(Instant.now(clock).minus(Duration.ofDays(AnnounceStore.KEEP_DAYS)).toString());
        deliveries.stream(a);
    }

    // ---- presence and the greeting ----

    /** A stream opened: returns its token. */
    public String streamOpened() {
        return visits.streamOpened();
    }

    public void streamClosed(String token) {
        visits.streamClosed(token);
    }

    /** What kitt says when it opens, or {@code greet: false} ({@link Visits#greeting}). */
    public Map<String, Object> greeting(String hint) {
        return visits.greeting(hint);
    }

    // ---- what kitt says at a set time or when Chris asked for it ----

    /**
     * Delivers the morning briefing like an announcement, but outside the cap and the quiet hours (Chris chose its time):
     * with a kitt tab open it is a conversation entry marked {@code :kitt} and goes down the stream (spoken when voice is
     * on); otherwise the entry is marked {@code :discord} and the Discord bot posts it, and the greeting plays it the
     * first time kitt is opened ({@link Briefings}). Returns {@code kitt} or {@code discord}.
     */
    public String deliverBriefing(String day, String text, String lang) {
        String target = presence.count() > 0 ? "kitt" : "discord";
        Map<String, Object> a = deliveries.make("b", events.now(),
                new Message(text, lang, target, target.equals("kitt") && voice.enabled(), false), Map.of("briefing", true));
        deliveries.save(a);
        deliveries.note(a, text, "briefing:" + day + ":" + target);
        deliveries.stream(a);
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
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("idea_run", runId);
        extra.put("cut_short", cutShort);
        speak("i", shortText, lang, extra);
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
        speak("m", lang.equals("nl") ? nl : en, lang, Map.of("meal_plan", true));
        return true;
    }

    /** Spoken down the stream; what it is about is in the conversation already. */
    private void speak(String prefix, String text, String lang, Map<String, Object> extra) {
        Map<String, Object> a = deliveries.make(prefix, events.now(), new Message(text, lang, "kitt", true, false), extra);
        deliveries.save(a);
        deliveries.stream(a);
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
        Map<String, Object> extra = new LinkedHashMap<>();
        extra.put("own", true);
        extra.put("entry", entry);
        Map<String, Object> a = deliveries.make("o", events.now(), new Message(body, lang, target, spoken, test), extra);
        a.put("offers", offers);
        deliveries.save(a);
        if (!test) {
            deliveries.note(a, body, "own:" + a.get("id") + ":" + target);
        }
        deliveries.stream(a);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", a.get("id"));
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

    /** Runs one offer of an announcement after an explicit confirm ({@link Offers#run}). */
    public Outcome offer(String announcementId, String offerId, String confirm, String answer, OfferPorts ports) {
        return offers.run(announcementId, offerId, confirm, answer, ports);
    }
}
