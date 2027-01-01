package dev.homelab.inbox.results;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;

/** The repos whose results are posted: those of {@code repos.conf}. */
final class WatchedRepos {

    private static final String OWNER = "chrisfaber95";

    private final Path reposConf;

    WatchedRepos(Path reposConf) {
        this.reposConf = reposConf;
    }

    /** Distinct {@code owner/repo} of {@code repos.conf}: results are posted for these repos only. */
    Set<String> slugs() {
        Set<String> out = new LinkedHashSet<>();
        try {
            for (String line : Files.readAllLines(reposConf, StandardCharsets.UTF_8)) {
                String t = line.strip();
                if (t.isEmpty() || t.startsWith("#")) {
                    continue;
                }
                String[] w = t.split("\\s+");
                if (w.length >= 3 && w[1].contains("/")) {
                    out.add(w[1]);
                }
            }
        } catch (IOException e) {
            throw new IllegalStateException("cannot read " + reposConf + ": " + e.getMessage(), e);
        }
        return out;
    }

    /** The {@code owner/repo} of a task's repo name; null without one. */
    static String slug(String repo) {
        if (repo == null || repo.isBlank()) {
            return null;
        }
        return repo.contains("/") ? repo : OWNER + "/" + repo;
    }
}
