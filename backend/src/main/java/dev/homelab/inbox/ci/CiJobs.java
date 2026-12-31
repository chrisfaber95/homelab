package dev.homelab.inbox.ci;

/** What the core asks of GitHub Actions besides reading JSON (FT-3): the log of a job, and running CI again. */
public interface CiJobs {

    /** The plain log of one job; throws {@code GitHubHttpException} when GitHub refuses. */
    String log(String slug, long jobId);

    /** Start a finished run again; throws {@code GitHubHttpException} when GitHub refuses (needs Actions: write). */
    void rerun(String slug, long runId);
}
