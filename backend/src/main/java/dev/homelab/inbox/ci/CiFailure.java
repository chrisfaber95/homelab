package dev.homelab.inbox.ci;

import dev.homelab.inbox.core.Effects.GitHubHttpException;
import dev.homelab.inbox.core.Effects.GitHubReads;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import tools.jackson.databind.JsonNode;

/**
 * Why the CI of a commit is not green (FT-3): the failed jobs with the end of their log, secrets hidden, and the runs
 * that can be started again.
 */
public record CiFailure(boolean busy, List<Long> runs, List<Job> jobs) {

    /** {@code network}: it failed on a download or the runner itself, not on the code. */
    public record Job(String name, String step, String log, boolean network) {
        String title() {
            return step.isEmpty() ? name : name + " (" + step + ")";
        }
    }

    private static final int LOG_CHARS = 6000;
    private static final Pattern NOISE = Pattern.compile("(?m)^\\d{4}-\\d\\d-\\d\\dT[\\d:.]+Z ?|\\u001B\\[[0-9;]*m");
    private static final Pattern NETWORK = Pattern.compile("(?i)ECONNRESET|ETIMEDOUT|EAI_AGAIN|could not resolve host|"
            + "temporary failure in name resolution|TLS handshake timeout|50[234] (bad gateway|service unavailable|gateway time)|"
            + "429 too many requests|could not transfer artifact|failed to (download|fetch) https?://|the runner has received a shutdown signal|"
            + "lost communication with the server");
    private static final int NETWORK_LINES = 25;

    /** Asks GitHub about the Actions runs of {@code sha}. A log that can't be read is left out, its job is not. */
    public static CiFailure of(GitHubReads github, CiJobs ci, String slug, String sha) {
        boolean busy = false;
        List<Long> runs = new ArrayList<>();
        List<Job> jobs = new ArrayList<>();
        for (JsonNode run : items(github.get("/repos/" + slug + "/actions/runs?head_sha=" + sha + "&per_page=100"), "workflow_runs")) {
            CiRules.Run r = new CiRules.Run(run.path("id").asLong(0), "", run.path("status").asString(""),
                    run.path("conclusion").asString(null), "");
            busy |= !r.ended();
            if (!r.red() && !r.cancelled()) {
                continue;
            }
            runs.add(r.id());
            for (JsonNode job : items(github.get("/repos/" + slug + "/actions/runs/" + r.id() + "/jobs?per_page=100"), "jobs")) {
                if ("failure".equals(job.path("conclusion").asString("")) || "timed_out".equals(job.path("conclusion").asString(""))) {
                    jobs.add(job(ci, slug, job));
                }
            }
        }
        return new CiFailure(busy, runs, jobs);
    }

    /** Every failed job failed on the network: running it again is worth more than a repair. */
    public boolean onlyNetwork() {
        return !jobs.isEmpty() && jobs.stream().allMatch(Job::network);
    }

    /** "build (npm test), lint". */
    public String names() {
        return String.join(", ", jobs.stream().map(Job::title).toList());
    }

    private static Job job(CiJobs ci, String slug, JsonNode job) {
        String step = "";
        for (JsonNode s : items(job, "steps")) {
            if ("failure".equals(s.path("conclusion").asString(""))) {
                step = s.path("name").asString("");
                break;
            }
        }
        String log;
        try {
            log = lastPart(ci.log(slug, job.path("id").asLong(0)));
        } catch (GitHubHttpException e) {
            log = "";
        }
        String end = String.join("\n", log.lines().skip(Math.max(0, log.lines().count() - NETWORK_LINES)).toList());
        return new Job(job.path("name").asString(""), step, log, NETWORK.matcher(end).find());
    }

    /** The log up to the first error GitHub marks (after it comes only the clean-up), and of that the end. */
    static String lastPart(String raw) {
        String log = NOISE.matcher(raw).replaceAll("");
        int error = log.indexOf("##[error]");
        if (error >= 0) {
            int end = log.indexOf('\n', error);
            log = end < 0 ? log : log.substring(0, end);
        }
        log = SecretMask.hide(log).strip(); // before the cut: half a secret has no shape to recognise
        return log.length() <= LOG_CHARS ? log : "[...]\n" + log.substring(log.length() - LOG_CHARS);
    }

    private static List<JsonNode> items(JsonNode answer, String field) {
        List<JsonNode> out = new ArrayList<>();
        if (answer != null && answer.path(field).isArray()) {
            answer.get(field).forEach(out::add);
        }
        return out;
    }
}
