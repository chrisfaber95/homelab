package dev.homelab.inbox.door;

import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.door.Ports.JobInfo;
import dev.homelab.inbox.door.Ports.JobsPort;
import dev.homelab.inbox.meal.PlanJob;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** The jobs of a chat client: list and run them, ask a research question (H-017), make the dinner plan now (H-039). */
class ClientJobs {

    private final ClientAccess access;
    private final ConversationNotes notes;
    private final JobsPort jobs;
    private final DoorSettings settings;
    /** The weekly job, so that "plan now" makes the same plan the timer would. */
    private volatile PlanJob planJob;

    ClientJobs(ClientAccess access, ConversationNotes notes, JobsPort jobs, DoorSettings settings) {
        this.access = access;
        this.notes = notes;
        this.jobs = jobs;
        this.settings = settings;
    }

    void attach(PlanJob j) {
        this.planJob = j;
    }

    Result list(String client) {
        Result refused = access.refused(client, "read");
        if (refused != null) {
            return refused;
        }
        List<Object> out = new ArrayList<>();
        for (Map.Entry<String, JobInfo> e : new TreeMap<>(jobs.jobs()).entrySet()) {
            JobInfo j = e.getValue();
            String when = j.schedule() != null && !j.schedule().isEmpty() ? j.schedule() : j.when();
            out.add(Result.of(0, "name", e.getKey(), "kind", j.kind(), "when", when, "paused", j.paused(), "error",
                    j.error()).body());
        }
        return Result.of(200, "jobs", out);
    }

    Result run(String client, String name) {
        Result refused = access.refused(client, "run_job");
        if (refused != null) {
            return refused;
        }
        JobInfo job = name == null ? null : jobs.jobs().get(name);
        if (job == null || !job.usable()) {
            return Result.error(404, "no runnable job '" + name + "'");
        }
        long run = jobs.dispatch(job.name());
        notes.note("chris", client, "message", "Ran job " + job.name() + " now", settings.pageUrl(null), "job:" + job.name());
        return Result.of(200, "run", run, "job", job.name());
    }

    /** A research question from a client (H-017): one read-only Claude run; the report comes back in the conversation. */
    Result research(String client, String question, String mode) {
        Result refused = access.refused(client, "research");
        if (refused != null) {
            return refused;
        }
        Result r = jobs.research(question, mode, client);
        if (r.status() == 200) {
            notes.note("chris", client, "message", "[research:" + mode + "] " + Texts.strip(question),
                    String.valueOf(r.get("url")), "job:research:" + r.get("run"));
        } else if (r.status() == 429) {
            notes.note("system", "inbox", "notification", r.error(), null, null);
        }
        return r;
    }

    /**
     * {@code plan_now}: makes the dinner plan for the coming week now, as the Sunday timer would. The model takes a while,
     * so the plan is made on its own thread and the answer comes at once (202); the card and the speech follow in the
     * conversation, and a failure is a card too. A week that has a plan already is answered with 200 and nothing is made.
     */
    Result planNow(String client) {
        Result refused = access.refused(client, "run_job");
        if (refused != null) {
            return refused;
        }
        PlanJob job = planJob;
        if (job == null) {
            return Result.error(503, "the dinner planner is not running");
        }
        LocalDate monday = job.comingMonday();
        if (job.hasPlan(monday)) {
            return Result.of(200, "started", false, "monday", monday.toString(),
                    "reply", "The dinner plan for " + monday + " is already made.");
        }
        Thread t = new Thread(() -> job.runMonday(monday), "meal-plan-now");
        t.setDaemon(true);
        t.start();
        return Result.of(202, "started", true, "monday", monday.toString(),
                "reply", "Making the dinner plan for " + monday + " now.");
    }
}
