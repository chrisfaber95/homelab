package dev.homelab.inbox.home;

/** Who may use the home module: the clients named in {@code config/clients.json} and their home permission. */
public interface HomePolicy {

    /** The client is one of kitt, homelab (the page) or discord, i.e. it is in the config. */
    boolean known(String client);

    /** The {@code home} permission in the config, read on every call, and the runtime switch are both on. */
    boolean homeControl(String client);
}
