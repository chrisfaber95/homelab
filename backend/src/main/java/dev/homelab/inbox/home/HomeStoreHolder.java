package dev.homelab.inbox.home;

/** Lets the policy and the service share one {@link HomeStore} without a cycle in the bean graph. */
public record HomeStoreHolder(HomeStore store) {
    public HomeStore get() {
        return store;
    }
}
