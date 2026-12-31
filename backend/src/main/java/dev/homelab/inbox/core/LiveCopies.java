package dev.homelab.inbox.core;

import dev.homelab.inbox.read.Settings;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** The working copies of the task account and the way their commits get to {@code inbox/<id>} on GitHub. */
final class LiveCopies implements Effects.WorkingCopies, Effects.TaskCommands, Effects.Pushes {

    private static final Pattern COMMIT_LINE = Pattern.compile("^[0-9a-f]{7,} .*");

    private final InboxTaskCli cli;
    private final ServiceGit git;
    private final TaskStore store;
    private final Settings conf;

    LiveCopies(InboxTaskCli cli, ServiceGit git, TaskStore store, Settings conf) {
        this.cli = cli;
        this.git = git;
        this.store = store;
        this.conf = conf;
    }

    @Override
    public boolean has(long taskId) {
        return cli.run("has", taskId).code() == 0;
    }

    @Override
    public void cleanup(long taskId) {
        cli.run("cleanup", taskId);
    }

    @Override
    public boolean pushed(Task task) {
        try {
            git.git(conf.runnerHome().resolve("repos").resolve(task.repo()), "rev-parse", "--verify", "--quiet",
                    "refs/inbox/" + task.id());
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }

    @Override
    public Effects.Result prepare(long taskId, String repo) {
        return locked(repo, "prepare", taskId, repo);
    }

    @Override
    public Effects.Result session(long taskId, String sessionId) {
        return cli.run("session", taskId, sessionId);
    }

    @Override
    public Effects.Result behind(long taskId) {
        return cli.run("behind", taskId);
    }

    @Override
    public Effects.Result sync(long taskId) {
        return locked(String.valueOf(store.get(taskId).map(Task::repo).orElse("")), "sync", taskId);
    }

    private Effects.Result locked(String repo, Object... args) {
        var lock = git.lock(repo);
        lock.lock();
        try {
            return cli.run(args);
        } finally {
            lock.unlock();
        }
    }

    /** {@code rounds.push_branch}: the commits of the task (a bundle, data only) into the service's copy, then to inbox/id. */
    @Override
    public List<String> push(long taskId, String cache) {
        Effects.Result bundled = cli.run("bundle", taskId);
        if (bundled.code() == 3) {
            return List.of();
        }
        if (bundled.code() != 0) {
            String o = bundled.out();
            throw new IllegalStateException("bundle failed: " + (o.length() > 300 ? o.substring(o.length() - 300) : o));
        }
        Path dir = Path.of(cache);
        var lock = git.lock(dir.getFileName().toString());
        lock.lock();
        try {
            pushBundle(taskId, dir, cli.bundle(taskId).toString());
        } finally {
            lock.unlock();
        }
        return bundled.out().lines().filter(l -> COMMIT_LINE.matcher(l).matches()).toList();
    }

    private void pushBundle(long taskId, Path dir, String bundle) {
        String ref = "refs/heads/inbox/" + taskId;
        git.git(dir, "bundle", "verify", bundle);
        String[] heads = git.git(dir, "bundle", "list-heads", bundle).strip().split("\\s+");
        List<String> refs = new ArrayList<>();
        for (int i = 1; i < heads.length; i += 2) {
            refs.add(heads[i]);
        }
        if (!refs.equals(List.of(ref))) {
            throw new IllegalStateException("the bundle holds something other than " + ref + ": " + refs);
        }
        git.git(dir, "fetch", "--quiet", "--force", bundle, ref + ":refs/inbox/" + taskId);
        // Only to inbox/<id>, never to main: the destination is fixed here.
        git.git(dir, "push", "--quiet", "--force", "origin", "refs/inbox/" + taskId + ":" + ref);
    }
}
