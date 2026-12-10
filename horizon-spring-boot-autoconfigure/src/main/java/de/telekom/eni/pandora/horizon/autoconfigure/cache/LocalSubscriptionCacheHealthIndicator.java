// Copyright 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.eni.pandora.horizon.autoconfigure.cache;

import de.telekom.eni.pandora.horizon.cache.config.LocalSubscriptionCacheProperties;
import de.telekom.eni.pandora.horizon.cache.service.LocalSubscriptionCache;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;

import java.time.Clock;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.Locale;

/**
 * Reports the read source and the state of the local cache. Always {@code UP} so that the aggregate health and
 * therefore the pod probes behave exactly as without the local cache. Only local state is evaluated: probes using the
 * aggregate health must never wait for Hazelcast or MongoDB.
 */
public class LocalSubscriptionCacheHealthIndicator implements HealthIndicator {

    private static final String NONE = "none";

    private final LocalSubscriptionCache localSubscriptionCache;
    private final LocalSubscriptionCacheProperties properties;
    private final Clock clock;

    /**
     * Creates a health indicator for the local cache.
     *
     * @param localSubscriptionCache local cache whose state is reported
     * @param properties local cache configuration shown in the health details
     */
    public LocalSubscriptionCacheHealthIndicator(LocalSubscriptionCache localSubscriptionCache,
                                                 LocalSubscriptionCacheProperties properties) {
        this(localSubscriptionCache, properties, Clock.systemUTC());
    }

    LocalSubscriptionCacheHealthIndicator(LocalSubscriptionCache localSubscriptionCache,
                                          LocalSubscriptionCacheProperties properties, Clock clock) {
        this.localSubscriptionCache = localSubscriptionCache;
        this.properties = properties;
        this.clock = clock;
    }

    /**
     * Reports where reads are routed and the local cache state, without remote calls.
     *
     * @return always {@code UP}; the read source is reported as detail
     */
    @Override
    public Health health() {
        var diagnostics = localSubscriptionCache.getDiagnostics();
        // Derived from local state only; whether the fallback can actually serve reads is not checked here.
        String source;
        if (diagnostics.localReadsAllowed()) {
            source = "local";
        } else if (properties.getFallbackMode() == LocalSubscriptionCacheProperties.Fallback.NONE) {
            source = "unavailable";
        } else {
            source = "fallback";
        }
        return withCacheDetails(Health.up(), source, diagnostics).build();
    }

    /** Adds cache source, snapshot, and fallback details to the health response. */
    private Health.Builder withCacheDetails(Health.Builder builder, String source,
                                            LocalSubscriptionCache.Diagnostics diagnostics) {
        var fallbackMode = properties.getFallbackMode();
        builder
            .withDetail("source", source)
            .withDetail("fallbackMode", fallbackMode.name().toLowerCase(Locale.ROOT).replace('_', '-'))
            .withDetail("headSource", "zookeeper")
            .withDetail("cacheStatus", diagnostics.status().name())
            .withDetail("localSnapshotId", orNone(diagnostics.activeSnapshotId()))
            .withDetail("subscriptionCount", diagnostics.subscriptionCount())
            .withDetail("invalidEntryCount", localSubscriptionCache.getActiveSnapshotInvalidEntryCount())
            .withDetail("activatedAt", orNone(diagnostics.activatedAt()))
            .withDetail("expectedSnapshotId", orNone(diagnostics.expectedSnapshotId()))
            .withDetail("pendingSnapshotId", orNone(diagnostics.pendingSnapshotId()));
        var staleSince = diagnostics.staleSince();
        if (staleSince != null) {
            builder.withDetail("staleSince", staleSince.toString());
            if (fallbackMode == LocalSubscriptionCacheProperties.Fallback.HAZELCAST_WITH_MONGO_FALLBACK) {
                var remaining = properties.getStaleLocalCacheReadGracePeriod()
                    .minus(Duration.between(staleSince, clock.instant()));
                builder.withDetail("staleLocalReadsRemaining", LocalSubscriptionCacheAutoConfiguration.formatDuration(
                    remaining.isNegative() ? Duration.ZERO : remaining.truncatedTo(ChronoUnit.SECONDS)));
            }
        }
        return builder;
    }

    /** Renders absent diagnostic values as the configured placeholder. */
    private static String orNone(Object value) {
        return value == null ? NONE : value.toString();
    }
}