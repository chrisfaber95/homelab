package dev.homelab.inbox.core;

import dev.homelab.inbox.conversation.ConversationStore;
import dev.homelab.inbox.memory.MemoryRepo;
import dev.homelab.inbox.memory.MemoryWriter;
import dev.homelab.inbox.push.ChangeBus;
import dev.homelab.inbox.read.Jobs;
import dev.homelab.inbox.read.MemoryReader;
import dev.homelab.inbox.read.Settings;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The real effects, only with {@code core.effects=live}: one bean per interface of {@link Effects}. */
@Configuration
@ConditionalOnProperty(name = "core.effects", havingValue = "live")
class LiveConfig {

    @Bean
    InboxTaskCli inboxTaskCli(CommandRunner commands, Settings conf) {
        return new InboxTaskCli(commands, conf);
    }

    /** One instance: its locks keep parallel tasks out of each other's copy of a repo. */
    @Bean
    ServiceGit serviceGit(CommandRunner commands, Settings conf) {
        return new ServiceGit(commands, conf);
    }

    @Bean
    Gh gh(CommandRunner commands, Settings conf) {
        return new Gh(commands, conf);
    }

    @Bean
    LiveEffects liveEffects(InboxTaskCli cli, ServiceGit git, Gh gh, TaskStore store, LiveSkills skills,
                            ObjectProvider<RoundFlow> flow, ObjectProvider<BriefRounds> briefRounds) {
        return new LiveEffects(cli, git, gh, store, skills, flow::getObject, briefRounds::getObject);
    }

    @Bean
    LiveCopies liveCopies(InboxTaskCli cli, ServiceGit git, TaskStore store, Settings conf) {
        return new LiveCopies(cli, git, store, conf);
    }

    @Bean
    LiveTaskLog liveTaskLog(Settings conf, ChangeBus changes) {
        return new LiveTaskLog(conf.logsDir(), changes);
    }

    @Bean
    Effects.ConversationNotes conversationNotes(ConversationStore conversation) {
        return (author, client, kind, text, link, ref) -> conversation.append(author, client, kind, text, link, ref);
    }

    @Bean
    Notifications notifications(Effects.ConversationNotes notes, CommandRunner commands, Settings conf) {
        return new Notifications(notes, new NtfyPush(commands, conf));
    }

    @Bean
    LiveSkills liveSkills(ServiceGit git, Gh gh, Settings conf, TaskStore store, Notifications notifier) {
        return new LiveSkills(git, gh, conf, store, notifier, CoreConfig.pageBase(conf));
    }

    @Bean
    LiveBriefs liveBriefs(ServiceGit git, Gh gh, Settings conf) {
        return new LiveBriefs(git, gh, conf);
    }

    @Bean
    LiveJobIo liveJobIo(CommandRunner commands, Settings conf, ServiceGit git, Gh gh, InboxTaskCli cli) {
        return new LiveJobIo(commands, conf, git, gh, cli);
    }

    @Bean
    LiveClaude liveClaude(CommandRunner commands, Settings conf, InboxTaskCli cli, RunRecords runs) {
        LiveClaude claude = new LiveClaude(commands, conf, cli);
        claude.runs(runs);
        return claude;
    }

    @Bean
    LiveMemory liveMemory(MemoryRepo repo, MemoryWriter writer, MemoryReader reader, TaskStore store, Settings conf,
                          Jobs jobs) {
        return new LiveMemory(new MemoryDoor(repo, writer, reader), store, conf.runnerHome(), CoreConfig.pageBase(conf),
                conf.confInt("MEMORY_RECENT", 10), jobs::load);
    }

    @Bean
    JobResearch jobResearch(JobEngine engine, Jobs jobs) {
        return new JobResearch(engine, jobs::load);
    }

    @Bean
    ClaudeRound claudeRound(CommandRunner commands, InboxTaskCli cli, TaskStore store, LiveTaskLog log,
                            Cancellations cancellations, CoreSettings core, Settings conf) {
        return new ClaudeRound(commands, cli, store, log, cancellations, core, conf);
    }

    @Bean
    LiveSessions liveSessions(Settings conf, TaskStore store, LiveMemory memory, JobResearch research, ClaudeRound round,
                              Router router, BriefRounds planner) {
        return new LiveSessions(conf.runnerHome(), store, memory, research, round, router, planner);
    }
}
