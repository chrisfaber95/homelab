package dev.homelab.inbox.core;

import dev.homelab.inbox.conversation.ConversationDb;
import dev.homelab.inbox.core.Effects.ConversationNotes;
import dev.homelab.inbox.core.Effects.AfterEffects;
import dev.homelab.inbox.core.Effects.MemorySteps;
import dev.homelab.inbox.core.Effects.Notifier;
import dev.homelab.inbox.core.Effects.PullRequests;
import dev.homelab.inbox.core.Effects.Pushes;
import dev.homelab.inbox.core.Effects.Repos;
import dev.homelab.inbox.core.Effects.Research;
import dev.homelab.inbox.core.Effects.Sessions;
import dev.homelab.inbox.core.Effects.TaskCommands;
import dev.homelab.inbox.core.Effects.JobIo;
import dev.homelab.inbox.read.Jobs;
import dev.homelab.inbox.core.Effects.RoundRunner;
import dev.homelab.inbox.core.Effects.TaskLog;
import dev.homelab.inbox.core.Effects.WorkingCopies;
import dev.homelab.inbox.limit.ClaudeLimit;
import dev.homelab.inbox.limit.LimitReports;
import dev.homelab.inbox.limit.LimitWatch;
import dev.homelab.inbox.read.Settings;
import java.time.Clock;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Wires the inbox core (H-026 K1): the effects are {@link ShadowEffects} unless {@code core.effects=live} (the box) wires
 * the real ones ({@link LiveConfig}), and the scheduler loop ({@link SchedulerLoop}) exists only when
 * {@code core.scheduler.enabled=true}. Nothing here opens a database connection at start.
 */
@Configuration
class CoreConfig {

    /**
     * core.effects chooses the Effects wired in: shadow (default) or live; anything else is a configuration error. Checked
     * before any bean is made, so the error is this one whatever bean the container happens to create first.
     */
    @Bean
    static org.springframework.beans.factory.config.BeanFactoryPostProcessor effectsValueCheck() {
        return beanFactory -> {
            String effects = beanFactory.resolveEmbeddedValue("${core.effects:shadow}");
            if (!"shadow".equals(effects) && !"live".equals(effects)) {
                throw new IllegalStateException("core.effects must be shadow or live, not '" + effects + "'");
            }
        };
    }

    @Bean
    CoreSettings coreSettings(Settings conf, @Value("${core.scheduler.enabled:false}") boolean enabled) {
        return new CoreSettings(enabled, conf.confInt("MAX_RUNNING", 4), conf.confInt("MAX_PER_REPO", 3),
                conf.confInt("MAX_TURNS", 80), conf.confInt("MAX_MINUTES", 30), conf.confInt("CAPPED_KEEP_DAYS", 7), 2);
    }

    /** One implementation of every effect interface for tests and staging, so shadow and real are never mixed. */
    @Bean
    @ConditionalOnProperty(name = "core.effects", havingValue = "shadow", matchIfMissing = true)
    @ConditionalOnMissingBean(RoundRunner.class)
    ShadowEffects shadowEffects() {
        return new ShadowEffects();
    }

    @Bean
    @ConditionalOnMissingBean(CommandRunner.class)
    CommandRunner commandRunner(LimitReports limit) {
        return new LimitWatch(new ProcessCommandRunner(), limit);
    }

    /** kitt's run records (H-040, docs/kitt-runs.md): files under {@code <runner home>/kitt-runs}. */
    @Bean
    RunRecords runRecords(Settings conf, Clock clock) {
        java.nio.file.Path claudeHome = java.nio.file.Path.of(conf.conf("KITT_ASSIST_HOME", "/home/claude"));
        RunRecords runs = new RunRecords(conf.runnerHome().resolve("kitt-runs"), clock, session -> {
            if (!session.matches("[0-9a-f-]{36}")) {
                return false;
            }
            try (var dirs = java.nio.file.Files.newDirectoryStream(claudeHome.resolve(".claude").resolve("projects"))) {
                for (java.nio.file.Path d : dirs) {
                    if (java.nio.file.Files.isRegularFile(d.resolve(session + ".jsonl"))) {
                        return true;
                    }
                }
            } catch (java.io.IOException | RuntimeException e) {
                // not readable from here: no transcript is claimed
            }
            return false;
        });
        runs.failInterrupted();
        return runs;
    }

    @Bean
    TaskStore taskStore(ConversationDb db, Clock clock, dev.homelab.inbox.push.ChangeBus changes) {
        TaskStore store = new TaskStore(db::open, clock);
        store.changes(changes);
        return store;
    }

    @Bean
    Telling telling(Notifier notifier, ConversationNotes notes, TaskLog log, Settings conf) {
        return new Telling(notifier, notes, log, pageBase(conf));
    }

    @Bean
    Cancellations cancellations() {
        return new Cancellations();
    }

    @Bean(destroyMethod = "shutdown")
    java.util.concurrent.ExecutorService coreExecutor() {
        return Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "core-round");
            t.setDaemon(true);
            return t;
        });
    }

    @Bean
    CoreRuntime coreRuntime(Cancellations cancellations, java.util.concurrent.ExecutorService coreExecutor, Clock clock,
                            Settings conf) {
        return new CoreRuntime(cancellations, coreExecutor, clock, pageBase(conf));
    }

    @Bean
    Scheduler scheduler(TaskStore store, CoreSettings settings, RoundRunner runner, TaskLog log,
                        java.util.concurrent.ExecutorService coreExecutor, ClaudeLimit limit) {
        return new Scheduler(store, settings, runner, log, (Executor) coreExecutor, () -> limit.now().reached());
    }

    @Bean
    Recovery recovery(TaskStore store, CoreSettings settings, RoundRunner runner, TaskLog log) {
        return new Recovery(store, settings, runner, log);
    }

    @Bean
    TaskActions taskActions(TaskStore store, RoundRunner runner, WorkingCopies copies, FollowupChain followups,
                            Telling telling, Cancellations cancellations,
                            java.util.concurrent.ExecutorService coreExecutor) {
        return new TaskActions(store, runner, copies, followups, telling, cancellations, coreExecutor);
    }

    @Bean
    CappedSweep cappedSweep(TaskStore store, CoreSettings settings, WorkingCopies copies, TaskLog log, Clock clock) {
        return new CappedSweep(store, settings, copies, log, clock);
    }

    /** The follow-up chain and the router (K3). */
    @Bean
    FollowupChain followupChain(TaskStore store, CoreSettings settings, WorkingCopies copies, TaskLog log,
                                Notifier notifier, Effects.TaskHistory history, Settings conf) {
        return new FollowupChain(store, settings, copies, log, notifier, history, pageBase(conf));
    }

    @Bean
    Router router(TaskStore store, Repos repos, Effects.RepoProfiles profiles, Effects.RouteClaude claude,
                  Telling telling, Cancellations cancellations, Settings conf) {
        return new Router(store, repos, profiles, claude, telling, cancellations, conf.confInt("ROUTE_MAX_CHILDREN", 3));
    }

    @Bean
    JobSettings jobSettings(Settings conf, CoreSettings core) {
        return new JobSettings(conf.confInt("JOB_CLAUDE_CAP", 10), conf.confInt("RESEARCH_QUICK_MINUTES", 6),
                conf.confInt("RESEARCH_QUICK_TURNS", 25), core.maxMinutes(), core.maxTurns(), JobSettings.LOCAL_MAX_CHARS,
                conf.tz());
    }

    @Bean
    JobRuns jobRuns(ConversationDb db, dev.homelab.inbox.push.ChangeBus changes) {
        JobRuns runs = new JobRuns(db::open);
        runs.changes(changes);
        return runs;
    }

    /** Jobs and research (K6). */
    @Bean
    JobEngine jobEngine(JobRuns runs, TaskStore store, CoreSettings core, JobSettings settings, Jobs jobs,
                        JobEngine.Outside outside, Clock clock, java.util.concurrent.ExecutorService coreExecutor,
                        Settings conf) {
        return new JobEngine(runs, store, core, settings, jobs::load, outside,
                new CoreRuntime(new Cancellations(), coreExecutor, clock, pageBase(conf)));
    }

    @Bean
    InterruptedRuns interruptedRuns(JobRuns runs, JobEngine.Outside outside, Settings conf) {
        return new InterruptedRuns(runs, outside, pageBase(conf));
    }

    @Bean
    JobEngine.Outside jobEffects(JobIo io, Notifier notifier, TaskLog log, ConversationNotes notes) {
        return new JobEngine.Outside(io, notifier, log, notes);
    }

    @Bean
    Drafts drafts(JobRuns runs, TaskStore store, Jobs jobs, JobSettings settings, Effects.DraftClaude claude,
                  java.util.concurrent.ExecutorService coreExecutor) {
        return new Drafts(runs, store, jobs, settings, claude, coreExecutor);
    }

    @Bean
    AgentCatalogue agentCatalogue(Settings conf, Jobs jobs, JobRuns runs, TaskStore store) {
        return new AgentCatalogue(conf.skillsDir().resolveSibling("agents"), jobs, runs, store);
    }

    @Bean
    JobPages jobPages(JobEngine engine, JobRuns runs, JobSettings settings, Jobs jobs, AgentCatalogue catalogue, Clock clock) {
        return new JobPages(engine, runs, settings, jobs::load, catalogue, jobs, clock);
    }

    @Bean
    CatchUp catchUp(TaskCommands commands, TaskLog log) {
        return new CatchUp(commands, log);
    }

    @Bean
    TaskPr taskPr(TaskStore store, Repos repos, Pushes pushes, PullRequests pullRequests, Research research) {
        return new TaskPr(store, repos, pushes, pullRequests, research);
    }

    @Bean
    RoundFinisher roundFinisher(TaskStore store, WorkingCopies copies, Research research, TaskPr taskPr,
                                AfterEffects after, Telling telling, CoreRuntime runtime) {
        return new RoundFinisher(store, copies, research, taskPr, after, telling, runtime);
    }

    @Bean
    RoundFlow roundFlow(TaskStore store, Repos repos, TaskCommands commands, WorkingCopies copies, Sessions sessions,
                        MemorySteps memory, CatchUp catchUp, RoundFinisher finisher, Telling telling) {
        return new RoundFlow(store, new RoundFlow.Outside(repos, commands, copies, sessions, memory), catchUp, finisher,
                telling);
    }

    @Bean
    Briefs briefs(TaskStore store, Effects.ProductRepo product, Effects.BriefGitHub github, Repos repos,
                  Effects.NewRepos newRepos, TaskLog log, Clock clock, Settings conf,
                  dev.homelab.inbox.push.ChangeBus changes) {
        Briefs.Settings s = new Briefs.Settings(conf.conf("PRODUCT_REPO", "chrisfaber95/product"),
                conf.conf("OWNER_GITHUB", "chrisfaber95"), conf.confInt("PLAN_MAX_TASKS", 6),
                conf.confInt("MAX_TURNS", 80), conf.confInt("MAX_MINUTES", 30), conf.confInt("REVIEW_MAX_DIFF", 60000),
                conf.confInt("REVIEW_REWORK_ROUNDS", 1));
        Briefs briefs = new Briefs(store, new Briefs.Outside(product, github, repos, newRepos), log, s, clock);
        briefs.changes(changes);
        return briefs;
    }

    /** Planner, reviewer and handoff of the briefs. */
    @Bean
    BriefRounds briefRounds(TaskStore store, Briefs briefs, Repos repos, Effects.RepoProfiles profiles,
                            Effects.BriefClaude claude, Effects.Diffs diffs, Effects.BriefGitHub github,
                            PullRequests pullRequests, Telling telling, Cancellations cancellations) {
        return new BriefRounds(store, briefs,
                new BriefRounds.Outside(repos, profiles, claude, diffs, github, pullRequests), telling, cancellations);
    }

    @Bean
    CiRepair ciRepair(TaskStore store, Effects.GitHubReads reads, dev.homelab.inbox.ci.CiJobs ci, TaskLog log,
                      ClaudeLimit limit, Settings conf) {
        return new CiRepair(store, reads, ci, log, () -> limit.now().reached(),
                conf.confInt("CI_REPAIR_ROUNDS", 2));
    }

    @Bean
    AutoMerge autoMerge(TaskStore store, Effects.GitHubReads reads, Effects.GitHubWrites writes, CiRepair repair,
                        Repos repos, Research research, Telling telling, Clock clock) {
        return new AutoMerge(store, new AutoMerge.GitHub(reads, writes), repair, repos, research, telling, clock);
    }

    @Bean
    MainConflicts mainConflicts(TaskStore store, Repos repos, TaskCommands commands, Pushes pushes, Telling telling,
                                Settings conf) {
        return new MainConflicts(store, repos, commands, pushes, telling, conf.confInt("CONFLICT_ROUNDS", 2));
    }

    @Bean
    GitHubPoller gitHubPoller(TaskStore store, CoreSettings settings, Effects.GitHubReads reads, Repos repos,
                              WorkingCopies copies, Effects.TaskHistory history, FollowupChain followups,
                              MainConflicts conflicts, AutoMerge autoMerge, Settings conf) {
        String owner = System.getenv("OWNER_LOGIN") != null ? System.getenv("OWNER_LOGIN")
                : conf.conf("OWNER_GITHUB", "chrisfaber95");
        return new GitHubPoller(store, settings, owner, new GitHubPoller.Outside(reads, repos, copies, history), followups,
                conflicts, autoMerge);
    }

    /** The data of the task pages (H-028 W2a): read through the store, the follow-up chain and the briefs. */
    @Bean
    TaskPages taskPages(TaskStore store, FollowupChain chain, Briefs briefs, Settings conf, CoreSettings settings, Jobs jobs,
                        tools.jackson.databind.json.JsonMapper json) {
        return new TaskPages(store, chain, briefs, new TaskLogs(conf, json), name -> {
            Jobs.Job job = jobs.load().get(name);
            return job == null ? null : job.kind();
        }, settings, conf.tz().toString());
    }

    @Bean
    TaskPageActions taskPageActions(TaskStore store, TaskActions actions, FollowupChain chain, Telling telling) {
        return new TaskPageActions(store, actions, chain, telling);
    }

    /** The data of the Briefs pages (H-028 W2c). */
    @Bean
    BriefPages briefPages(Briefs briefs, TaskStore store, Settings conf) {
        return new BriefPages(briefs, store, conf.tz().toString(), TaskActions.STATUS_NL::get);
    }

    static String pageBase(Settings conf) {
        return "http://" + conf.conf("TAILNET_NAME", "homelab") + ":" + conf.conf("INBOX_PORT", "8105");
    }
}
