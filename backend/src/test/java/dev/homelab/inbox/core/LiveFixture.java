package dev.homelab.inbox.core;

import dev.homelab.inbox.ci.CiJobs;
import dev.homelab.inbox.core.CommandRunner.Command;
import dev.homelab.inbox.core.CommandRunner.Finished;
import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.read.Settings;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** The live effects with fakes around them, for the tests of all of them: nothing here starts a process. */
final class LiveFixture {

    private LiveFixture() {}

    /** Records every command and answers with the first matching rule, else exit 0 and no output. */
    static final class FakeRunner implements CommandRunner {
        final List<Command> commands = new ArrayList<>();
        final List<String> lines = new ArrayList<>();
        Function<Command, Finished> answer = c -> new Finished(0, "", "", false);

        @Override
        public Finished run(Command c) {
            commands.add(c);
            Finished f = answer.apply(c);
            if (c.onLine() != null) {
                lines.forEach(c.onLine());
            }
            return f;
        }

        List<String> joined() {
            return commands.stream().map(c -> String.join(" ", c.args())).toList();
        }
    }

    /** The beans of the core the effects call back into: none of them is used by these tests. */
    static final class FakeLate {
        RoundFlow flow = org.mockito.Mockito.mock(RoundFlow.class);
        Router router = org.mockito.Mockito.mock(Router.class);
        BriefRounds briefRounds = org.mockito.Mockito.mock(BriefRounds.class);
        Effects.Research research = org.mockito.Mockito.mock(Effects.Research.class);
    }

    /** An in-memory memory store: what it was asked is in {@code calls}. */
    static final class FakeStore implements LiveMemory.Store {
        final List<String> calls = new ArrayList<>();
        List<java.util.Map<String, Object>> entries = new ArrayList<>();
        Path dir;

        @Override
        public void sync() {
            calls.add("sync");
        }

        @Override
        public Path file(String id) {
            return dir.resolve(id + ".md");
        }

        @Override
        public List<java.util.Map<String, Object>> entries() {
            return entries;
        }

        @Override
        public List<String> learned(List<String[]> blocks, String source, String link, String labelLower) {
            blocks.forEach(b -> calls.add("learned " + String.join("|", b) + " from " + source + " " + link));
            return List.of("1 item(s) saved to memory");
        }

        @Override
        public boolean history(Task t, String label, String labelLower, String link, String statusNl, String title,
                               String asked, String result) {
            calls.add("history " + t.id() + " " + label + " " + statusNl + " " + title);
            return true;
        }
    }

    /** Every effect in one object, as the core sees them: each call goes to the one live class that has its interface. */
    interface AllEffects extends Effects.RoundRunner, Effects.WorkingCopies, Effects.Notifier, Effects.GitHubWrites,
            Effects.TaskLog, Effects.TaskCommands, Effects.Pushes, Effects.PullRequests, Effects.Research,
            Effects.AfterEffects, Effects.MemorySteps, Effects.Repos, Effects.Sessions, Effects.JobIo, Effects.ProductRepo,
            Effects.BriefGitHub, Effects.BriefClaude, Effects.RepoProfiles, Effects.NewRepos, Effects.Diffs,
            Effects.RouteClaude, Effects.TaskHistory, Effects.PrLookup, Effects.GitHubReads, Effects.DraftClaude, CiJobs {

        /** Where the lookup runs leave their records. */
        void runs(RunRecords runs);
    }

    /** Wires the live effects as {@link LiveConfig} does. */
    static AllEffects live(CommandRunner commands, Settings conf, TaskStore store, Effects.ConversationNotes notes,
                           FakeLate late, LiveMemory.Store memoryStore) {
        String pageBase = CoreConfig.pageBase(conf);
        InboxTaskCli cli = new InboxTaskCli(commands, conf);
        ServiceGit git = new ServiceGit(commands, conf);
        Gh gh = new Gh(commands, conf);
        LiveTaskLog log = new LiveTaskLog(conf.logsDir(), ChangeBus.NONE);
        Notifications notifier = new Notifications(notes, new NtfyPush(commands, conf));
        LiveClaude claude = new LiveClaude(commands, conf, cli);
        LiveMemory memory = new LiveMemory(memoryStore, store, conf.runnerHome(), pageBase, 10, Map::of);
        ClaudeRound round = new ClaudeRound(commands, cli, store, log, new Cancellations(),
                new CoreSettings(false, 4, 3, 80, 30, 7, 2), conf);
        return all(claude, List.of(claude, log, notifier, memory, late.research, new LiveCopies(cli, git, store, conf),
                new LiveBriefs(git, gh, conf), new LiveJobIo(commands, conf, git, gh, cli),
                new LiveSessions(conf.runnerHome(), store, memory, late.research, round, late.router, late.briefRounds),
                new LiveEffects(cli, git, gh, store, new LiveSkills(git, gh, conf, store, notifier, pageBase),
                        () -> late.flow, () -> late.briefRounds)));
    }

    private static AllEffects all(LiveClaude claude, List<Object> live) {
        return (AllEffects) Proxy.newProxyInstance(LiveFixture.class.getClassLoader(), new Class<?>[] {AllEffects.class},
                (proxy, method, args) -> {
                    if (method.getDeclaringClass() == AllEffects.class) {
                        claude.runs((RunRecords) args[0]);
                        return null;
                    }
                    Object target = live.stream().filter(method.getDeclaringClass()::isInstance).findFirst().orElseThrow();
                    try {
                        return method.invoke(target, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }
}
