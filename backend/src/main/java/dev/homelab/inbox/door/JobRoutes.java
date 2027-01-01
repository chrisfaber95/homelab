package dev.homelab.inbox.door;

import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.door.Ports.JobInfo;
import dev.homelab.inbox.door.Ports.JobsPort;
import dev.homelab.inbox.door.Ports.Unavailable;
import java.util.List;

/** The Jobs tab of kitt: the cards, and run now, pause and resume. Creating, editing and deleting a job are not offered. */
class JobRoutes implements DoorArea {

    private final KittAccess access;
    private final ChatActions chat;
    private final ConversationNotes notes;
    private final JobsPort jobs;
    private final JobCards cards;

    JobRoutes(KittAccess access, DoorTalk talk, JobsPort jobs, JobCards cards) {
        this.access = access;
        this.chat = talk.chat();
        this.notes = talk.notes();
        this.jobs = jobs;
        this.cards = cards;
    }

    @Override
    public List<Route<Call.Handler>> routes() {
        return List.of(
                Route.get("/api/jobs", c -> list()),
                Route.post("/api/jobs/{name}/{action}", c -> act(c.part(0), c.part(1)), "[a-z0-9-]+", "run|pause|resume"));
    }

    Result list() {
        return access.with("read", () -> Result.of(200, "jobs", cards.all()).body());
    }

    private Result act(String name, String action) {
        JobInfo job = jobs.jobs().get(name);
        if (job == null || !job.usable()) {
            return Result.error(404, "no usable job '" + name + "'");
        }
        if (action.equals("run")) {
            return chat.runJob(KittAccess.CLIENT, name);
        }
        Result refused = access.need("run_job");
        if (refused != null) {
            return refused;
        }
        boolean pause = action.equals("pause");
        try {
            jobs.pause(name, pause, "jobs: " + name + " " + (pause ? "paused" : "resumed") + " (from kitt)");
        } catch (Unavailable e) {
            return Result.error(502, e.getMessage());
        } catch (IllegalArgumentException e) {
            return Result.error(400, e.getMessage());
        }
        notes.note("chris", KittAccess.CLIENT, "message", (pause ? "Paused" : "Resumed") + " job " + name, null, "job:" + name);
        return Result.of(200, "job", name, "paused", pause);
    }
}
