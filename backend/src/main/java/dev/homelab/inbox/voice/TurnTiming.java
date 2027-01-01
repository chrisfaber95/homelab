package dev.homelab.inbox.voice;

import java.time.Clock;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledExecutorService;

/** When a voice turn runs: {@code background} for the turn itself, {@code timers} and {@code clock} for the wait on a spoken yes. */
public record TurnTiming(Executor background, ScheduledExecutorService timers, Clock clock) {}
