package dev.homelab.inbox.voice;

import dev.homelab.inbox.core.CommandRunner;
import dev.homelab.inbox.core.CommandRunner.Command;
import dev.homelab.inbox.core.CommandRunner.Finished;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The real idea run: {@code sudo -n -u claude <bin>/homelab-kitt-idea <id> <model>} with the prompt on stdin, Claude's
 * {@code stream-json} on stdout (docs/kitt.md, "The idea run"). The text of every assistant message is collected as it
 * arrives, so a run that is cut short still has what it found. Interrupting the calling thread kills the process.
 */
public class LiveIdeaModel implements IdeaModel {

    private static final Pattern LIMIT = Pattern.compile("usage limit|limit reached|hit your limit|rate limit",
            Pattern.CASE_INSENSITIVE);

    private final dev.homelab.inbox.core.RunRecords runs;
    private final CommandRunner commands;
    private final JsonMapper json;
    private final List<String> base;

    /** {@code base}: the command up to the id, e.g. {@code sudo -n -u claude /srv/.../bin/homelab-kitt-idea}. */
    public LiveIdeaModel(CommandRunner commands, JsonMapper json, List<String> base) {
        this(commands, json, base, null);
    }

    /** {@code runs}: where the run leaves its record (H-040); null for none. */
    public LiveIdeaModel(CommandRunner commands, JsonMapper json, List<String> base,
                         dev.homelab.inbox.core.RunRecords runs) {
        this.runs = runs;
        this.commands = commands;
        this.json = json;
        this.base = List.copyOf(base);
    }

    @Override
    public Outcome run(Request req, Consumer<String> partial) throws InterruptedException {
        List<String> said = new ArrayList<>();
        String[] result = {null};
        boolean[] error = {false};
        Consumer<String> onLine = line -> {
            JsonNode ev;
            try {
                ev = json.readTree(line);
            } catch (RuntimeException e) {
                return; // a warning line
            }
            String type = ev.path("type").asString("");
            if (type.equals("assistant")) {
                StringBuilder b = new StringBuilder();
                ev.path("message").path("content").forEach(c -> {
                    if ("text".equals(c.path("type").asString("")) && !c.path("text").asString("").isBlank()) {
                        b.append(c.path("text").asString("").strip());
                    }
                });
                if (b.length() > 0) {
                    said.add(b.toString());
                    partial.accept(String.join("\n\n", said));
                }
            } else if (type.equals("result")) {
                result[0] = ev.path("result").asString("");
                error[0] = ev.path("is_error").asBoolean(false);
            }
        };
        List<String> args = new ArrayList<>(base);
        args.add(String.valueOf(req.id()));
        args.add(req.model());
        var rec = runs == null ? null : runs.start(null, "idea", "read", req.conversation(), (int) req.budget().toSeconds());
        Finished f = null;
        try {
            f = commands.run(Command.of(args).withStdin(req.prompt()).withOnLine(onLine)
                    .withTimeout(req.budget().plusSeconds(30)));
        } finally {
            if (rec != null) {
                String out = result[0] != null && !result[0].isBlank() ? result[0] : String.join("\n\n", said);
                String o = f == null ? dev.homelab.inbox.core.RunRecords.FAILED
                        : f.timedOut() ? dev.homelab.inbox.core.RunRecords.TIMED_OUT
                        : error[0] || (f.code() != 0 && result[0] == null) ? dev.homelab.inbox.core.RunRecords.FAILED
                        : dev.homelab.inbox.core.RunRecords.DONE;
                runs.finish(rec.id(), o, out);
            }
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException();
        }
        String err = f.stderr().strip();
        String text = result[0] != null && !result[0].isBlank() ? result[0] : String.join("\n\n", said);
        String all = text + " " + err;
        if (error[0] || (f.code() != 0 && result[0] == null)) {
            String why = result[0] != null && !result[0].isBlank() ? result[0]
                    : err.isEmpty() ? "the run ended with exit code " + f.code() : tail(err);
            return LIMIT.matcher(all).find() ? Outcome.limit(tail(why)) : Outcome.failed(tail(why));
        }
        return Outcome.done(text);
    }

    private static String tail(String s) {
        String t = s.strip();
        return t.length() > 300 ? t.substring(0, 300) + "…" : t;
    }
}
