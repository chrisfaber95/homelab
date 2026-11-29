package dev.homelab.inbox.core;

import dev.homelab.inbox.read.Jobs.Job;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * The text and the pure rules of jobs and research runs (H-026 K6): the research prompt and limits, the report header
 * and check, "nothing to report", the job prompt of a Claude run and the repo watcher's look-back. All of it is a
 * port of {@code bin/homelab_inbox/jobs.py}; the Dutch prompt text is kept word for word because the model reads it.
 */
public final class JobText {

    private JobText() {}

    public static final String NOTHING_MARKER = "NOTHING TO REPORT";
    public static final String RESEARCH_JOB = "research";
    public static final List<String> RESEARCH_MODES = List.of("quick", "deep");
    public static final int NTFY_DELIVER_CHARS = 4000;

    private static final DateTimeFormatter ISO_SECONDS = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssxxx");

    /** How the page names a job kind in a prompt ({@code JOB_KINDS}). */
    static final Map<String, String> KIND_NL = Map.of("box-report", "boxrapport", "repo-chore", "repo-klus",
            "digest", "digest", "script", "script", "repo-watch", "repo-waker", "research", "onderzoek");

    /** How a Claude run looks in the job history, derived from its task ({@code TASK_TO_RUN}). */
    static final Map<String, String> TASK_TO_RUN = Map.ofEntries(Map.entry("queued", "queued"),
            Map.entry("running", "running"), Map.entry("waiting", "question"), Map.entry("pr_open", "pr"),
            Map.entry("merged", "pr"), Map.entry("closed", "pr"), Map.entry("answered", "ok"),
            Map.entry("capped", "capped"), Map.entry("cancelled", "cancelled"), Map.entry("failed", "failed"),
            Map.entry("refused", "failed"));

    private static final String RESEARCH_PROMPT = """
            This is a research run (read only): answer the question below with a report. Mode: {mode}.
            {limits}

            Question:
            {question}

            Rules for the report (skill research-reports):
            - First query the private search index: `homelab-search query "<text>" -k 8 --json` (and `--source`/`--project` if
              needed). Only then the web (WebSearch, WebFetch). Don't start on the web before you have tried the index.
            - Every claim has a source. Web: a link. Private search: source, location and date of the hit, as the index gives them.
              Leave out a claim without a source, or mark it as "not found". Don't guess and don't fill in from memory.
            - No logging in to sites and no sources behind a paywall.
            - You change nothing: no commit, branch or PR, no files, no machine changes. Your tools don't allow it anyway.
            - No question back: make a reasonable assumption and name it.
            - End with `ANSWER:` and then the report in Markdown, with exactly these parts:
              `## Answer` (the findings, each claim with its source after or below it),
              `## Sources` (all sources: links, and for private search source, location, date),
              `## Searched` (what you searched: the search terms in the private index and on the web).
            - If you found nothing relevant, write `NOTHING FOUND` as the first line after `ANSWER:`, say so in one sentence, and
              fill in only `## Searched`. No guess, no general knowledge as an answer.""";

    private static final String LIMITS_QUICK = "Quick: you have a few minutes (at most {minutes} minutes and {turns} "
            + "turns) and use a handful of sources (at most about 5). Keep it small.";
    private static final String LIMITS_DEEP = "Deep: up to the limit of an inbox task ({minutes} minutes, {turns} "
            + "turns). Read sources thoroughly and compare them; dig further where they contradict each other.";

    /** {@code research_prompt}: {@code limits} is {@code {minutes, turns}} from {@link JobSettings#researchLimits}. */
    public static String researchPrompt(String mode, String question, int[] limits) {
        String text = ("quick".equals(mode) ? LIMITS_QUICK : LIMITS_DEEP).replace("{minutes}", String.valueOf(limits[0]))
                .replace("{turns}", String.valueOf(limits[1]));
        return RESEARCH_PROMPT.replace("{mode}", mode).replace("{limits}", text).replace("{question}", question);
    }

    /** The lines of the job's own instruction that define "nothing to report". */
    public static String nothingStatement(Job job) {
        return job.instruction().lines().map(String::strip).filter(l -> l.contains(NOTHING_MARKER))
                .collect(java.util.stream.Collectors.joining("\n"));
    }

    private static final String STRIP = " .!*_`#:";

    /** {@code is_nothing}: the first line, stripped of punctuation and markup, is the marker (any case). */
    public static boolean isNothing(String text) {
        String first = (text == null ? "" : text.strip()).lines().findFirst().orElse("");
        int a = 0;
        int b = first.length();
        while (a < b && STRIP.indexOf(first.charAt(a)) >= 0) {
            a++;
        }
        while (b > a && STRIP.indexOf(first.charAt(b - 1)) >= 0) {
            b--;
        }
        return first.substring(a, b).toUpperCase(Locale.ROOT).equals(NOTHING_MARKER);
    }

    /** {@code since_day}: the start (UTC, {@code ...Z}) of the previous run's day in {@code tz}; no previous run means
     * the start of yesterday; never further back than {@code maxDays}. */
    public static String sinceDay(String previous, Instant now, ZoneId tz, int maxDays) {
        Instant ref = previous != null ? parseInstant(previous) : now.minus(Duration.ofDays(1));
        ZonedDateTime start = ref.atZone(tz).toLocalDate().atStartOfDay(tz);
        ZonedDateTime limit = now.atZone(tz).minusDays(maxDays);
        if (start.isBefore(limit)) {
            start = limit;
        }
        return start.withZoneSameInstant(ZoneOffset.UTC).format(ISO_SECONDS).replace("+00:00", "Z");
    }

    static Instant parseInstant(String iso) {
        return java.time.OffsetDateTime.parse(iso).toInstant();
    }

    static String iso(Instant t) {
        return t.atOffset(ZoneOffset.UTC).format(ISO_SECONDS);
    }

    static String iso(ZonedDateTime t) {
        return t.format(ISO_SECONDS);
    }

    /** {@code job_prompt} for the kinds that need no gathered data; the caller adds the data for the others. */
    public static String jobPrompt(Job job, String gathered, int[] researchLimits) {
        String skills = job.skills().isEmpty() ? "" : "Use the skill(s) for this: " + String.join(", ", job.skills()) + ".";
        if ("research".equals(job.kind())) {
            return researchPrompt(job.mode(), job.instruction(), researchLimits)
                    + (skills.isEmpty() ? "" : "\n\n" + skills);
        }
        java.util.ArrayList<String> parts = new java.util.ArrayList<>();
        parts.add("This is the scheduled job '" + job.name() + "' (" + job.kind() + "), not typed by the user; they aren't "
                + "watching.\n\n" + job.instruction());
        switch (job.kind()) {
            case "box-report", "digest", "repo-watch" -> parts.add("Below is the gathered data. End with "
                    + "ANSWER: (your report or digest); commit nothing.\n\n"
                    + (gathered.length() > 30000 ? gathered.substring(0, 30000) : gathered));
            case "script" -> {
                java.util.ArrayList<String> cmd = new java.util.ArrayList<>();
                cmd.add(job.script());
                cmd.addAll(job.args());
                parts.add("Run `" + String.join(" ", cmd) + "` in this working copy (as this account, without root) and "
                        + "summarise the output as asked above. End with ANSWER:; commit nothing.");
            }
            default -> parts.add("Make the change on this branch and end with DONE:. If there is nothing to do, end "
                    + "with ANSWER: and why (then there is no PR).");
        }
        if (!skills.isEmpty()) {
            parts.add(skills);
        }
        return String.join("\n\n", parts);
    }

    private static final Pattern SCRIPT_TAGS = Pattern.compile("(?is)<(script|style|nav|footer|header)\\b.*?</\\1>");
    private static final Pattern TAGS = Pattern.compile("<[^>]+>");

    /** {@code html_text}: a web page as plain text. */
    public static String htmlText(String raw) {
        String s = TAGS.matcher(SCRIPT_TAGS.matcher(raw).replaceAll(" ")).replaceAll(" ");
        return org.springframework.web.util.HtmlUtils.htmlUnescape(s).replaceAll("\\s+", " ").strip();
    }
}
