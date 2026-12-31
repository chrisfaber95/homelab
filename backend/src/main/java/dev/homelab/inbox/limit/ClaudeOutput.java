package dev.homelab.inbox.limit;

import java.util.ArrayList;
import java.util.List;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * What the output of one finished Claude run says: that Claude answered, or the text of its failure. It reads the CLI's
 * own documents ({@code --output-format json} and {@code stream-json}) and the {@code result} event of the runner scripts,
 * which carry Claude's document as {@code raw} ({@code runner/SCHEMA.md}).
 *
 * @param failure everything in the output that may say why the run failed; empty when Claude answered
 */
record ClaudeOutput(boolean answered, String failure) {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final List<String> RUNNER_ERRORS = List.of("text", "stderr", "detail", "output_tail");

    static ClaudeOutput read(String stdout, String stderr, int code) {
        List<String> why = new ArrayList<>();
        boolean answered = false;
        for (String line : stdout.split("\n")) {
            JsonNode doc = document(line);
            if (doc == null) {
                if (code != 0 && !line.isBlank() && !line.startsWith("{")) {
                    why.add(line.strip());
                }
                continue;
            }
            for (JsonNode event : doc.isArray() ? doc : List.of(doc)) {
                answered |= event(event, why);
            }
        }
        if (answered) {
            return new ClaudeOutput(true, "");
        }
        if (code != 0) {
            why.add(stderr);
        }
        return new ClaudeOutput(false, String.join("\n", why).strip());
    }

    /** True when the event is a real answer; otherwise it adds what the event says of a failure. */
    private static boolean event(JsonNode e, List<String> why) {
        JsonNode info = e.path("rate_limit_info");
        if ("rejected".equals(info.path("status").asString(""))) {
            long resets = info.path("resetsAt").asLong(0);
            why.add("usage limit reached" + (resets > 0 ? "|" + resets : ""));
        }
        boolean runner = "result".equals(e.path("event").asString(""));
        JsonNode claude = runner ? e.path("raw") : e;
        if (claude.isObject() && (claude.has("result") || claude.has("is_error"))) {
            String text = claude.path("result").asString("");
            if (!claude.path("is_error").asBoolean(false) && !text.isBlank()) {
                return true;
            }
            why.add(text);
        }
        if (runner) {
            RUNNER_ERRORS.forEach(field -> why.add(e.path(field).asString("")));
        }
        return false;
    }

    /** The line as JSON when it can matter here; a run's log has thousands of lines that cannot. */
    private static JsonNode document(String line) {
        String l = line.strip();
        if (!l.startsWith("{") && !l.startsWith("[")
                || !(l.contains("\"result\"") || l.contains("\"is_error\"") || l.contains("\"rate_limit_info\""))) {
            return null;
        }
        try {
            return JSON.readTree(l);
        } catch (RuntimeException e) {
            return null;
        }
    }
}
