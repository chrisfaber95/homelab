package dev.homelab.inbox.results;

import dev.homelab.inbox.core.Effects.GitHubReads;
import java.nio.file.Path;

/** GitHub as far as results come from it: the repos in {@code repos.conf}. {@code reads} may be null (shadow): then no CI is polled. */
public record WatchedGitHub(Path reposConf, GitHubReads reads) {}
