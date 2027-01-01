package dev.homelab.inbox.voice;

import dev.homelab.inbox.door.ChatActions;
import dev.homelab.inbox.door.Ports.Health;
import dev.homelab.inbox.door.Ports.Search;
import dev.homelab.inbox.door.Result;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** What Claude is told about the box with a question, as it has no tools to look itself. */
final class BoxNotes {

    private final Health health;
    private final ChatActions chat;
    private final Search search;

    BoxNotes(Health health, ChatActions chat, Search search) {
        this.health = health;
        this.chat = chat;
        this.search = search;
    }

    /** The box's status, what is running or waiting, the drafts to approve and the private search; each part may be missing. */
    String about(String question) {
        StringBuilder b = new StringBuilder();
        try {
            List<String> lines = new ArrayList<>();
            new TreeMap<>(health.checks()).forEach((n, c) -> lines.add(n + ": " + c.get("status") + " " + c.get("text")));
            b.append("Health checks:\n").append(lines.isEmpty() ? "none available\n" : String.join("\n", lines) + "\n");
        } catch (RuntimeException e) {
            b.append("Health checks: not available\n");
        }
        b.append("Running, queued and waiting tasks:\n").append(list(chat.tasksState("kitt"), "tasks", "id", "status", "what"));
        b.append("Draft briefs waiting for Chris to approve:\n").append(list(chat.drafts("kitt"), "briefs", "id", "title"));
        b.append(searchNotes(question));
        return b.toString();
    }

    /** The quick ranked search (about 2 s); where there is none (tests, shadow), the search's own answer as before. */
    private String searchNotes(String question) {
        if (search == null) {
            return "Private search: not available\n";
        }
        try {
            Result f = search.find(question);
            if (f.status() == 200) {
                if (!(f.get("results") instanceof List<?> hits) || hits.isEmpty()) {
                    return "Private search found nothing relevant.\n";
                }
                StringBuilder b = new StringBuilder("Private search (best matches, newest facts win; the repo wins over notes):\n");
                for (Object o : hits) {
                    if (o instanceof Map<?, ?> m) {
                        b.append("- ").append(m.get("path")).append(" \u00b7 ").append(m.get("location")).append(" \u00b7 ")
                                .append(m.get("date")).append(": ")
                                .append(String.valueOf(m.get("snippet")).replace('\n', ' ')).append('\n');
                    }
                }
                return b.toString();
            }
            if (f.status() != 501) {
                return "Private search: not available (" + f.error() + ")\n";
            }
            Result r = search.ask(question);
            if (r.status() == 200 && Boolean.TRUE.equals(r.get("found"))) {
                return "Private search says: " + r.get("answer") + "\n";
            }
            return "Private search found nothing relevant.\n";
        } catch (RuntimeException e) {
            return "Private search: not available\n";
        }
    }

    private static String list(Result r, String key, String... fields) {
        if (r.status() != 200 || !(r.get(key) instanceof List<?> items) || items.isEmpty()) {
            return "none\n";
        }
        StringBuilder b = new StringBuilder();
        for (Object o : items) {
            if (o instanceof Map<?, ?> m) {
                List<String> parts = new ArrayList<>();
                for (String f : fields) {
                    parts.add(String.valueOf(m.get(f)));
                }
                b.append("- ").append(String.join(" ", parts)).append('\n');
            }
        }
        return b.toString();
    }
}
