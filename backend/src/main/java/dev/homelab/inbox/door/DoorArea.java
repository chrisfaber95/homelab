package dev.homelab.inbox.door;

import java.util.List;

/**
 * One area of kitt's door: its routes, always the same list. What is wired after the door exists is attached to the area;
 * until then its handlers give null, which the door answers as a call it does not know.
 */
interface DoorArea {
    List<Route<Call.Handler>> routes();
}
