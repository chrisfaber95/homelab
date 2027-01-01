package dev.homelab.inbox.results;

import dev.homelab.inbox.announce.AnnounceTexts;
import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.core.ConnectionSource;
import dev.homelab.inbox.core.Effects.GitHubReads;
import dev.homelab.inbox.core.Task;
import dev.homelab.inbox.events.BoxEvent;
import dev.homelab.inbox.events.BoxEvents;
import dev.homelab.inbox.events.EventKind;
import dev.homelab.inbox.push.ChangeBus;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Posts the outcome of work kitt started back into the conversation it came from, without Chris asking (H-041,
 * {@code docs/announcements.md}, "Results of work kitt started"):
 * <ul>
 *   <li>a task kitt started opens a PR: a line with the PR link (event {@code pr_opened});
 *   <li>that task finishes or fails: its outcome (the existing {@code task_done} and {@code task_failed} events);
 *   <li>CI finishes, green or red, on a PR that kitt or its task opened, on any repo in {@code repos.conf}
 *       ({@code ci_green}, {@code ci_red}).
 * </ul>
 * The conversation comes from {@code work_links} (written when kitt starts a task or opens a PR, see {@code WorkGate}).
 * Each result is claimed first ({@code result:<event id>} in {@code kv}, inserted once), so it is posted once with several
 * tabs open and after a restart. Results are conversation entries, so they go down the existing chat stream and the
 * Discord bot relays them (it skips only progress lines). Speaking is the announcer's job, under H-035's rules: these
 * events go through the same announcer, which writes no second entry for an event posted here.
 *
 * <p>CI is polled on the box ({@link #pass()}, every 30 s): GitHub has no push to a box that is not on the internet
 * (the only open path is the webhook, which nothing here depends on). Test events (the fake feed) are never posted.
 */
public class ResultFollowups {

    private static final Logger LOG = LoggerFactory.getLogger(ResultFollowups.class);
    private static final String CLAIM = "result:";
    private static final Set<EventKind> RESULTS = Set.of(EventKind.TASK_DONE, EventKind.TASK_FAILED, EventKind.PR_OPENED,
            EventKind.CI_GREEN, EventKind.CI_RED);

    /** The work kitt started: a task by its id, and the conversation it came from. */
    public record KittWork(Function<Long, Optional<Task>> tasks, LongFunction<OptionalLong> conversationOfTask) {}

    /** The repos to watch ({@code repos.conf}) and how GitHub is read; {@code reads} is null in shadow. */
    public record GitHub(Path reposConf, GitHubReads reads) {}

    private final BoxEvents events;
    private final ConversationStore conversation;
    private final KittWork work;
    private final Supplier<String> language;
    private final WatchedRepos repos;
    private final ResultClaims claims;
    private final CiResults ci;
    private final Clock clock;

    public ResultFollowups(ConnectionSource db, BoxEvents events, ConversationStore conversation, KittWork work,
                           Supplier<String> language, GitHub github, Clock clock) {
        this.events = events;
        this.conversation = conversation;
        this.work = work;
        this.language = language;
        this.repos = new WatchedRepos(github.reposConf());
        this.claims = new ResultClaims(db);
        this.ci = new CiResults(db, events, claims, repos, github.reads(), clock);
        this.clock = clock;
    }

    // ---- the change bus ----

    public void onChange(ChangeBus.Change c) {
        try {
            if (c.kind() == ChangeBus.Kind.TASK) {
                prOpened(Long.parseLong(c.key()));
            } else if (c.kind() == ChangeBus.Kind.EVENT) {
                events.find(c.key()).ifPresent(this::post);
            }
        } catch (NumberFormatException e) {
            // not a task id
        } catch (RuntimeException e) {
            LOG.error("results: {} {} not handled: {}", c.kind(), c.key(), e.toString(), e);
        }
    }

    /** After a restart: result events of the last 15 minutes that were not posted yet (the claim makes this safe). */
    public void recover() {
        Instant cutoff = Instant.now(clock).minus(Duration.ofMinutes(15));
        for (BoxEvent e : events.recent(200)) {
            if (java.time.OffsetDateTime.parse(e.at()).toInstant().isAfter(cutoff)) {
                post(e);
            }
        }
    }

    /** Has this event been posted as a result? Used by the announcer so it writes no second entry. */
    public boolean posted(String eventId) {
        return claims.value(CLAIM + eventId).isPresent();
    }

    // ---- PR opened ----

    private void prOpened(long id) {
        Optional<Task> task = work.tasks().apply(id);
        if (task.isEmpty() || !task.get().has("pr_url") || task.get().numOrNull("pr_number") == null) {
            return;
        }
        Task t = task.get();
        OptionalLong conv = work.conversationOfTask().apply(id);
        String slug = WatchedRepos.slug(t.repo());
        if (conv.isEmpty() || slug == null || !repos.slugs().contains(slug)) {
            return;
        }
        int number = t.numOrNull("pr_number");
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("repo", slug);
        p.put("number", number);
        p.put("title", cut(t.str("text"), 120));
        p.put("url", t.str("pr_url"));
        p.put("task", id);
        p.put("conversation", conv.getAsLong());
        events.emit(events.event("pr-opened:" + slug + "#" + number, EventKind.PR_OPENED, false, p));
    }

    // ---- one result into its conversation ----

    void post(BoxEvent e) {
        if (e.test() || !RESULTS.contains(e.kind())) {
            return;
        }
        OptionalLong conv = conversationOf(e);
        if (conv.isEmpty() || !claims.claim(CLAIM + e.id(), conv.getAsLong() + "|" + events.now())) {
            return;
        }
        String link = e.payload().get("url") instanceof String u && u.startsWith("https://") ? u
                : e.payload().get("pr_url") instanceof String pu && pu.startsWith("https://") ? pu : null;
        String text = AnnounceTexts.line(e, language.get());
        if (link != null && e.kind() != EventKind.TASK_FAILED) {
            text = text + " " + link;
        }
        conversation.append("box", "results", "notification", text, link, "result:" + conv.getAsLong() + ":" + e.id());
    }

    private OptionalLong conversationOf(BoxEvent e) {
        if (e.payload().get("conversation") instanceof Number n) {
            return OptionalLong.of(n.longValue());
        }
        if ((e.kind() == EventKind.TASK_DONE || e.kind() == EventKind.TASK_FAILED) && e.payload().get("task") instanceof Number t) {
            return work.conversationOfTask().apply(t.longValue());
        }
        return OptionalLong.empty();
    }

    // ---- CI ----

    /** One pass over CI of the linked PRs that are still open, see {@link CiResults}; nothing in shadow. */
    public void pass() {
        ci.pass();
    }

    private static String cut(String s, int n) {
        return s == null ? "" : s.length() > n ? s.substring(0, n) : s;
    }
}
