package dev.homelab.inbox;

import dev.homelab.inbox.db.ConversationCommand;
import dev.homelab.inbox.db.ImportSqliteCommand;
import dev.homelab.inbox.db.JobsCommand;
import dev.homelab.inbox.db.MemoryCommand;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class InboxBackendApplication {

    /**
     * The kitt gate passes the browser's {@code Host} on to kitt's adapter, whose origin check compares it with the
     * {@code Origin} of a POST. The JDK's HTTP client only lets a caller set {@code Host} with this property, and it reads
     * the property once, when its first request class loads: so it is set here, before anything else runs.
     */
    static final String RESTRICTED_HEADERS = "jdk.httpclient.allowRestrictedHeaders";

    public static void main(String[] args) {
        if (System.getProperty(RESTRICTED_HEADERS) == null) {
            System.setProperty(RESTRICTED_HEADERS, "host");
        }
        if (args.length > 0 && ImportSqliteCommand.NAME.equals(args[0])) {
            // One-off command run by hand: no Spring context and no web server.
            System.exit(ImportSqliteCommand.run(java.util.Arrays.copyOfRange(args, 1, args.length), System.out,
                    System.err));
        }
        if (args.length > 0 && (ConversationCommand.IMPORT.equals(args[0]) || ConversationCommand.EXPORT.equals(args[0]))) {
            System.exit(ConversationCommand.run(args[0], java.util.Arrays.copyOfRange(args, 1, args.length), System.out,
                    System.err));
        }
        if (args.length > 0 && (MemoryCommand.IMPORT.equals(args[0]) || MemoryCommand.EXPORT.equals(args[0]))) {
            System.exit(MemoryCommand.run(args[0], java.util.Arrays.copyOfRange(args, 1, args.length), System.out,
                    System.err));
        }
        if (args.length > 0 && (JobsCommand.IMPORT.equals(args[0]) || JobsCommand.EXPORT.equals(args[0]))) {
            System.exit(JobsCommand.run(args[0], java.util.Arrays.copyOfRange(args, 1, args.length), System.out,
                    System.err));
        }
        SpringApplication.run(InboxBackendApplication.class, args);
    }
}
