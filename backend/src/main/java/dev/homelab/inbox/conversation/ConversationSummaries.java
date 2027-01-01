package dev.homelab.inbox.conversation;

import dev.homelab.inbox.conversation.SummaryRecords.Rec;
import dev.homelab.inbox.conversation.SummaryRecords.Store;
import dev.homelab.inbox.core.Effects.RouteAnswer;
import dev.homelab.inbox.core.Effects.RouteClaude;
import dev.homelab.inbox.read.Settings;
import jakarta.annotation.PostConstruct;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.function.UnaryOperator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The summary of every ended conversation (H-037). The end hook of {@link ConversationSessions} calls {@link #ended}; the
 * conversation is summarised once by Claude (no tools), scrubbed of secrets before it goes to Claude and again after,
 * and written as one note in the second brain's {@code raw/inbox/}, the path the {@code /ingest} skill uses. Nothing
 * else in the vault is read or written. When that write fails (no access, a read-only path) the summary stays in the
 * box's own store, the failure is logged, and nothing else changes: the fresh conversation has already begun.
 * <p>
 * The box's own store is one JSON list in {@code kv} ({@value #KEY}); it holds every summary, whether or not the vault got
 * a note, so answers and the habit pass can read them. A record is made at once, before Claude is asked, so a conversation
 * is never skipped: when Claude fails, the record stays {@code pending} and is tried again at the next end. A summary that
 * is {@code kept} (the write failed) is written to the vault again when the backend starts and at every end, so the notes
 * arrive once the access is there; it is never summarised again.
 */
@Component
public class ConversationSummaries implements ConversationSessions.Listener {

    public static final String KEY = "conversation:summaries";
    static final String INBOX_SETTING = "SECOND_BRAIN_INBOX";
    static final String DEFAULT_INBOX = "/srv/obsidian/second-brain/raw/inbox";
    /** Ids of the runner's share folder for summary runs: above the voice turns' range ({@code 900000}), far above tasks. */
    static final int FIRST_ID = 800_000;
    private static final int ID_SPAN = 99_999;
    private static final Logger LOG = LoggerFactory.getLogger(ConversationSummaries.class);

    /** What this class needs of the store: one text value per key. */
    public interface Kv {
        String get(String key);

        void put(String key, String value);
    }

    private final SummaryRecords records;
    private final java.util.function.Supplier<RouteClaude> claude;
    private final Executor executor;
    private final SummaryInbox inbox;

    @Autowired
    public ConversationSummaries(ConversationStore store, ObjectProvider<RouteClaude> claude, Settings conf,
                                 ObjectProvider<java.util.concurrent.ExecutorService> executor) {
        this(kv(store), claude::getIfAvailable, conf, executor.getIfAvailable(), null);
    }

    /** Tests: {@code inbox} is the test inbox, {@code executor} may run the task at once. */
    public ConversationSummaries(Kv store, java.util.function.Supplier<RouteClaude> claude, Settings conf, Executor executor,
                                 Path inbox) {
        this.records = new SummaryRecords(store);
        this.claude = claude;
        this.executor = executor != null ? executor : Runnable::run;
        this.inbox = new SummaryInbox(() -> inbox != null ? inbox : Path.of(conf.conf(INBOX_SETTING, DEFAULT_INBOX)));
    }

    private static Kv kv(ConversationStore store) {
        return new Kv() {
            @Override
            public String get(String key) {
                return store.kv(key);
            }

            @Override
            public void put(String key, String value) {
                store.setKv(key, value);
            }
        };
    }

    // --- the end hook ---------------------------------------------------------------------------------------------

    @Override
    public void ended(ConversationSessions.Ended conversation) {
        long id = conversation.id();
        synchronized (this) {
            Store s = records.load();
            if (s.records.stream().noneMatch(r -> r.id == id)) {
                Rec r = new Rec();
                r.id = id;
                r.started = conversation.started();
                r.ended = conversation.ended();
                r.date = conversation.started().substring(0, 10);
                r.transcript = SummaryNote.transcript(conversation.messages());
                s.records.add(r);
                records.save(s);
            }
        }
        executor.execute(() -> {
            summarisePending();
            retryKept();
        });
    }

    /** Summarises every record that has no summary yet, oldest first; one failing does not stop the others. */
    public void summarisePending() {
        List<Long> todo = new ArrayList<>();
        synchronized (this) {
            for (Rec r : records.load().records) {
                if (r.status.equals("pending")) {
                    todo.add(r.id);
                }
            }
        }
        for (long id : todo) {
            try {
                summarise(id);
            } catch (RuntimeException e) {
                LOG.warn("conversation {}: the summary could not be made, it stays pending: {}", id, e.toString());
            }
        }
    }

    /** At start: the summaries that are only on the box go to the vault now, if they can. Never stops the start. */
    @PostConstruct
    void start() {
        executor.execute(() -> {
            try {
                retryKept();
            } catch (RuntimeException e) {
                LOG.warn("the summaries kept on the box could not be retried at start: {}", e.toString());
            }
        });
    }

    /**
     * Writes every {@code kept} summary to the vault's inbox, as the same one new file per conversation; a record whose
     * write fails again stays {@code kept}. Synchronized as a whole, so two passes never write the same note twice.
     */
    public synchronized void retryKept() {
        Store s = records.load();
        int written = 0;
        int failed = 0;
        String problem = "";
        for (Rec r : s.records) {
            if (!r.status.equals("done") || !r.vault.equals("kept") || r.text.isBlank()) {
                continue;
            }
            try {
                r.file = inbox.write(r, r.text);
                r.vault = "written";
                r.error = "";
                written++;
            } catch (IOException | RuntimeException e) {
                r.error = e.toString();
                problem = r.error;
                failed++;
            }
        }
        if (written > 0) {
            records.save(s);
            LOG.info("{} summary note(s) that were kept on the box are now in the second brain's inbox", written);
        }
        if (failed > 0) {
            LOG.warn("{} summary note(s) are still kept on the box only, the second brain's inbox cannot be written ({})",
                    failed, problem);
        }
    }

    private void summarise(long id) {
        Rec rec;
        synchronized (this) {
            rec = records.load().records.stream().filter(r -> r.id == id && r.status.equals("pending")).findFirst().orElse(null);
        }
        if (rec == null) {
            return;
        }
        RouteClaude c = claude.get();
        if (c == null) {
            throw new IllegalStateException("no Claude route");
        }
        RouteAnswer a = c.route(FIRST_ID + Math.floorMod(id, ID_SPAN), SummaryNote.SYSTEM,
                "The conversation (from " + rec.started + " to " + rec.ended + "):\n\n" + rec.transcript);
        if (a == null || a.error() || a.text() == null || a.text().isBlank()) {
            throw new IllegalStateException("Claude gave no summary (" + (a == null ? "null" : a.stderr()) + ")");
        }
        String note = ConversationStore.scrub(SummaryNote.render(rec, a.text()));  // scrubbed again: Claude may have copied one
        String where = "kept";
        String file = "";
        String problem = "";
        try {
            file = inbox.write(rec, note);
            where = "written";
        } catch (IOException | RuntimeException e) {
            problem = e.toString();
            LOG.warn("conversation {}: the note could not be written to the second brain's inbox ({}); the summary is kept in the box's own store",
                    id, problem);
        }
        synchronized (this) {
            Store s = records.load();
            for (Rec r : s.records) {
                if (r.id == id) {
                    r.status = "done";
                    r.vault = where;
                    r.file = file;
                    r.error = problem;
                    r.text = note;
                    r.firstLine = SummaryNote.firstLine(note);
                    r.transcript = "";
                }
            }
            records.save(s);
        }
    }

    // --- reading --------------------------------------------------------------------------------------------------

    /** The saved summaries for the homelab page, newest first: date, first line, and the vault's state. */
    public List<Map<String, Object>> list() {
        Path dir = inbox.dir();
        List<Map<String, Object>> out = new ArrayList<>();
        List<Rec> recs = records.load().records;
        for (int i = recs.size() - 1; i >= 0; i--) {
            Rec r = recs.get(i);
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("date", r.date);
            m.put("first_line", r.status.equals("pending") ? "Summary pending" : r.firstLine);
            m.put("vault", SummaryInbox.state(r, dir));
            out.add(m);
        }
        return out;
    }

    /** True when the question points back at an earlier conversation ("last time", "what did we decide", "vorige keer"). */
    public static boolean refersToEarlier(String question) {
        return SummaryRecall.refersToEarlier(question);
    }

    /** What an answer may use for this question, as one block for a prompt, empty when nothing applies ({@link SummaryRecall}). */
    public String promptBlock(String question) {
        return SummaryRecall.promptBlock(records.done(), question);
    }

    /**
     * The summaries, small talk included, for the weekly habit pass of H-036: each goes through {@code anonymise}, the same
     * step the pass applies to its other input, before it is returned. Nothing leaves here un-anonymised.
     */
    public List<String> forHabitPass(UnaryOperator<String> anonymise) {
        List<String> out = new ArrayList<>();
        for (Rec r : records.done()) {
            out.add(anonymise.apply(r.text));
        }
        return out;
    }
}
