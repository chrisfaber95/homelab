package dev.homelab.inbox.frontdoor;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;

/**
 * The front door (H-026 K8): its beans are only created with {@code inbox.front-door.enabled=true}, as the service on the
 * box has it. With the default (off: tests, staging behind a facade) there is no filter, no header and no extra route.
 */
@Target(ElementType.TYPE)
@Retention(RetentionPolicy.RUNTIME)
@ConditionalOnProperty(name = "inbox.front-door.enabled", havingValue = "true")
@interface FrontDoorEnabled {}
