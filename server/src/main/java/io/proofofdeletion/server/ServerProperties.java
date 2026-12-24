package io.proofofdeletion.server;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param lease       how long a runner holds a run without a heartbeat
 * @param maxAttempts after this many interrupted attempts a run is abandoned
 * @param localAlerts whether a webhook may point at this machine itself, which only tests should need
 */
@ConfigurationProperties("pod")
public record ServerProperties(boolean openSignup, Duration lease, int maxAttempts, boolean localAlerts) {
}
