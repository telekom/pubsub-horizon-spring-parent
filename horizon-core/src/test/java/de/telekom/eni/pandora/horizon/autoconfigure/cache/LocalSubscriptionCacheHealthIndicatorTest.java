// Copyright 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.eni.pandora.horizon.autoconfigure.cache;

import de.telekom.eni.pandora.horizon.cache.config.LocalSubscriptionCacheProperties;
import de.telekom.eni.pandora.horizon.cache.service.LocalSubscriptionCache;
import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.health.Status;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LocalSubscriptionCacheHealthIndicatorTest {

    private static final Instant NOW = Instant.parse("2026-10-06T10:00:00Z");

    private final LocalSubscriptionCache cache = mock(LocalSubscriptionCache.class);
    private final LocalSubscriptionCacheProperties properties =
            new LocalSubscriptionCacheProperties();
    private final LocalSubscriptionCacheHealthIndicator indicator = new LocalSubscriptionCacheHealthIndicator(
            cache, properties, Clock.fixed(NOW, ZoneOffset.UTC));

    @Test
    void staleBeyondGraceReportsFallbackSourceFromLocalStateOnly() {
        when(cache.getDiagnostics()).thenReturn(new LocalSubscriptionCache.Diagnostics(
                LocalSubscriptionCache.Status.STALE, false, "snapshot-local", 3,
                NOW.minusSeconds(600), "snapshot-new", "snapshot-new", NOW.minusSeconds(450)));
        when(cache.getActiveSnapshotInvalidEntryCount()).thenReturn(2);

        var health = indicator.health();
        assertEquals(Status.UP, health.getStatus());
        assertEquals("fallback", health.getDetails().get("source"));
        assertEquals("hazelcast-with-mongo-fallback", health.getDetails().get("fallbackMode"));
        assertEquals("zookeeper", health.getDetails().get("headSource"));
        assertEquals("STALE", health.getDetails().get("cacheStatus"));
        assertEquals("snapshot-local", health.getDetails().get("localSnapshotId"));
        assertEquals(3, health.getDetails().get("subscriptionCount"));
        assertEquals(2, health.getDetails().get("invalidEntryCount"));
        assertEquals("2026-10-06T09:50:00Z", health.getDetails().get("activatedAt"));
        assertEquals("snapshot-new", health.getDetails().get("expectedSnapshotId"));
        assertEquals("snapshot-new", health.getDetails().get("pendingSnapshotId"));
        assertEquals("2026-10-06T09:52:30Z", health.getDetails().get("staleSince"));
        assertEquals("0s", health.getDetails().get("staleLocalReadsRemaining"));
        assertEquals(List.of("source", "fallbackMode", "headSource", "cacheStatus", "localSnapshotId",
                        "subscriptionCount", "invalidEntryCount", "activatedAt", "expectedSnapshotId",
                        "pendingSnapshotId", "staleSince", "staleLocalReadsRemaining"),
                List.copyOf(health.getDetails().keySet()));
    }

    @Test
    void healthReportsLocalSourceWhenLocalReadsAreAllowed() {
        when(cache.getDiagnostics()).thenReturn(new LocalSubscriptionCache.Diagnostics(
                LocalSubscriptionCache.Status.FRESH, true, "snapshot-local", 3, NOW, "snapshot-local", null, null));

        var health = indicator.health();

        assertEquals(Status.UP, health.getStatus());
        assertEquals("local", health.getDetails().get("source"));
        assertEquals("none", health.getDetails().get("pendingSnapshotId"));
        assertFalse(health.getDetails().containsKey("staleSince"));
    }

    @Test
        void staleReadGraceIsOmittedWithoutHazelcastFallbackAndHeadSourceIsZooKeeper() {
        properties.setFallbackMode(LocalSubscriptionCacheProperties.Fallback.NONE);
        when(cache.getDiagnostics()).thenReturn(new LocalSubscriptionCache.Diagnostics(
                LocalSubscriptionCache.Status.STALE, true, "snapshot-local", 3, NOW, null, null, NOW));

        var health = indicator.health();

        assertEquals("local", health.getDetails().get("source"));
        assertEquals("none", health.getDetails().get("fallbackMode"));
        assertEquals("zookeeper", health.getDetails().get("headSource"));
        assertEquals("none", health.getDetails().get("expectedSnapshotId"));
        assertFalse(health.getDetails().containsKey("staleLocalReadsRemaining"));
    }

    @Test
    void uninitializedCacheRoutesToFallbackWhenConfigured() {
        when(cache.getDiagnostics()).thenReturn(new LocalSubscriptionCache.Diagnostics(
                LocalSubscriptionCache.Status.UNINITIALIZED, false, null, 0, null, null, null, null));

        var health = indicator.health();

        assertEquals(Status.UP, health.getStatus());
        assertEquals("fallback", health.getDetails().get("source"));
        assertEquals("none", health.getDetails().get("localSnapshotId"));
    }

    @Test
    void uninitializedCacheWithoutFallbackIsUnavailable() {
        properties.setFallbackMode(LocalSubscriptionCacheProperties.Fallback.NONE);
        when(cache.getDiagnostics()).thenReturn(new LocalSubscriptionCache.Diagnostics(
                LocalSubscriptionCache.Status.UNINITIALIZED, false, null, 0, null, null, null, null));

        var health = indicator.health();

        assertEquals(Status.UP, health.getStatus());
        assertEquals("unavailable", health.getDetails().get("source"));
    }
}