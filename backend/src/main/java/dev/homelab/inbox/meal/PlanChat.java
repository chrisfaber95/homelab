package dev.homelab.inbox.meal;

import dev.homelab.inbox.meal.Plan.Dinner;
import java.time.DayOfWeek;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The dinner plan in the conversation (H-039): while a plan is waiting or current, "yes" or "approve the plan" approves it
 * and "swap Tuesday" swaps that day's dinner. {@link dev.homelab.inbox.door.ChatActions#plainMessage} offers every message
 * (typed or spoken on kitt's page, Discord) here first; with no plan, or for anything else, the answer is empty and the
 * message goes on. No model reads the message.
 */
public class PlanChat {

    private static final int FLAGS = Pattern.CASE_INSENSITIVE;
    /** A bare yes means the plan only while it waits for approval; later a "yes" belongs to other questions. */
    private static final Pattern YES = Pattern.compile("(?:yes|yeah|yep|yup|sure|ok|okay|ja|jawel)(?:\\s+please)?", FLAGS);
    private static final Pattern APPROVE = Pattern.compile(
            "(?:please\\s+)?(?:approve|accept)(?:\\s+(?:the|this|my))?(?:\\s+(?:dinner\\s+)?(?:plan|dinners))?(?:\\s+please)?"
                    + "|looks\\s+good|go\\s+ahead|keur\\s+(?:het\\s+)?(?:plan\\s+)?goed", FLAGS);
    private static final String DAY = "(monday|tuesday|wednesday|thursday|friday|saturday|sunday|maandag|dinsdag|woensdag|donderdag"
            + "|vrijdag|zaterdag|zondag)";
    private static final Pattern SWAP = Pattern.compile(
            "(?:please\\s+)?(?:swap|change|replace|switch|wissel|vervang)(?:\\s+(?:out|het|de))?"
                    + "(?:\\s+(?:the\\s+)?(?:dinner|eten|maaltijd))?(?:\\s+(?:on|of|for|van|op))?\\s+" + DAY
                    + "(?:'s)?(?:\\s+(?:dinner|eten|maaltijd))?(?:\\s+please)?", FLAGS);
    private static final Map<String, DayOfWeek> DAYS = Map.ofEntries(
            Map.entry("monday", DayOfWeek.MONDAY), Map.entry("maandag", DayOfWeek.MONDAY),
            Map.entry("tuesday", DayOfWeek.TUESDAY), Map.entry("dinsdag", DayOfWeek.TUESDAY),
            Map.entry("wednesday", DayOfWeek.WEDNESDAY), Map.entry("woensdag", DayOfWeek.WEDNESDAY),
            Map.entry("thursday", DayOfWeek.THURSDAY), Map.entry("donderdag", DayOfWeek.THURSDAY),
            Map.entry("friday", DayOfWeek.FRIDAY), Map.entry("vrijdag", DayOfWeek.FRIDAY),
            Map.entry("saturday", DayOfWeek.SATURDAY), Map.entry("zaterdag", DayOfWeek.SATURDAY),
            Map.entry("sunday", DayOfWeek.SUNDAY), Map.entry("zondag", DayOfWeek.SUNDAY));

    private final PlanFlow flow;

    private volatile EveningJob evening;

    public PlanChat(PlanFlow flow) {
        this.flow = flow;
    }

    /** The evening question's answers ("yes", "no") are read before the plan's own "yes". */
    public PlanChat withEvening(EveningJob e) {
        this.evening = e;
        return this;
    }

    /** The reply when {@code message} was about the plan, empty when it was not. */
    public Optional<String> handle(String message) {
        if (message == null || message.contains("?")) {
            return Optional.empty();
        }
        EveningJob ev = evening;
        if (ev != null) {
            Optional<String> said = ev.answer(message);
            if (said.isPresent()) {
                return said;
            }
        }
        PlanFlow.State s = flow.current().orElse(null);
        if (s == null) {
            return Optional.empty();
        }
        String m = message.strip().replaceAll("[.!\\s]+$", "");
        Matcher swap = SWAP.matcher(m);
        if (swap.matches()) {
            return Optional.of(swap(DAYS.get(swap.group(1).toLowerCase(Locale.ROOT))));
        }
        boolean bareYes = YES.matcher(m).matches();
        if (APPROVE.matcher(m).matches() || bareYes && !s.approved()) {
            if (s.approved()) {
                return Optional.of("The plan for " + s.plan().monday() + " is already approved.");
            }
            return Optional.of(approve());
        }
        return Optional.empty();
    }

    private String approve() {
        PlanFlow.State s = flow.approve();
        int n = s.items().size();
        return "Approved: " + String.join(", ", PlanFlow.names(s.plan())) + ". "
                + (n == 0 ? "There is nothing to buy." : "The shopping list has " + n + (n == 1 ? " item" : " items") + ".");
    }

    private String swap(DayOfWeek day) {
        if (day == DayOfWeek.FRIDAY) {
            return "Friday is takeaway, so there is no dinner to swap.";
        }
        PlanFlow.State before = flow.current().orElseThrow();
        Dinner old = before.plan().dinners().stream().filter(d -> d.day() == day).findFirst().orElse(null);
        if (old == null) {
            return "No dinner is planned on " + PlanFlow.dayName(day) + ".";
        }
        try {
            PlanFlow.State s = flow.swap(day);
            Dinner now = s.plan().dinners().stream().filter(d -> d.day() == day).findFirst().orElseThrow();
            return "Swapped " + PlanFlow.dayName(day) + ": " + old.name() + " is now " + now.name() + "."
                    + (s.approved() ? " The shopping list is updated." : "");
        } catch (PlanFailed e) {
            return "I could not find another dinner for " + PlanFlow.dayName(day) + " just now; the plan stays as it is.";
        }
    }
}
