package dev.homelab.inbox.door;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One route of a door: the method and path it answers, and the code that answers ({@code handler}). {@code path} is
 * written as in {@code backend/openapi.yaml} ({@code /api/logs/{key}}); {@code DoorContractTest} reads the doors' route
 * lists and fails when one is not in that file, so a route exists only by being in such a list.
 */
public record Route<H>(String method, String path, Pattern pattern, H handler) {

    private static final Pattern PART = Pattern.compile("\\{[a-z]+}");

    /** {@code parts}: what each {@code {part}} of the path matches, in order, as a regex without groups. */
    public static <H> Route<H> get(String path, H handler, String... parts) {
        return new Route<>("GET", path, compile(path, parts), handler);
    }

    public static <H> Route<H> post(String path, H handler, String... parts) {
        return new Route<>("POST", path, compile(path, parts), handler);
    }

    private static Pattern compile(String path, String[] parts) {
        StringBuilder regex = new StringBuilder();
        Matcher m = PART.matcher(path);
        int from = 0;
        int n = 0;
        while (m.find()) {
            regex.append(Pattern.quote(path.substring(from, m.start()))).append('(').append(parts[n++]).append(')');
            from = m.end();
        }
        if (n != parts.length) {
            throw new IllegalArgumentException(path + " has " + n + " parts, not " + parts.length);
        }
        return Pattern.compile(regex.append(Pattern.quote(path.substring(from))).toString());
    }

    /** The values of the path's parts when this route answers the call; empty when it does not. */
    public Optional<List<String>> match(String method, String path) {
        Matcher m = pattern.matcher(path);
        if (!this.method.equals(method) || !m.matches()) {
            return Optional.empty();
        }
        List<String> values = new ArrayList<>();
        for (int i = 1; i <= m.groupCount(); i++) {
            values.add(m.group(i));
        }
        return Optional.of(values);
    }
}
