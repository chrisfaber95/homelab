package dev.homelab.inbox.voice;

import dev.homelab.inbox.announce.Persona;
import dev.homelab.inbox.core.Effects.RouteAnswer;
import dev.homelab.inbox.core.Effects.RouteClaude;
import dev.homelab.inbox.door.ChatActions;
import dev.homelab.inbox.door.Ports.Health;
import dev.homelab.inbox.door.Ports.Search;
import dev.homelab.inbox.door.Result;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Claude answers every spoken request that is not a home command, status and approvals included (H-033). Claude runs
 * without tools, the way the router does ({@link RouteClaude}), so what it may use is what this class puts in the
 * prompt: the monitor's checks (the box's status), what runs and waits (tasks, draft briefs waiting for approval) and
 * the private search's answer to the question. Only the transcript and that text leave for Claude; the audio never
 * reaches this class. Claude changes nothing: approving is done by {@link VoiceTurns}, never by a model's words.
 * <p>
 * The runner reads its prompt from {@code share/r<id>}; the ids of voice turns count up from {@link #FIRST_ID}, far above
 * the task numbers, so they do not meet a router run's folder.
 */
public class ClaudeVoiceAnswerer implements VoiceAnswerer {

    static final int FIRST_ID = 900_000;
    private static final int ID_SPAN = 99_999;
    private static final Logger LOG = LoggerFactory.getLogger(ClaudeVoiceAnswerer.class);

    static final String SYSTEM = """
            You are kitt, the voice of Chris's homelab box. Your answer is read out loud, so write plain spoken sentences:
            one to five short sentences, no markdown, no lists, no links, no code. Use only the facts in the box notes
            below the question; when they do not hold the answer, say you do not know. You cannot change anything and
            you never approve, build, start or stop anything yourself. If Chris is telling you to approve a brief (an
            order like "approve H-033", not a question about approving), answer with exactly APPROVE and the brief's id,
            for example APPROVE H-033, and nothing else: the box then reads the brief back and asks him to say yes. A
            question about approving ("should I approve H-033?", "what is waiting for approval?") is answered in words. Questions that only mention lights or briefs
            are just questions: answer them, do not act.
            """;

    private final Supplier<String> language;
    private final RouteClaude claude;
    private final Health health;
    private final ChatActions chat;
    private final Search search;
    private final AtomicInteger next = new AtomicInteger();

    public ClaudeVoiceAnswerer(RouteClaude claude, Health health, ChatActions chat, Search search) {
        this(claude, health, chat, search, () -> "en");
    }

    /** {@code language} gives {@code en} or {@code nl} on every answer: kitt's language picker (see {@link Persona}). */
    public ClaudeVoiceAnswerer(RouteClaude claude, Health health, ChatActions chat, Search search, Supplier<String> language) {
        this.language = language;
        this.claude = claude;
        this.health = health;
        this.chat = chat;
        this.search = search;
    }

    @Override
    public String answer(String transcript) {
        String prompt = "Chris asked: " + transcript + "\n\nBox notes:\n" + notes(transcript);
        long id = FIRST_ID + Math.floorMod(next.getAndIncrement(), ID_SPAN);
        RouteAnswer a;
        try {
            a = claude.answer(id, system(), prompt);  // ANSWER_MODEL (Haiku): quick
        } catch (RuntimeException e) {
            LOG.warn("voice: the Claude call failed: {}", e.toString());
            return null;
        }
        if (a == null || a.error() || a.text() == null || a.text().isBlank()) {
            LOG.warn("voice: Claude gave no answer ({})", a == null ? "null" : a.stderr());
            return null;
        }
        return a.text().strip();
    }

    /** kitt's character and the language of the picker, then the rules of an answer. */
    public String system() {
        String lang;
        try {
            lang = language.get();
        } catch (RuntimeException e) {
            lang = "en";
        }
        return Persona.rules("nl".equals(lang) ? "nl" : "en") + SYSTEM;
    }

    /** The box's status, what is running or waiting, the drafts to approve and the private search; each part may be missing. */
    String notes(String question) {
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
        try {
            Result r = search.ask(question);
            if (r.status() == 200 && Boolean.TRUE.equals(r.get("found"))) {
                b.append("Private search says: ").append(r.get("answer")).append('\n');
            } else {
                b.append("Private search found nothing relevant.\n");
            }
        } catch (RuntimeException e) {
            b.append("Private search: not available\n");
        }
        return b.toString();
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
