package dev.homelab.inbox.read;

import dev.homelab.inbox.forge.ForgeFeed;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Forge's row in "Nu bezig", its state and its log for the pages, from what {@link ForgeFeed} holds: nothing here asks forge
 * anything. Start and Stop are in {@code proxy.ForgeController}.
 */
@Component
public class Forge {

    public static final String LIVE_KEY = "f1";
    public static final String UNREACHABLE = "Forge is not reachable (is homelab-app-forge running?).";
    private static final int LOG_LIMIT = 500;
    private static final Pattern ISO = Pattern.compile("\\d{4}-\\d{2}-\\d{2}T[\\d:+.-]+");
    private static final Pattern TOOL = Pattern.compile("[A-Z][A-Za-z_]*:.*", Pattern.DOTALL);

    private final Settings settings;
    private final ForgeFeed feed;
    private final Clock clock;

    public Forge(Settings settings, ForgeFeed feed, Clock clock) {
        this.settings = settings;
        this.feed = feed;
        this.clock = clock;
    }

    private static boolean running(Map<String, Object> data) {
        if (data.get("running") instanceof Boolean b) {
            return b;
        }
        Object word = data.get("status") != null && Text.truthy(data.get("status")) ? data.get("status") : data.get("state");
        return Text.truthy(word) && "running".equals(Text.pyStr(word).toLowerCase(java.util.Locale.ROOT));
    }

    /** The pages' view of forge's own state, the same as {@code GET /api/forge} ({@code ForgeState} in openapi.yaml). */
    private static Map<String, Object> view(Map<String, Object> data) {
        Map<String, Object> v = new LinkedHashMap<>();
        v.put("running", running(data));
        v.put("step", data.get("step"));
        v.put("project", data.get("project"));
        v.put("activity", data.get("activity"));
        v.put("started", data.get("started_at"));
        v.put("paused", Text.truthy(data.get("paused")));
        v.put("pause_reason", data.get("pause_reason"));
        v.put("paused_until", data.get("paused_until"));
        v.put("fault", data.get("fault"));
        return v;
    }

    /** After a Start or Stop: forge answered, so a lost connection to it is made again at once. */
    public void retryNow() {
        feed.retryNow();
    }

    /** Forge's state now, or empty when it can't be reached. For the Forge card and the morning briefing. */
    public Optional<Map<String, Object>> status() {
        return feed.state().map(Forge::view);
    }

    /** Forge's row in "Nu bezig", or empty when it is not working. */
    public Optional<Map<String, Object>> liveItem() {
        Map<String, Object> data = status().orElse(null);
        if (data == null || !Boolean.TRUE.equals(data.get("running"))) {
            return Optional.empty();
        }
        Object step = Text.truthy(data.get("step")) ? data.get("step") : "running";
        Object what = Text.truthy(data.get("activity")) ? data.get("activity")
                : Boolean.TRUE.equals(data.get("paused")) ? "paused: " + Text.pyStr(data.get("pause_reason"))
                : "step " + Text.pyStr(step);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("key", LIVE_KEY);
        item.put("title", "Forge");
        item.put("what", what);
        item.put("repo", Text.truthy(data.get("project")) ? data.get("project") : "own projects");
        item.put("model", "Claude (own login)");
        item.put("url", settings.forgePageUrl() + "/");
        item.put("cancel", null);
        item.put("started", Text.truthy(data.get("started")) ? data.get("started") : Text.isoUtc(clock.instant()));
        return Optional.of(item);
    }

    /** The colour of a log line: forge's own words, a tool it used, or something that went wrong. */
    static String kindOf(String text) {
        String low = text.toLowerCase(java.util.Locale.ROOT);
        if (low.startsWith("refused") || low.startsWith("paused") || low.contains("failed") || low.contains("not built")) {
            return "error";
        }
        if (low.startsWith("claude ") || low.startsWith("out of tokens")) {
            return "claude";
        }
        return TOOL.matcher(text).matches() ? "tool" : "info";
    }

    private Map<String, Object> logLine(Object line) {
        String s = Text.pyStr(line);
        int space = s.indexOf(' ');
        String at = space < 0 ? s : s.substring(0, space);
        String text = space < 0 ? "" : s.substring(space + 1);
        if (text.isEmpty() || !ISO.matcher(at).matches()) {
            at = Text.isoUtc(clock.instant());
            text = s;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("at", at);
        out.put("kind", kindOf(text));
        out.put("text", Text.cut(text, 600));
        return out;
    }

    /** At most 500 lines of forge's log from line {@code start} on, or empty when forge can't be reached. */
    public Optional<Map<String, Object>> log(long start) {
        return feed.log(Math.max(0, start), LOG_LIMIT).map(part -> {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("lines", part.lines().stream().map(this::logLine).toList());
            out.put("next", part.next());
            out.put("done", !feed.state().map(Forge::running).orElse(false));
            return out;
        });
    }
}
