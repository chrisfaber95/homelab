package dev.homelab.inbox.core;

import dev.homelab.inbox.core.Effects.ClaudeAnswer;
import dev.homelab.inbox.core.Effects.ProductFile;
import dev.homelab.inbox.core.Effects.SetupPr;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;

/**
 * What the tests of briefs in Java (H-026 K4) share: a clean store, one approved brief, and scripted effects. Those tests are
 * ported from the Python ones and name the Python test they cover; "new" marks behaviour of {@code briefs.py} that no Python
 * test covers. The effects are fakes: no Claude run, no GitHub call, no commit and no notification leaves a test.
 */
abstract class BriefsFixture {

    static final String BID = "H-014";
    static final String PATH = "pixel-quest/briefs/" + BID + ".md";
    static final String ROADMAP = "pixel-quest/ROADMAP.md";
    static final String BASE = "http://homelab:8105";

    static String briefFile(String status, String extra) {
        return "---\nid: " + BID + "\ntitle: First playable\nstatus: " + status + "   # draft | approved\nrepos: [homelab, other]\n"
                + extra + "---\nBody of the brief.";
    }

    /** Scripted effects: the product repo, GitHub, Claude and the notifications are all recorded, nothing is real. */
    static class Script extends CoreFixture.Fakes {
        final Map<String, String> product = new LinkedHashMap<>();
        RuntimeException productFails;
        final List<String> commits = new ArrayList<>();
        final Map<String, Map<String, String>> branches = new LinkedHashMap<>();
        List<SetupPr> setup = List.of();
        final List<String> merged = new ArrayList<>();
        final List<String> comments = new ArrayList<>();
        RuntimeException handoffMergeFails;
        ClaudeAnswer planAnswer = new ClaudeAnswer(true, "", "");
        final List<ClaudeAnswer> planAnswers = new ArrayList<>();
        ClaudeAnswer reviewAnswer = new ClaudeAnswer(true, "", "");
        final List<String> systems = new ArrayList<>();
        final List<String> prompts = new ArrayList<>();
        List<String> changed = List.of();
        final List<List<String>> diffGroups = new ArrayList<>();
        String diffText = "DIFF";
        final List<String> notifications = new ArrayList<>();
        final List<String> notes = new ArrayList<>();
        final List<String> newRepos = new ArrayList<>();
        final List<String> logs = new ArrayList<>();

        @Override
        public List<ProductFile> briefFiles() {
            super.briefFiles();
            if (productFails != null) {
                throw productFails;
            }
            return product.entrySet().stream().filter(e -> e.getKey().contains("/briefs/"))
                    .map(e -> new ProductFile(e.getKey(), e.getValue())).toList();
        }

        @Override
        public String read(String path) {
            return product.get(path);
        }

        @Override
        public void commitToMain(String path, String text, String message) {
            super.commitToMain(path, text, message);
            product.put(path, text);
            commits.add(message);
        }

        @Override
        public void pushBranch(String branch, Map<String, String> files, String message) {
            super.pushBranch(branch, files, message);
            branches.put(branch, files);
            commits.add(message);
        }

        @Override
        public List<SetupPr> setupPrs(String slug, String briefId) {
            super.setupPrs(slug, briefId);
            return setup.stream().filter(p -> p.headRepo().equals(slug) || p.headRepo().startsWith("evil")).toList();
        }

        @Override
        public void mergeSetupPr(String slug, int number, String title) {
            super.mergeSetupPr(slug, number, title);
            merged.add(slug + "#" + number);
        }

        @Override
        public void comment(String slug, int prNumber, String body) {
            super.comment(slug, prNumber, body);
            comments.add(body);
        }

        @Override
        public void mergeHandoff(String slug, int number, String title) {
            super.mergeHandoff(slug, number, title);
            if (handoffMergeFails != null) {
                throw handoffMergeFails;
            }
            merged.add("handoff " + slug + "#" + number);
        }

        @Override
        public ClaudeAnswer plan(long taskId, String system, String prompt) {
            super.plan(taskId, system, prompt);
            systems.add(system);
            prompts.add(prompt);
            return planAnswers.isEmpty() ? planAnswer : planAnswers.remove(0);
        }

        @Override
        public ClaudeAnswer review(long taskId, String system, String prompt) {
            super.review(taskId, system, prompt);
            prompts.add(prompt);
            return reviewAnswer;
        }

        @Override
        public String profiles(Map<String, String> repos, boolean ci) {
            return repos.keySet().stream().map(r -> "- " + r + " [CI: none yet]").reduce("", (a, b) -> a + b);
        }

        @Override
        public void add(String name, String slug) {
            super.add(name, slug);
            newRepos.add(name + "=" + slug);
        }

        @Override
        public List<String> changedFiles(String cache, long taskId) {
            return changed;
        }

        @Override
        public String diff(String cache, long taskId, List<String> paths) {
            diffGroups.add(paths);
            return diffText;
        }

        @Override
        public Opened open(String slug, String title, String head, String base, String body) {
            super.open(slug, title, head, base, body);
            return new Opened(9, "https://github.com/" + slug + "/pull/9");
        }

        @Override
        public Map<String, String> list() {
            return Map.of("homelab", "chrisfaber95/homelab", "other", "chrisfaber95/other");
        }

        @Override
        public void notify(String title, String body, String url, boolean store) {
            super.notify(title, body, url, store);
            notifications.add(title + "|" + body + "|" + url + "|" + store);
        }

        @Override
        public void note(String author, String client, String kind, String text, String link, String ref) {
            super.note(author, client, kind, text, link, ref);
            notes.add(kind + "|" + text + "|" + ref);
        }

        @Override
        public void line(String key, String kind, String text) {
            super.line(key, kind, text);
            logs.add(key + " " + text);
        }
    }

    ConnectionSource db;
    TaskStore store;
    Script fx;
    Briefs briefs;
    BriefRounds rounds;
    Cancellations cancellations;
    CoreFixture.MutableClock clock;

    @BeforeEach
    void setUp() throws Exception {
        db = CoreFixture.db();
        CoreFixture.clear(db);
        clock = new CoreFixture.MutableClock("2026-11-18T10:00:00Z");
        store = new TaskStore(db, clock);
        fx = new Script();
        fx.product.put(PATH, briefFile("approved", ""));
        briefs = new Briefs(store, new Briefs.Outside(fx, fx, fx, fx), fx, Briefs.Settings.defaults(), clock);
        cancellations = new Cancellations();
        rounds = rounds(store, briefs, fx, cancellations);
    }

    static BriefRounds rounds(TaskStore store, Briefs briefs, ShadowEffects fx, Cancellations cancellations) {
        return new BriefRounds(store, briefs, new BriefRounds.Outside(fx, fx, fx, fx, fx, fx),
                new Telling(fx, fx, fx, BASE), cancellations);
    }

    Task task(long id) {
        return store.get(id).orElseThrow();
    }

    long build(String status, String ended, String... more) throws Exception {
        long id = store.newBuild(BID, "Build", false, null);
        store.update(id, TaskStore.fields("status", status, "ended", ended));
        return id;
    }

    long child(long parent, String status, String ended) throws Exception {
        long id = store.newChild("homelab", "task", parent, null, "planned", BID, "[\"c\"]");
        store.update(id, TaskStore.fields("status", status, "ended", ended));
        return id;
    }

    static final String T = "2026-11-06T21:00:00+00:00";

    long planTask(String... columns) throws Exception {
        long id = 7;
        String[] cols = new String[columns.length + 2];
        cols[0] = "brief";
        cols[1] = BID;
        System.arraycopy(columns, 0, cols, 2, columns.length);
        CoreFixture.insert(db, id, "brief", "queued", cols);
        return id;
    }

    static String plan(String json) {
        return "```plan\n" + json + "\n```";
    }

    static final String TWO_TASKS = "{\"tasks\":[{\"id\":\"a\",\"repo\":\"homelab\",\"text\":\"first\",\"criteria\":[\"c1\"]},"
            + "{\"id\":\"b\",\"repo\":\"other\",\"text\":\"second\",\"criteria\":[\"c2\",\"c3\"],\"after\":\"a\"}],"
            + "\"manual\":[\"check on the hardware\"]}";
}
