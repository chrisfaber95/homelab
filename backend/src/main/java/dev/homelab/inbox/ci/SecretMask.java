package dev.homelab.inbox.ci;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Hides what looks like a secret in text from outside (a CI log) before it goes to Claude or into the database (FT-3).
 * GitHub hides only the secrets it knows; a test can print another one. It rather hides too much than too little.
 */
public final class SecretMask {

    static final String HIDDEN = "[hidden]";
    private static final Map<Pattern, String> RULES = new LinkedHashMap<>();

    static {
        rule("-----BEGIN [A-Z ]*PRIVATE KEY-----[\\s\\S]*?(-----END [A-Z ]*PRIVATE KEY-----|\\z)", HIDDEN);
        // Known shapes: GitHub, Anthropic and OpenAI, Slack, AWS, Google, GitLab, Tailscale, JSON web tokens.
        rule("\\b(gh[pousr]_|github_pat_|sk-|xox[a-z]-|glpat-|tskey-|AKIA|ASIA|AIza)[A-Za-z0-9_-]{8,}", HIDDEN);
        rule("\\beyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]*", HIDDEN);
        rule("(?i)\\b(bearer|basic)\\s+[A-Za-z0-9+/=._~-]{8,}", "$1 " + HIDDEN);
        rule("(?i)([a-z][a-z0-9+.-]*://[^\\s:/@]*):[^\\s@/]+@", "$1:" + HIDDEN + "@");
        // NAME=value, "name": "value", --name value: when the name says it is a secret.
        rule("(?i)([\\w.-]*(?:password|passwd|secret|token|api[_-]?key|private[_-]?key|credential)[\\w.-]*[\"']?\\s*[:=]\\s*)"
                + "(\"[^\"]*\"|'[^']*'|[^\\s,;]+)", "$1" + HIDDEN);
    }

    private SecretMask() {}

    private static void rule(String pattern, String replacement) {
        RULES.put(Pattern.compile(pattern), replacement);
    }

    public static String hide(String text) {
        String out = text;
        for (Map.Entry<Pattern, String> rule : RULES.entrySet()) {
            out = rule.getKey().matcher(out).replaceAll(rule.getValue());
        }
        return out;
    }
}
