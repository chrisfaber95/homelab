package dev.homelab.inbox.announce;

import dev.homelab.inbox.events.BoxEvent;
import dev.homelab.inbox.events.EventKind;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Kitt's own words for events and the greeting (H-035), written to the {@code kitt-persona} skill: a polite British
 * butler, short sentences, never servile. Templates only, no model and no Claude call. A dry remark belongs to good news
 * and is kept in its own field ({@link Composed#remark()}), so a failure can be checked to carry none. Dutch addresses
 * Chris with the formal "u". Plain sentences, no Markdown, so the text can be spoken as it is.
 */
public final class AnnounceTexts {

    /** Kinds that are good news and may get a remark. Everything else is stated plainly. */
    static final Set<EventKind> GOOD = Set.of(EventKind.PR_MERGED, EventKind.TASK_DONE, EventKind.DEPLOY_OK, EventKind.HEALTH_GREEN,
            EventKind.CI_GREEN);
    /** Failures first, then what waits, then good news. */
    private static final List<EventKind> ORDER = List.of(EventKind.HEALTH_RED, EventKind.DEPLOY_FAILED, EventKind.TASK_FAILED,
            EventKind.CI_RED, EventKind.JOB_FAILED, EventKind.BRIEF_WAITING, EventKind.HEALTH_GREEN, EventKind.DEPLOY_OK, EventKind.TASK_DONE,
            EventKind.CI_GREEN, EventKind.PR_OPENED, EventKind.PR_MERGED);

    /** One offer: {@code id} is {@code <action>:<event id>}; the actions are retry, open_it and revert_pr. */
    public record Offer(String id, String action, String event, String label) {
        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("action", action);
            m.put("event", event);
            m.put("label", label);
            return m;
        }
    }

    public record Composed(String text, String remark, List<Offer> offers, Map<String, Integer> counts) {}

    private AnnounceTexts() {
    }

    public static boolean isGood(EventKind k) {
        return GOOD.contains(k);
    }

    public static Composed compose(List<BoxEvent> events, String lang) {
        boolean nl = lang.equals("nl");
        Map<EventKind, List<BoxEvent>> byKind = new EnumMap<>(EventKind.class);
        events.forEach(e -> byKind.computeIfAbsent(e.kind(), k -> new ArrayList<>()).add(e));
        List<String> sentences = new ArrayList<>();
        Map<String, Integer> counts = new LinkedHashMap<>();
        List<Offer> offers = new ArrayList<>();
        boolean allGood = true;
        EventKind firstKind = null;
        for (EventKind k : ORDER) {
            List<BoxEvent> list = byKind.get(k);
            if (list == null) {
                continue;
            }
            firstKind = firstKind == null ? k : firstKind;
            counts.put(k.wire(), list.size());
            allGood &= isGood(k);
            sentences.add(list.size() == 1 ? one(list.get(0), nl) : many(k, list, nl));
            for (BoxEvent e : list) {
                offer(e, nl).ifPresent(offers::add);
            }
        }
        String remark = allGood && firstKind != null ? remark(firstKind, nl) : null;
        StringBuilder text = new StringBuilder(String.join(" ", sentences));
        if (offers.size() == 1) {
            text.append(' ').append(prompt(offers.get(0).action(), nl));
        }
        if (remark != null) {
            text.append(' ').append(remark);
        }
        return new Composed(text.toString(), remark, offers, counts);
    }

    // ---- one event ----

    private static String s(BoxEvent e, String key) {
        Object v = e.payload().get(key);
        return v == null ? "" : v.toString().strip();
    }

    private static String first(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) {
                return v;
            }
        }
        return "";
    }

    private static boolean build(BoxEvent e) {
        return Boolean.TRUE.equals(e.payload().get("build"));
    }

    private static String name(BoxEvent e) {
        return first(s(e, "title"), s(e, "brief"), s(e, "repo"), "?");
    }

    private static String one(BoxEvent e, boolean nl) {
        return switch (e.kind()) {
            case PR_MERGED -> nl ? "Pull request gemerged in " + s(e, "repo") + ": " + s(e, "title") + "."
                    : "Pull request merged in " + s(e, "repo") + ": " + s(e, "title") + ".";
            case TASK_DONE -> build(e)
                    ? (nl ? "De build van " + name(e) + " is klaar." : "The " + name(e) + " build has finished.")
                    : (nl ? "De inbox-taak " + name(e) + " is klaar." : "The inbox task " + name(e) + " is done.");
            case TASK_FAILED -> build(e)
                    ? (nl ? "De build van " + name(e) + " is mislukt." : "The " + name(e) + " build failed.")
                    : (nl ? "De inbox-taak " + name(e) + " is mislukt." : "The inbox task " + name(e) + " failed.");
            case DEPLOY_OK -> nl ? "Deploy van " + s(e, "repo") + " gelukt." : "Deploy of " + s(e, "repo") + " succeeded.";
            case DEPLOY_FAILED -> nl ? "De deploy van " + s(e, "repo") + " is mislukt." : "The deploy of " + s(e, "repo") + " failed.";
            case HEALTH_RED -> {
                String names = failing(e);
                yield nl ? "De gezondheidscheck staat op rood" + (names.isEmpty() ? "." : ": " + names + ".")
                        : "The health check turned red" + (names.isEmpty() ? "." : ": " + names + ".");
            }
            case HEALTH_GREEN -> nl ? "De gezondheidscheck is weer groen." : "The health check is green again.";
            case BRIEF_WAITING -> nl ? first(s(e, "brief"), "Een brief") + " wacht op uw goedkeuring."
                    : first(s(e, "brief"), "A brief") + " is waiting for your approval.";
            case JOB_FAILED -> nl ? "De geplande taak " + s(e, "job") + " is mislukt." : "The scheduled job " + s(e, "job") + " failed.";
            case PR_OPENED -> nl ? "Pull request geopend in " + pr(e) + ": " + s(e, "title") + "."
                    : "Pull request opened in " + pr(e) + ": " + s(e, "title") + ".";
            case CI_GREEN -> nl ? "CI is groen op " + pr(e) + "." : "CI is green on " + pr(e) + ".";
            case CI_RED -> nl ? "CI is rood op " + pr(e) + "." : "CI is red on " + pr(e) + ".";
        };
    }

    /** {@code repo#number} of a PR event. */
    private static String pr(BoxEvent e) {
        return s(e, "repo") + "#" + s(e, "number");
    }

    /**
     * The line that goes into the conversation a piece of work came from (H-041): the event in one plain sentence, a
     * finished or failed task with its outcome, without the dry remark and without an offer (it is a result, not news).
     */
    public static String line(BoxEvent e, String lang) {
        boolean nl = lang.equals("nl");
        String text = one(e, nl);
        if (e.kind() == EventKind.TASK_DONE || e.kind() == EventKind.TASK_FAILED) {
            String outcome = first(s(e, "summary"), s(e, "note"));
            if (!outcome.isEmpty()) {
                text = text + " " + outcome;
            }
            text = (nl ? "Taak #" : "Task #") + s(e, "task") + ": " + text;
        }
        return text;
    }

    private static String failing(BoxEvent e) {
        return e.payload().get("checks") instanceof Map<?, ?> m
                ? String.join(", ", m.keySet().stream().map(Object::toString).sorted().toList()) : "";
    }

    private static String many(EventKind k, List<BoxEvent> list, boolean nl) {
        int n = list.size();
        return switch (k) {
            case PR_MERGED -> nl ? n + " pull requests gemerged." : n + " pull requests merged.";
            case TASK_DONE -> nl ? n + " inbox-taken of builds zijn klaar." : n + " inbox tasks or builds have finished.";
            case TASK_FAILED -> nl ? n + " inbox-taken of builds zijn mislukt." : n + " inbox tasks or builds failed.";
            case DEPLOY_OK -> nl ? n + " deploys gelukt." : n + " deploys succeeded.";
            case DEPLOY_FAILED -> nl ? n + " deploys zijn mislukt." : n + " deploys failed.";
            case BRIEF_WAITING -> nl ? n + " briefs wachten op uw goedkeuring." : n + " briefs are waiting for your approval.";
            case JOB_FAILED -> nl ? n + " geplande taken zijn mislukt." : n + " scheduled jobs failed.";
            case PR_OPENED -> nl ? n + " pull requests geopend." : n + " pull requests opened.";
            case CI_GREEN -> nl ? "CI is groen op " + n + " pull requests." : "CI is green on " + n + " pull requests.";
            case CI_RED -> nl ? "CI is rood op " + n + " pull requests." : "CI is red on " + n + " pull requests.";
            default -> one(list.get(list.size() - 1), nl);  // one red or green state at a time
        };
    }

    private static String remark(EventKind k, boolean nl) {
        return switch (k) {
            case PR_MERGED -> nl ? "Weer een voor de boeken." : "Another one for the ledger.";
            case TASK_DONE -> nl ? "Opvallend zonder drama." : "Remarkably without incident.";
            case CI_GREEN -> nl ? "Groen, zoals voorspeld." : "Green, as foretold.";
            case DEPLOY_OK -> nl ? "De box is tevreden, op zijn eigen bescheiden manier." : "The box is, as ever, mildly pleased with itself.";
            case HEALTH_GREEN -> nl ? "Rustig, zoals het hoort." : "Quietly, as it should be.";
            default -> null;
        };
    }

    // ---- offers ----

    private static Optional<Offer> offer(BoxEvent e, boolean nl) {
        return switch (e.kind()) {
            case TASK_FAILED -> Optional.of(new Offer("retry:" + e.id(), "retry", e.id(), nl ? "Opnieuw proberen" : "Retry"));
            case BRIEF_WAITING -> Optional.of(new Offer("open_it:" + e.id(), "open_it", e.id(), nl ? "Openen" : "Open it"));
            case DEPLOY_FAILED -> Optional.of(new Offer("revert_pr:" + e.id(), "revert_pr", e.id(),
                    nl ? "Revert-PR voorbereiden" : "Prepare a revert PR"));
            default -> Optional.empty();
        };
    }

    private static String prompt(String action, boolean nl) {
        return switch (action) {
            case "retry" -> nl ? "Zal ik het opnieuw proberen?" : "Shall I retry it?";
            case "open_it" -> nl ? "Zal ik hem openen?" : "Shall I open it?";
            default -> nl ? "Zal ik een revert-PR voorbereiden?" : "I can prepare a revert PR if you like.";
        };
    }

    // ---- the greeting ----

    /** One short line when nothing changed, else what changed grouped by kind (failures first), a remark only if all good. */
    public static Composed greeting(List<BoxEvent> events, String lang) {
        boolean nl = lang.equals("nl");
        if (events.isEmpty()) {
            return new Composed(nl ? "Welkom terug. Alles rustig." : "Welcome back. All quiet.", null, List.of(), Map.of());
        }
        Map<EventKind, Integer> n = new EnumMap<>(EventKind.class);
        events.forEach(e -> n.merge(e.kind(), 1, Integer::sum));
        List<String> parts = new ArrayList<>();
        Map<String, Integer> counts = new LinkedHashMap<>();
        boolean allGood = true;
        for (EventKind k : ORDER) {
            Integer c = n.get(k);
            if (c != null) {
                parts.add(phrase(k, c, nl));
                counts.put(k.wire(), c);
                allGood &= isGood(k);
            }
        }
        String list = join(parts, nl);
        String remark = allGood ? (nl ? "Niets staat in brand." : "Nothing is on fire.") : null;
        String text = nl ? "Welkom terug. Sinds uw laatste bezoek: " + list + "." : "Welcome back. Since you were last here: " + list + ".";
        return new Composed(remark == null ? text : text + " " + remark, remark, List.of(), counts);
    }

    /** What happened, grouped by kind (failures first) as one phrase such as "two pull requests merged and one deploy
     * failed", without a greeting; null when there are no events. Used by the morning briefing's template. */
    public static String summary(List<BoxEvent> events, String lang) {
        if (events.isEmpty()) {
            return null;
        }
        Map<EventKind, Integer> n = new EnumMap<>(EventKind.class);
        events.forEach(e -> n.merge(e.kind(), 1, Integer::sum));
        List<String> parts = new ArrayList<>();
        for (EventKind k : ORDER) {
            if (n.containsKey(k)) {
                parts.add(phrase(k, n.get(k), lang.equals("nl")));
            }
        }
        return join(parts, lang.equals("nl"));
    }

    private static String phrase(EventKind k, int c, boolean nl) {
        boolean one = c == 1;
        return switch (k) {
            case PR_MERGED -> nl ? (one ? "een PR gemerged" : c + " PR's gemerged") : (one ? "one pull request merged" : c + " pull requests merged");
            case TASK_DONE -> nl ? (one ? "een taak of build klaar" : c + " taken of builds klaar") : (one ? "one task or build finished" : c + " tasks or builds finished");
            case TASK_FAILED -> nl ? (one ? "een taak of build mislukt" : c + " taken of builds mislukt") : (one ? "one task or build failed" : c + " tasks or builds failed");
            case DEPLOY_OK -> nl ? (one ? "een deploy gelukt" : c + " deploys gelukt") : (one ? "one deploy succeeded" : c + " deploys succeeded");
            case DEPLOY_FAILED -> nl ? (one ? "een deploy mislukt" : c + " deploys mislukt") : (one ? "one deploy failed" : c + " deploys failed");
            case HEALTH_RED -> nl ? "de gezondheidscheck werd rood" : "the health check turned red";
            case HEALTH_GREEN -> nl ? "de gezondheidscheck is weer groen" : "the health check is green again";
            case BRIEF_WAITING -> nl ? (one ? "een brief wacht op uw goedkeuring" : c + " briefs wachten op uw goedkeuring")
                    : (one ? "one brief is waiting for your approval" : c + " briefs are waiting for your approval");
            case JOB_FAILED -> nl ? (one ? "een geplande taak mislukt" : c + " geplande taken mislukt") : (one ? "one scheduled job failed" : c + " scheduled jobs failed");
            case PR_OPENED -> nl ? (one ? "een PR geopend" : c + " PR's geopend") : (one ? "one pull request opened" : c + " pull requests opened");
            case CI_GREEN -> nl ? (one ? "CI groen" : "CI groen op " + c + " PR's") : (one ? "CI green" : "CI green on " + c + " pull requests");
            case CI_RED -> nl ? (one ? "CI rood" : "CI rood op " + c + " PR's") : (one ? "CI red" : "CI red on " + c + " pull requests");
        };
    }

    private static String join(List<String> parts, boolean nl) {
        if (parts.size() == 1) {
            return parts.get(0);
        }
        String and = nl ? " en " : " and ";
        return String.join(", ", parts.subList(0, parts.size() - 1)) + and + parts.get(parts.size() - 1);
    }
}
