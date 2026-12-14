package dev.homelab.inbox.meal;

import dev.homelab.inbox.read.Cron;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.TemporalAdjusters;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The weekly plan job (H-039), built like the morning briefing: a timer calls {@link #tick}; the job runs once for the
 * latest due time, also after downtime, but only on the day it was due, and the time is claimed before the model is
 * called so a failure is not retried in a loop. The day and time come from {@code config/inbox.conf}
 * ({@code MEAL_PLAN_DAY}, {@code MEAL_PLAN_TIME}, Sunday 10:00), in {@code JOB_TIMEZONE}. It makes the plan for the coming
 * Monday to Sunday.
 */
public class PlanJob {

    public static final String DEFAULT_DAY = "SUNDAY";
    public static final String DEFAULT_TIME = "10:00";
    private static final Logger LOG = LoggerFactory.getLogger(PlanJob.class);

    private final PlanFlow flow;
    private final Supplier<String> dayConf;
    private final Supplier<String> timeConf;
    private final ZoneId zone;
    private final Clock clock;
    private final dev.homelab.inbox.stock.Stock.Persist state;
    private final java.util.function.BiConsumer<String, String> card;

    public PlanJob(PlanFlow flow, Supplier<String> dayConf, Supplier<String> timeConf, ZoneId zone, Clock clock,
                   dev.homelab.inbox.stock.Stock.Persist state, java.util.function.BiConsumer<String, String> card) {
        this.flow = flow;
        this.dayConf = dayConf;
        this.timeConf = timeConf;
        this.zone = zone;
        this.clock = clock;
        this.state = state;
        this.card = card;
    }

    public DayOfWeek day() {
        try {
            return DayOfWeek.valueOf(dayConf.get().strip().toUpperCase(java.util.Locale.ROOT));
        } catch (RuntimeException e) {
            return DayOfWeek.valueOf(DEFAULT_DAY);
        }
    }

    public LocalTime time() {
        try {
            return LocalTime.parse(timeConf.get().strip());
        } catch (RuntimeException e) {
            return LocalTime.parse(DEFAULT_TIME);
        }
    }

    /** One pass of the timer. */
    public void tick() {
        Instant now = Instant.now(clock);
        String last = state.load().orElse(null);
        if (last == null) {
            state.save(now.toString());  // new: count from now, no catch-up for the time before
            return;
        }
        LocalTime t = time();
        Cron cron = new Cron(t.getMinute() + " " + t.getHour() + " * * " + day().getValue() % 7);
        ZonedDateTime due = null;
        ZonedDateTime next = cron.nextAfter(Instant.parse(last), zone);
        for (int i = 0; i < 400 && !next.toInstant().isAfter(now); i++) {
            due = next;
            next = cron.nextAfter(due.toInstant(), zone);
        }
        if (due == null) {
            return;
        }
        state.save(due.toInstant().toString());
        if (due.toLocalDate().equals(ZonedDateTime.now(clock.withZone(zone)).toLocalDate())) {
            run(due.toLocalDate());
        }
    }

    /** The Monday the plan is made for when it is made now: the first Monday after today (the timer's rule). */
    public LocalDate comingMonday() {
        return LocalDate.now(clock.withZone(zone)).with(TemporalAdjusters.next(DayOfWeek.MONDAY));
    }

    /** True when the week of {@code monday} already has a plan (any state). */
    public boolean hasPlan(LocalDate monday) {
        return flow.current().filter(s -> s.plan().monday().equals(monday)).isPresent();
    }

    /** Makes the plan for the Monday after {@code today}; false when that week already has a plan. */
    public boolean run(LocalDate today) {
        return runMonday(today.with(TemporalAdjusters.next(DayOfWeek.MONDAY)));
    }

    /** Makes the plan for the week of {@code monday} (kitt's "plan now" calls this); false when that week has a plan. */
    public boolean runMonday(LocalDate monday) {
        if (hasPlan(monday)) {
            return false;
        }
        try {
            flow.generate(monday);
        } catch (RuntimeException e) {
            LOG.warn("meal plan for {} failed: {}", monday, e.toString());
            card.accept("I could not make the dinner plan for " + monday + " this time.", "meal:plan:" + monday + ":failed");
        }
        return true;
    }
}
