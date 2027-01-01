package dev.homelab.inbox.sessions;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.LongFunction;

/**
 * The user whose sessions may be controlled.
 *
 * @param name    {@code claude}
 * @param ownerOf the user that owns a pid ({@code null} if it is gone), read from the kernel
 */
public record SessionUser(String name, LongFunction<String> ownerOf) {

    /** The owner of a pid from {@code /proc}, or null. */
    public static String procOwner(long pid) {
        try {
            return Files.getOwner(Path.of("/proc", String.valueOf(pid))).getName();
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    boolean owns(long pid) {
        return name.equals(ownerOf.apply(pid));
    }
}
