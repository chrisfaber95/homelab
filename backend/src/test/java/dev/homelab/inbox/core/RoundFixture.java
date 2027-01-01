package dev.homelab.inbox.core;

import dev.homelab.inbox.core.Effects.ResearchRun;
import dev.homelab.inbox.core.Effects.Result;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;

/** What the tests of a round of a task share: a clean store, scripted effects, and the round with its parts on them. */
abstract class RoundFixture {

    static final String REPORT = "ANTWOORD: ## Antwoord\nOne claim [1].\n\n## Bronnen\n[1] https://example.org/a\n\n"
            + "## Doorzocht\nprivate: tailscale acl; web: tailscale acl syntax";

    /** Scripted effects: what the push finds, the research run, the answers of homelab-inbox-task. */
    static class Script extends CoreFixture.Fakes {
        List<String> commits = new ArrayList<>();
        RuntimeException pushFails;
        Optional<ResearchRun> run = Optional.empty();
        final List<String> delivered = new ArrayList<>();
        final List<String> notes = new ArrayList<>();
        final List<String> notifications = new ArrayList<>();
        final Map<String, Result> answers = new java.util.HashMap<>();
        final List<String> prompts = new ArrayList<>();
        Outcome outcome = new Outcome("KLAAR: done", 0, null);
        String lastBody;
        int opened = 0;

        @Override
        public List<String> push(long taskId, String cache) {
            super.push(taskId, cache);
            if (pushFails != null) {
                throw pushFails;
            }
            return commits;
        }

        @Override
        public Opened open(String slug, String title, String head, String base, String body) {
            super.open(slug, title, head, base, body);
            lastBody = body;
            opened++;
            return new Opened(77, "https://github.com/" + slug + "/pull/77");
        }

        @Override
        public Optional<ResearchRun> runOf(Task task) {
            return run;
        }

        @Override
        public void deliver(Task task, String text, String link) {
            super.deliver(task, text, link);
            delivered.add(text);
        }

        @Override
        public void note(String author, String client, String kind, String text, String link, String ref) {
            super.note(author, client, kind, text, link, ref);
            notes.add(kind + "|" + text + "|" + link + "|" + ref);
        }

        @Override
        public void notify(String title, String body, String url, boolean store) {
            super.notify(title, body, url, store);
            notifications.add(title + "|" + body + "|" + store);
        }

        @Override
        public Result behind(long taskId) {
            super.behind(taskId);
            return answers.getOrDefault("behind", new Result(0, ""));
        }

        @Override
        public Result sync(long taskId) {
            super.sync(taskId);
            return answers.getOrDefault("sync", new Result(0, ""));
        }

        @Override
        public Result session(long taskId, String sessionId) {
            super.session(taskId, sessionId);
            return answers.getOrDefault("session", new Result(0, ""));
        }

        @Override
        public Result prepare(long taskId, String repo) {
            super.prepare(taskId, repo);
            return answers.getOrDefault("prepare", new Result(0, ""));
        }

        @Override
        public Map<String, String> list() {
            return Map.of("homelab", "chrisfaber95/homelab", "other", "chrisfaber95/other");
        }

        @Override
        public void writePrompt(Task task, String prompt) {
            prompts.add(prompt);
        }

        @Override
        public Outcome stream(long taskId, String mode) {
            super.stream(taskId, mode);
            return outcome;
        }
    }

    ConnectionSource db;
    TaskStore store;
    Script fx;
    CoreFixture.MutableClock clock;
    RoundFinisher finisher;
    CatchUp catchUp;
    RoundFlow flow;
    final List<String> afterRounds = new ArrayList<>();

    @BeforeEach
    void setUp() throws Exception {
        db = CoreFixture.db();
        CoreFixture.clear(db);
        clock = new CoreFixture.MutableClock("2026-11-18T10:00:00Z");
        store = new TaskStore(db, clock);
        fx = new Script();
        finisher = new RoundFinisher(store, fx, fx, fx, fx, fx, fx, fx, fx, Runnable::run, clock, "http://homelab:8105");
        catchUp = new CatchUp(fx, fx);
        Effects.MemorySteps memory = new Effects.MemorySteps() {
            @Override
            public void load() {}

            @Override
            public MemorySplit split(String text) {
                return new MemorySplit(text, List.of("block"));
            }

            @Override
            public void afterRound(long id, List<String> blocks) {
                afterRounds.add(id + ":" + blocks);
            }
        };
        flow = new RoundFlow(store, fx, memory, fx, fx, fx, catchUp, finisher, fx, fx, "http://homelab:8105");
    }

    void running(long id, String... columns) throws Exception {
        CoreFixture.insert(db, id, "homelab", "running", columns);
    }

    Task task(long id) {
        return store.get(id).orElseThrow();
    }

    void finish(long id, String text, String capped) {
        finisher.finish(id, "/cache", text, 0, capped);
    }
}
