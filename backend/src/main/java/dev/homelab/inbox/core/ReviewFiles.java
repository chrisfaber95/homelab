package dev.homelab.inbox.core;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/** The files of a diff for the brief reviewer: code, tests and config first, docs last, without lockfiles. */
record ReviewFiles(List<List<String>> groups, List<String> skipped) {

    /** Left out of the reviewer's diff: lockfiles, generated output and fixture data. */
    private static final Pattern SKIP = Pattern.compile(
            "(^|/)(package-lock\\.json|npm-shrinkwrap\\.json|pnpm-lock\\.yaml|yarn\\.lock|bun\\.lockb?|"
                    + "[^/]+\\.lock|go\\.sum)$|(^|/)(dist|build|out|coverage|node_modules|vendor)/|\\.min\\.(js|css)$|\\.map$|"
                    + "(^|/)(fixtures?|__snapshots__)/.*\\.(jsonl?|csv|txt|xml|html|snap)$");
    private static final Pattern DOCS = Pattern.compile("\\.(md|mdx|txt|rst)$|(^|/)docs/", Pattern.CASE_INSENSITIVE);

    static ReviewFiles select(List<String> files) {
        List<String> skipped = new ArrayList<>();
        List<String> code = new ArrayList<>();
        List<String> docs = new ArrayList<>();
        for (String f : files) {
            if (f.isEmpty()) {
                continue;
            }
            if (SKIP.matcher(f).find()) {
                skipped.add(f);
            } else if (DOCS.matcher(f).find()) {
                docs.add(f);
            } else {
                code.add(f);
            }
        }
        List<List<String>> groups = new ArrayList<>();
        if (!code.isEmpty()) {
            groups.add(code);
        }
        if (!docs.isEmpty()) {
            groups.add(docs);
        }
        return new ReviewFiles(groups, skipped);
    }
}
