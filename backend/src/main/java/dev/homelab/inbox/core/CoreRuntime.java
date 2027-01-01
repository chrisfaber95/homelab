package dev.homelab.inbox.core;

import java.time.Clock;
import java.util.concurrent.Executor;

/** What the parts of the core run with: what must stop, the thread pool, the clock and the address of the page. */
public record CoreRuntime(Cancellations cancellations, Executor background, Clock clock, String pageBase) {}
