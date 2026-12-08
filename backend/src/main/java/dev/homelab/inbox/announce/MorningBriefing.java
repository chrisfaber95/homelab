package dev.homelab.inbox.announce;

import dev.homelab.inbox.core.Effects.RouteAnswer;
import dev.homelab.inbox.core.Effects.RouteClaude;
import dev.homelab.inbox.events.BoxEvent;
import dev.homelab.inbox.events.BoxEvents;
import dev.homelab.inbox.events.EventKind;
import dev.homelab.inbox.read.Cron;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The morning briefing (H-035): a daily job of the box's own, run on the same cron and time zone ({@code JOB_TIMEZONE}) as
 * the jobs of {@code docs/jobs.md}, at the time in the announcer's settings (07:30 unless set). Like a job it runs once
 * for the latest due time, also after downtime, but only on the day it was due.
 *
 * <p>Once a day it gathers what happened overnight (box events of the last {@link #OVERNIGHT_HOURS} hours), what waits for
 * Chris (draft briefs), the health state and forge's own status, and asks Claude <b>once</b> to say it in kitt's character
 * ({@link Persona}). The day is claimed before the call, so a restart or a changed time cannot make a second call. When
 * Claude fails, answers nothing or runs long, kitt's own template says it instead (no retry, no second call). The text is
 * cut at {@link #MAX_WORDS} words, which at {@link #WORDS_PER_SECOND} is under 60 seconds spoken.
 *
 * <p>It goes through {@link Announcer#deliverBriefing}: to the open kitt tab, else to Discord, and then the greeting plays it
 * once, the first time kitt is opened that day ({@link Briefings}). "Kitt speaks up" off: nothing is made or sent.
 */
public class MorningBriefing implements Briefings {

    /** Words in a briefing at most: 110 words at a slow 2.5 words a second is 44 seconds. */
    public static final int MAX_WORDS = 110;
    public static final double WORDS_PER_SECOND = 2.5;
    public static final int OVERNIGHT_HOURS = 12;
    static final long FIRST_CLAUDE_ID = 950_000;
    private static final Logger LOG = LoggerFactory.getLogger(MorningBriefing.class);

    /** Forge's own status; {@code reachable} false when it does not answer. */
    public record ForgeStatus(boolean reachable, boolean running, boolean paused, String step, String project) {}

    private final Announcer announcer;
    private final AnnounceSettings settings;
    private final AnnounceStore store;
    private final BoxEvents events;
    private final RouteClaude claude;
    private final Supplier<List<String>> waiting;
    private final Supplier<ForgeStatus> forge;
    private final Clock clock;

    public MorningBriefing(Announcer announcer, AnnounceSettings settings, AnnounceStore store, BoxEvents events,
                           RouteClaude claude, Supplier<List<String>> waiting, Supplier<ForgeStatus> forge, Clock clock) {
        this.announcer = announcer;
        this.settings = settings;
        this.store = store;
        this.events = events;
        this.claude = claude;
        this.waiting = waiting;
        this.forge = forge;
        this.clock = clock;
    }

    // ---- the daily job ----

    /** One pass of the timer: runs the briefing when its time has come today and it has not run yet. */
    public void tick() {
        Instant now = Instant.now(clock);
        String last = store.get("briefing_due").orElse(null);
        if (last == null) {
            store.put("briefing_due", now.toString());  // new: count from now, no catch-up for the time before
            return;
        }
        LocalTime t = settings.briefingTime();
        Cron cron = new Cron(t.getMinute() + " " + t.getHour() + " * * *");
        ZonedDateTime due = null;
        ZonedDateTime next = cron.nextAfter(Instant.parse(last), settings.zone());
        for (int i = 0; i < 400 && !next.toInstant().isAfter(now); i++) {
            due = next;
            next = cron.nextAfter(due.toInstant(), settings.zone());
        }
        if (due == null) {
            return;
        }
        store.put("briefing_due", due.toInstant().toString());
        if (due.toLocalDate().equals(ZonedDateTime.now(clock.withZone(settings.zone())).toLocalDate())) {
            run(due.toLocalDate());
        }
    }

    /** Makes and delivers the briefing of {@code day}, once: false when it was made before or kitt is not to speak up. */
    public boolean run(LocalDate day) {
        if (!settings.speaksUp()) {
            return false;
        }
        if (!store.once("briefing:" + day)) {
            return false;
        }
        String lang = settings.effectiveLanguage(null);
        Facts f = facts(lang);
        String text = fromClaude(day, f, lang);
        if (text == null) {
            text = template(f, lang);
        }
        text = cutToWords(text, MAX_WORDS);
        String target = announcer.deliverBriefing(day.toString(), text, lang);
        if (target.equals("discord")) {
            store.put("briefing_text", text);
            store.put("briefing_discord", day.toString());
        }
        return true;
    }

    // ---- the facts ----

    record Facts(List<BoxEvent> overnight, List<String> waiting, String health, ForgeStatus forge) {
        boolean bad() {
            return "red".equals(health) || overnight.stream().anyMatch(e -> !AnnounceTexts.isGood(e.kind())
                    && e.kind() != EventKind.BRIEF_WAITING);
        }
    }

    Facts facts(String lang) {
        Instant from = Instant.now(clock).minus(Duration.ofHours(OVERNIGHT_HOURS));
        List<BoxEvent> overnight = new ArrayList<>();
        for (BoxEvent e : events.recent(300)) {
            if (!e.test() && Instant.from(OffsetDateTime.parse(e.at())).isAfter(from)) {
                overnight.add(e);
            }
        }
        List<String> w;
        try {
            w = waiting.get();
        } catch (RuntimeException e) {
            LOG.warn("briefing: could not read the briefs waiting: {}", e.toString());
            w = List.of();
        }
        ForgeStatus fs;
        try {
            fs = forge.get();
        } catch (RuntimeException e) {
            fs = new ForgeStatus(false, false, false, null, null);
        }
        return new Facts(overnight, w, events.state("health").orElse(null), fs);
    }

    // ---- Claude: at most once a day ----

    static final String TASK = """
            Say the morning briefing of the box in at most %d words, as plain spoken sentences (it is read out loud, so
            no markdown, lists, links or ids spelled out). Cover, in this order: what happened overnight, what waits for
            Chris, health, and forge's progress. Use only the facts below and leave nothing out that went wrong. If it went
            badly, state the failures first and plainly. Start with a greeting for the morning.
            """;

    private String fromClaude(LocalDate day, Facts f, String lang) {
        try {
            String system = Persona.rules(lang) + String.format(TASK, MAX_WORDS);
            long id = FIRST_CLAUDE_ID + Math.floorMod(day.toEpochDay(), 1000L);
            RouteAnswer a = claude.route(id, system, prompt(f));
            if (a == null || a.error() || a.text() == null || a.text().isBlank()) {
                LOG.warn("briefing: Claude gave no answer, using the template ({})", a == null ? "null" : a.stderr());
                return null;
            }
            return a.text().strip();
        } catch (RuntimeException e) {
            LOG.warn("briefing: the Claude call failed, using the template: {}", e.toString());
            return null;
        }
    }

    static String prompt(Facts f) {
        StringBuilder b = new StringBuilder("Facts for the briefing.\nOvernight (last " + OVERNIGHT_HOURS + " hours): ");
        String s = AnnounceTexts.summary(f.overnight(), "en");
        b.append(s == null ? "nothing happened" : s).append('\n');
        for (BoxEvent e : f.overnight()) {
            b.append("- ").append(e.kind().wire()).append(": ").append(AnnounceTexts.compose(List.of(e), "en").text()).append('\n');
        }
        b.append("Waiting for Chris's approval: ").append(f.waiting().isEmpty() ? "nothing" : String.join("; ", f.waiting())).append('\n');
        b.append("Health: ").append("red".equals(f.health()) ? "a check is red" : "green".equals(f.health()) ? "green" : "unknown")
                .append('\n');
        ForgeStatus g = f.forge();
        b.append("Forge: ").append(!g.reachable() ? "does not answer" : !g.running() ? "idle"
                : "running" + (g.paused() ? ", paused" : "") + (g.step() == null ? "" : ", step " + g.step())
                + (g.project() == null ? "" : ", project " + g.project())).append('\n');
        return b.toString();
    }

    // ---- the template, kitt's own words ----

    static String template(Facts f, String lang) {
        boolean nl = lang.equals("nl");
        List<String> s = new ArrayList<>();
        s.add(nl ? "Goedemorgen." : "Good morning.");
        String over = AnnounceTexts.summary(f.overnight(), lang);
        s.add(over == null ? (nl ? "Vannacht is er niets gebeurd." : "Nothing happened overnight.")
                : (nl ? "Vannacht: " : "Overnight: ") + over + ".");
        int n = f.waiting().size();
        s.add(n == 0 ? (nl ? "Er wacht niets op u." : "Nothing is waiting for you.")
                : nl ? (n == 1 ? "Er wacht een brief op u." : "Er wachten " + n + " briefs op u.")
                : (n == 1 ? "One brief is waiting for you." : n + " briefs are waiting for you."));
        if ("red".equals(f.health())) {
            s.add(nl ? "De gezondheidscheck staat op rood." : "The health check is red.");
        } else if ("green".equals(f.health())) {
            s.add(nl ? "De gezondheid is groen." : "Health is green.");
        }
        ForgeStatus g = f.forge();
        if (!g.reachable()) {
            s.add(nl ? "Forge antwoordt niet." : "Forge does not answer.");
        } else if (!g.running()) {
            s.add(nl ? "Forge staat stil." : "Forge is idle.");
        } else {
            String where = (g.step() == null ? "" : (nl ? " bij stap " : " at step ") + g.step())
                    + (g.project() == null ? "" : (nl ? " voor " : " on ") + g.project());
            s.add((nl ? "Forge is bezig" : "Forge is working") + where + (g.paused() ? (nl ? ", gepauzeerd." : ", paused.") : "."));
        }
        if (!f.bad()) {
            s.add(nl ? "Meer is er niet, en dat is een prima begin." : "That is all, and rather a good start.");
        }
        return String.join(" ", s);
    }

    // ---- length ----

    /** At most {@code max} words, cut after the last full sentence when it can be, so it is never cut mid-sentence. */
    static String cutToWords(String text, int max) {
        String[] words = text.strip().split("\\s+");
        if (words.length <= max) {
            return text.strip();
        }
        String cut = String.join(" ", java.util.Arrays.copyOf(words, max));
        if (cut.endsWith(".") || cut.endsWith("!") || cut.endsWith("?")) {
            return cut;
        }
        int end = Math.max(cut.lastIndexOf(". "), Math.max(cut.lastIndexOf("! "), cut.lastIndexOf("? ")));
        if (end > 0) {
            return cut.substring(0, end + 1);
        }
        return cut.endsWith(".") ? cut : cut + ".";
    }

    /** The estimate of how long the text takes spoken. */
    public static double spokenSeconds(String text) {
        return text.strip().split("\\s+").length / WORDS_PER_SECOND;
    }

    // ---- the hook for the greeting ----

    @Override
    public Optional<String> unplayed(LocalDate day) {
        if (!store.get("briefing_discord").filter(d -> d.equals(day.toString())).isPresent()
                || store.get("briefing_played").filter(d -> d.equals(day.toString())).isPresent()) {
            return Optional.empty();
        }
        return store.get("briefing_text");
    }

    @Override
    public void played(LocalDate day) {
        store.put("briefing_played", day.toString());
    }
}
