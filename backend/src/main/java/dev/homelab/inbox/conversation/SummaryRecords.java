package dev.homelab.inbox.conversation;

import java.util.ArrayList;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.json.JsonMapper;

/** The box's own list of summaries: one JSON value in {@code kv} ({@value ConversationSummaries#KEY}). */
final class SummaryRecords {

    private static final Logger LOG = LoggerFactory.getLogger(SummaryRecords.class);
    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** One saved summary. {@code vault}: {@code written} (a note is in raw/inbox), {@code kept} (only in the box's own store). */
    public static final class Rec {
        public long id;
        public String date;
        public String started;
        public String ended;
        public String status = "pending";  // pending | done
        public String vault = "";          // written | kept
        public String file = "";
        public String firstLine = "";
        public String text = "";
        public String error = "";
        public String transcript = "";     // already scrubbed; dropped once the summary is made
    }

    public static final class Store {
        public List<Rec> records = new ArrayList<>();
    }

    private final ConversationSummaries.Kv store;

    SummaryRecords(ConversationSummaries.Kv store) {
        this.store = store;
    }

    Store load() {
        String raw = store.get(ConversationSummaries.KEY);
        if (raw == null || raw.isBlank()) {
            return new Store();
        }
        try {
            return JSON.readValue(raw, Store.class);
        } catch (RuntimeException e) {
            LOG.warn("conversation summaries: the saved list could not be read: {}", e.toString());
            throw e;
        }
    }

    void save(Store s) {
        store.put(ConversationSummaries.KEY, JSON.writeValueAsString(s));
    }

    /** The records that have their summary, oldest first. */
    List<Rec> done() {
        List<Rec> out = new ArrayList<>();
        for (Rec r : load().records) {
            if (r.status.equals("done")) {
                out.add(r);
            }
        }
        return out;
    }
}
