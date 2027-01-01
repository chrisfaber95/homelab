package dev.homelab.inbox.conversation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** The second brain's {@code raw/inbox/}: the only folder of the vault that is written, one new file per conversation. */
final class SummaryInbox {

    private static final Logger LOG = LoggerFactory.getLogger(SummaryInbox.class);

    private final Supplier<Path> folder;

    /** {@code folder} is asked on every use, so a changed setting applies at once. */
    SummaryInbox(Supplier<Path> folder) {
        this.folder = folder;
    }

    Path dir() {
        return folder.get();
    }

    /** Writes the note as a new file in the inbox, nowhere else; an existing file is never overwritten. */
    String write(SummaryRecords.Rec rec, String note) throws IOException {
        Path dir = dir();
        if (!Files.isDirectory(dir)) {
            throw new IOException("the second brain's inbox " + dir + " is not there");
        }
        String stem = rec.date + "-kitt-conversation-" + rec.started.substring(11, 16).replace(":", "");
        for (int n = 1; n < 100; n++) {
            String name = stem + (n == 1 ? "" : "-" + n) + ".md";
            Path target = dir.resolve(name);
            if (!target.getParent().equals(dir)) {
                throw new IOException("bad note name");
            }
            try {
                Files.writeString(target, note, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            } catch (java.nio.file.FileAlreadyExistsException e) {
                continue;
            }
            try {
                Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("rw-rw-r--"));  // group obsidian, like /ingest's notes
            } catch (IOException | UnsupportedOperationException e) {
                LOG.debug("note {}: permissions left as they are", name);
            }
            return name;
        }
        throw new IOException("no free note name for " + stem);
    }

    /** {@code processed}: the vault took the note out of raw/inbox; {@code waiting}: it is still there; {@code kept}: no note, only here; {@code pending}. */
    static String state(SummaryRecords.Rec r, Path dir) {
        if (r.status.equals("pending")) {
            return "pending";
        }
        if (!r.vault.equals("written")) {
            return "kept";
        }
        return Files.exists(dir.resolve(r.file)) ? "waiting" : "processed";
    }
}
