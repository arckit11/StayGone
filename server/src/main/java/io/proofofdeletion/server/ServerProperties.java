package io.proofofdeletion.server;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * @param lease       how long a runner holds a run without a heartbeat
 * @param maxAttempts after this many interrupted attempts a run is abandoned
 */
@ConfigurationProperties("pod")
public record ServerProperties(boolean openSignup, Duration lease, int maxAttempts) {
}
