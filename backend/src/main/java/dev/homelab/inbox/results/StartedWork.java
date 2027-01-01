package dev.homelab.inbox.results;

import dev.homelab.inbox.core.Task;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Function;
import java.util.function.LongFunction;

/** The tasks, and the conversation each one was started from (empty when kitt did not start it). */
public record StartedWork(Function<Long, Optional<Task>> tasks, LongFunction<OptionalLong> conversationOfTask) {}
