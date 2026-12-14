package dev.homelab.inbox.meal;

import dev.homelab.inbox.meal.Plan.Dinner;
import dev.homelab.inbox.stock.Stock;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The evening question (H-039): on each day of the approved plan that has a dinner, at {@code MEAL_EVENING_TIME}
 * (default 20:00, {@code JOB_TIMEZONE}), kitt asks "Did you make the &lt;dish&gt;?" in the conversation (Discord relays it)
 * and speaks it when a kitt tab is open. Nothing is asked on Friday or on a free day. "Yes" takes the dinner's ingredients
 * off the stock list, in the amounts planned; "no" leaves the stock list alone and marks the dinner skipped: it is dropped
 * from the 3-week history, so its dish can be planned again. The state (outcomes, the open question, the last day asked)
 * is one JSON value under {@code meal:evening} in {@code kv}.
 */
public class EveningJob {

    public static final String KEY = "meal:evening";
    public static final String DEFAULT_TIME = "20:00";
    public static final String COOKED = "cooked";
    public static final String SKIPPED = "skipped";

    private static final Pattern YES = Pattern.compile(
            "(?:yes|yeah|yep|yup|ja|jawel)(?:\\s+(?:i\\s+did|i\\s+made\\s+it|i\\s+cooked\\s+it|ik\\s+wel|dat\\s+heb\\s+ik\\s+gedaan))?(?:\\s+please)?",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern NO = Pattern.compile(
            "(?:no|nope|nah|nee|neen)(?:\\s+(?:i\\s+didn'?t|i\\s+did\\s+not|not\\s+tonight|ik\\s+niet|niet))?", Pattern.CASE_INSENSITIVE);

    private final PlanFlow flow;
    private final Stock stock;
    private final PlanHistory history;
    private final Stock.Persist state;
    private final Supplier<String> timeConf;
    private final ZoneId zone;
    private final Clock clock;
    private final BiConsumer<String, String> card;
    private final BiConsumer<String, String> speak;
    private final JsonMapper json = JsonMapper.builder().build();

    public EveningJob(PlanFlow flow, Stock stock, PlanHistory history, Stock.Persist state, Supplier<String> timeConf,
                      ZoneId zone, Clock clock, BiConsumer<String, String> card, BiConsumer<String, String> speak) {
        this.flow = flow;
        this.stock = stock;
        this.history = history;
        this.state = state;
        this.timeConf = timeConf;
        this.zone = zone;
        this.clock = clock;
        this.card = card;
        this.speak = speak;
    }

    public LocalTime time() {
        try {
            return LocalTime.parse(timeConf.get().strip());
        } catch (RuntimeException e) {
            return LocalTime.parse(DEFAULT_TIME);
        }
    }

    /** What is stored: the week, the outcome per day, the open question and the date it was asked. */
    private record St(LocalDate monday, Map<DayOfWeek, String> outcomes, DayOfWeek pending, LocalDate askedOn) {}

    /** One pass of the timer: asks today's question once, from the set time on. */
    public synchronized void tick() {
        ZonedDateTime now = ZonedDateTime.now(clock.withZone(zone));
        if (now.toLocalTime().isBefore(time())) {
            return;
        }
        PlanFlow.State s = flow.current().orElse(null);
        if (s == null || !s.approved()) {
            return;
        }
        LocalDate today = now.toLocalDate();
        DayOfWeek day = today.getDayOfWeek();
        if (day == DayOfWeek.FRIDAY || !s.plan().monday().equals(today.with(java.time.temporal.TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)))) {
            return;
        }
        Dinner dinner = dinner(s.plan(), day);
        St st = read(s.plan().monday());
        if (dinner == null || st.outcomes().containsKey(day) || today.equals(st.askedOn())) {
            return;
        }
        write(new St(st.monday(), st.outcomes(), day, today));
        String ref = "meal:evening:" + today;
        card.accept("Did you make the " + dinner.name() + "?", ref);
        speak.accept("Did you make the " + dinner.name() + "?", "Heb je de " + dinner.name() + " gemaakt?");
    }

    /** The reply when {@code message} answers the open question, empty when it does not (or nothing is asked). */
    public synchronized Optional<String> answer(String message) {
        if (message == null || message.contains("?")) {
            return Optional.empty();
        }
        PlanFlow.State s = flow.current().orElse(null);
        if (s == null || !s.approved()) {
            return Optional.empty();
        }
        St st = read(s.plan().monday());
        Dinner dinner = st.pending() == null ? null : dinner(s.plan(), st.pending());
        if (dinner == null) {
            return Optional.empty();
        }
        String m = message.strip().replaceAll("[.!\\s]+$", "");
        boolean yes = YES.matcher(m).matches();
        if (!yes && !NO.matcher(m).matches()) {
            return Optional.empty();
        }
        Map<DayOfWeek, String> outcomes = new LinkedHashMap<>(st.outcomes());
        outcomes.put(st.pending(), yes ? COOKED : SKIPPED);
        write(new St(st.monday(), outcomes, null, st.askedOn()));
        if (yes) {
            stock.remove(dinner.ingredients().stream().map(Plan.Ingredient::asStock).toList());
            return Optional.of("Noted: the ingredients of the " + dinner.name() + " are off the stock list.");
        }
        List<String> kept = new ArrayList<>();
        for (Dinner d : s.plan().dinners()) {
            if (!SKIPPED.equals(outcomes.get(d.day()))) {
                kept.add(d.name());
            }
        }
        history.record(s.plan().monday(), kept);
        return Optional.of("Noted: the " + dinner.name() + " is skipped and the stock list stays as it is.");
    }

    /** The outcome per day of the current plan's week, for the plan card: "cooked" or "skipped"; days without one are absent. */
    public synchronized Map<DayOfWeek, String> outcomes(LocalDate monday) {
        return read(monday).outcomes();
    }

    private static Dinner dinner(Plan plan, DayOfWeek day) {
        return plan.dinners().stream().filter(d -> d.day() == day).findFirst().orElse(null);
    }

    private St read(LocalDate monday) {
        Map<DayOfWeek, String> outcomes = new LinkedHashMap<>();
        String raw = state.load().orElse(null);
        if (raw == null || raw.isBlank()) {
            return new St(monday, outcomes, null, null);
        }
        JsonNode n = json.readTree(raw);
        if (!monday.toString().equals(n.path("monday").asString(""))) {
            return new St(monday, outcomes, null, n.path("asked_on").isString() ? LocalDate.parse(n.path("asked_on").asString()) : null);
        }
        n.path("outcomes").properties().forEach(e -> outcomes.put(DayOfWeek.valueOf(e.getKey()), e.getValue().asString("")));
        return new St(monday, outcomes, n.path("pending").isString() ? DayOfWeek.valueOf(n.path("pending").asString()) : null,
                n.path("asked_on").isString() ? LocalDate.parse(n.path("asked_on").asString()) : null);
    }

    private void write(St st) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("monday", st.monday().toString());
        Map<String, String> o = new LinkedHashMap<>();
        st.outcomes().forEach((d, v) -> o.put(d.name(), v));
        m.put("outcomes", o);
        m.put("pending", st.pending() == null ? null : st.pending().name());
        m.put("asked_on", st.askedOn() == null ? null : st.askedOn().toString());
        state.save(json.writeValueAsString(m));
    }
}
