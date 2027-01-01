package dev.homelab.inbox.core;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * The job routes over real HTTP behind the front door (H-028 W3a): the Java counterpart of the job parts of
 * {@code tests/test_inbox_jobs.py}, {@code tests/test_inbox_jobs_api.py}, {@code tests/test_inbox_job_pages_api.py} and
 * {@code tests/test_inbox_routes.py}. The shadow effects are wired, so no Claude run, task or notification starts.
 */
class JobControllerTest extends JobRoutesFixture {

    // ---- GET /api/jobs-page

    @Test
    void apiJobsPageListsTheJobs() throws Exception {
        JsonNode d = ok("/api/jobs-page");
        java.util.Set<String> names = new java.util.TreeSet<>();
        d.get("jobs").forEach(j -> names.add(j.get("name").asString()));
        assertThat(names).contains("pulse", "broken");
        assertThat(d.has("drafts")).isTrue();
        assertThat(d.has("runs")).isTrue();
    }

    // ---- GET /api/job/{name}

    @Test
    void apiJobGivesTheJobWithItsFileAndFacts() throws Exception {
        long run = run("ok", "box-report", null);
        JsonNode d = ok("/api/job/pulse");
        assertThat(d.get("name").asString()).isEqualTo("pulse");
        assertThat(d.get("text").asString()).isEqualTo(VALID);
        assertThat(d.get("paused").asBoolean()).isFalse();
        assertThat(d.get("error").isNull()).isTrue();
        assertThat(d.get("facts").isObject()).isTrue();
        assertThat(d.get("runs").get(0).get("id").asLong()).isEqualTo(run);
        assertThat(d.get("refresh").asBoolean()).isFalse();
    }

    @Test
    void apiJobOfABrokenFileSaysWhatIsWrong() throws Exception {
        JsonNode d = ok("/api/job/broken");
        assertThat(d.get("error").asString()).isNotEmpty();
        assertThat(d.get("facts").isNull()).isTrue();
        assertThat(d.get("text").asString()).isEqualTo("geen kop");
    }

    @Test
    void apiJobUnknownIs404WithAJsonError() throws Exception {
        for (String name : List.of("nope", "Pulse")) {
            Reply r = get("/api/job/" + name);
            assertThat(r.status()).as(name).isEqualTo(404);
            assertThat(r.header("Content-Type")).isEqualTo(JSON_UTF8);
            assertThat(json.readTree(r.body()).get("error").asString()).isEqualTo("Not found.");
        }
    }

    // ---- GET /jobs, /job/{name}

    @Test
    void theJobPagesComeFromTheFrontendBuild() throws Exception {
        assertThat(get("/jobs").status()).isEqualTo(503); // no frontend build in this test
        assertThat(get("/job/pulse").status()).isEqualTo(503);
        Path dist = DIR.resolve("frontend/dist");
        Files.createDirectories(dist);
        Files.writeString(dist.resolve("index.html"), "<!doctype html>spa");
        assertThat(get("/jobs").body()).isEqualTo("<!doctype html>spa");
        assertThat(get("/job/pulse").body()).isEqualTo("<!doctype html>spa");
        assertThat(get("/job/pulse?x=1").status()).isEqualTo(200);
        assertThat(get("/job/research").status()).isEqualTo(200); // the research page, as no job has that name
        assertNotFoundPage(get("/job/nope"), "/job/nope");
    }

    // ---- POST /jobs/draft

    @Test
    void aDescriptionStartsADraftAndRedirectsToIt() throws Exception {
        Reply r = post("/jobs/draft", form("text", "  een box report \r\n elke dag  "));
        assertThat(r.status()).isEqualTo(303);
        long id = Long.parseLong(r.header("Location").substring("/draft/".length()));
        assertThat(scalar("SELECT request FROM drafts WHERE id=?", id)).isEqualTo("een box report \n elke dag");
        assertThat(scalar("SELECT base FROM drafts WHERE id=?", id)).isNull();
        // In shadow Claude does not run: the draft ends as failed, with a reason.
        long until = System.currentTimeMillis() + 5000;
        while (!"failed".equals(scalar("SELECT status FROM drafts WHERE id=?", id)) && System.currentTimeMillis() < until) {
            Thread.sleep(50);
        }
        assertThat(scalar("SELECT status FROM drafts WHERE id=?", id)).isEqualTo("failed");
        assertThat(scalar("SELECT error FROM drafts WHERE id=?", id)).contains("shadow");
        assertThat(effects.calls()).contains("draftClaude " + id);
    }

    @Test
    void aDraftRequestIsCutAt4000Characters() throws Exception {
        Reply r = post("/jobs/draft", form("text", "x".repeat(5000)));
        long id = Long.parseLong(r.header("Location").substring("/draft/".length()));
        assertThat(scalar("SELECT length(request) FROM drafts WHERE id=?", id)).isEqualTo("4000");
    }

    @Test
    void aDraftWithoutATextIsThe404Page() throws Exception {
        assertNotFoundPage(post("/jobs/draft", "text=+++"), "blank text");
        assertNotFoundPage(post("/jobs/draft", ""), "no text");
        assertNotFoundPage(post("/jobs/other", form("text", "x")), "/jobs/other");
        assertNotFoundPage(post("/jobs/draft?x=1", form("text", "x")), "with a query");
        assertThat(scalar("SELECT count(*) FROM drafts")).isEqualTo("0");
    }

    // ---- POST /job/{name}/run

    @Test
    void runNowQueuesAManualRunAndRedirectsToTheJob() throws Exception {
        assertRedirect(post("/job/pulse/run", ""), "/job/pulse");
        assertThat(scalar("SELECT count(*) FROM job_runs WHERE job='pulse' AND manual=1")).isEqualTo("1");
    }

    @Test
    void runNowOfABrokenJobDoesNothing() throws Exception {
        assertRedirect(post("/job/broken/run", ""), "/job/broken");
        assertThat(scalar("SELECT count(*) FROM job_runs")).isEqualTo("0");
    }

    // ---- POST /job/{name}/(pause|resume)

    @Test
    void pausingAndResumingGoThroughTheJobStore() throws Exception {
        assertRedirect(post("/job/pulse/pause", ""), "/job/pulse");
        assertRedirect(post("/job/pulse/resume", ""), "/job/pulse");
        assertThat(SAVED).hasSize(2);
        assertThat(SAVED.get(0)).startsWith("pause pulse|jobs: pulse paused (confirmed on the page from ");
        assertThat(SAVED.get(1)).startsWith("resume pulse|jobs: pulse resumed (confirmed on the page from ");
    }

    @Test
    void pausingABrokenJobDoesNothing() throws Exception {
        assertRedirect(post("/job/broken/pause", ""), "/job/broken");
        assertThat(SAVED).isEmpty();
    }

    // ---- POST /job/{name}/save and /delete

    @Test
    void savingAnEditedFileGoesThroughTheJobStore() throws Exception {
        String edited = VALID.replace("Vat het samen.", "Vat het kort samen.");
        assertRedirect(post("/job/pulse/save", form("text", edited.replace("\n", "\r\n") + "\r\n")), "/job/pulse");
        assertThat(SAVED).hasSize(1);
        assertThat(SAVED.get(0)).startsWith("save pulse|" + edited + "|jobs: pulse edited (confirmed on the page from ");
    }

    @Test
    void savingWithoutATextChangesNothing() throws Exception {
        assertRedirect(post("/job/pulse/save", "text="), "/job/pulse");
        assertThat(SAVED).isEmpty();
    }

    @Test
    void deletingRemovesTheJobAndRedirectsToJobs() throws Exception {
        assertRedirect(post("/job/pulse/delete", ""), "/jobs");
        assertThat(SAVED).hasSize(1);
        assertThat(SAVED.get(0)).startsWith("save pulse|-|jobs: pulse deleted (confirmed on the page from ");
    }

    @Test
    void aRefusedWriteIs400WithTheReason() throws Exception {
        saveFails = new dev.homelab.inbox.jobs.JobsWriter.Refused(400, "the name may only have lowercase letters, digits and dashes");
        for (String path : List.of("/job/pulse/save", "/job/pulse/pause", "/job/pulse/delete")) {
            Reply r = post(path, form("text", VALID));
            assertThat(r.status()).as(path).isEqualTo(400);
            assertThat(r.header("Content-Type")).as(path).isEqualTo(JSON_UTF8);
            assertThat(json.readTree(r.body()).get("error").asString()).as(path)
                    .isEqualTo("the name may only have lowercase letters, digits and dashes");
        }
    }

    // ---- POST /job/{name}/change

    @Test
    void changeStartsADraftOfTheJobAndRedirectsToIt() throws Exception {
        Reply r = post("/job/pulse/change", form("text", "elke middag"));
        assertThat(r.status()).isEqualTo(303);
        long id = Long.parseLong(r.header("Location").substring("/draft/".length()));
        assertThat(scalar("SELECT base FROM drafts WHERE id=?", id)).isEqualTo("pulse");
        assertThat(scalar("SELECT request FROM drafts WHERE id=?", id)).isEqualTo("elke middag");
        assertRedirect(post("/job/pulse/change", "text="), "/job/pulse");
    }

    // ---- unknown job

    @Test
    void anUnknownJobOrAQueryStringIsThe404Page() throws Exception {
        for (String path : List.of("/job/nope/run", "/job/nope/delete", "/job/pulse/run?x=1")) {
            assertNotFoundPage(post(path, ""), path);
        }
        assertThat(scalar("SELECT count(*) FROM job_runs")).isEqualTo("0");
        assertThat(SAVED).isEmpty();
    }

    // ---- CSRF: every mutating job route is behind the front door

    /** A POST without the token is a 403 and does nothing. */
    @Test
    void everyMutatingJobRouteRefusesARequestWithoutAToken() throws Exception {
        List<String> paths = List.of("/jobs/draft", "/job/pulse/run", "/job/pulse/pause", "/job/pulse/resume",
                "/job/pulse/save", "/job/pulse/delete", "/job/pulse/change");
        for (String path : paths) {
            Reply none = send("POST", path, "text=x", true, false);
            assertThat(none.status()).as(path).isEqualTo(403);
            assertThat(none.body()).as(path).contains("Expired form; reload the page.");
            assertThat(send("POST", path, "csrf=0000&text=x", true, false).status()).as(path + " wrong token").isEqualTo(403);
            Reply origin = send("POST", path, "text=x", false, true);
            assertThat(origin.status()).as(path + " origin").isEqualTo(403);
            assertThat(origin.body()).as(path).contains("Wrong origin.");
        }
        assertThat(scalar("SELECT count(*) FROM drafts")).isEqualTo("0");
        assertThat(scalar("SELECT count(*) FROM job_runs")).isEqualTo("0");
        assertThat(SAVED).isEmpty();
    }
}
