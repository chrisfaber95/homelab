package dev.homelab.inbox.ci;

/** What CI says about a commit; the meaning of each is in {@link CiRules}. */
public enum CiState { GREEN, NONE, PENDING, RED, CANCELLED, TIMEOUT }
