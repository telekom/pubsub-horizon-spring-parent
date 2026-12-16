// Copyright 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.eni.pandora.horizon.cache.service;

import de.telekom.eni.pandora.horizon.kubernetes.resource.SubscriptionResource;
import de.telekom.eni.pandora.horizon.exception.SubscriptionCacheSnapshotException;
import de.telekom.eni.pandora.horizon.mongo.model.SubscriptionSnapshotEntry;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Immutable lookup indexes for one complete subscription snapshot.
 *
 * <p>The snapshot supports direct lookup by subscription ID and lookup by
 * environment plus event type. Entries with invalid subscription data and all entries sharing a duplicate ID are
 * skipped up to the limit of the supplied {@link InvalidSnapshotEntries}; beyond it the snapshot is rejected.</p>
 */
record IndexedSubscriptionSnapshot(SnapshotVersion version,
                                   Map<String, SubscriptionResource> subscriptionsById,
                                   Map<EnvironmentEventTypeKey, List<SubscriptionResource>> subscriptionsByEnvironmentAndEventType,
                                   int invalidEntryCount) {

    /**
     * Creates the initial empty snapshot.
     *
     * @return an empty snapshot that has not been activated
     */
    static IndexedSubscriptionSnapshot empty() {
        return new IndexedSubscriptionSnapshot(null, Map.of(), Map.of(), 0);
    }

    /**
     * Builds an indexed snapshot from persisted snapshot entries and rejects it on the first invalid entry.
     *
     * @param snapshotHead metadata of the persisted snapshot
     * @param entries persisted subscription entries
     * @return an indexed snapshot
     */
    static IndexedSubscriptionSnapshot fromSnapshotEntries(SubscriptionSnapshotHead snapshotHead,
                                                             List<SubscriptionSnapshotEntry> entries) {
        return fromSnapshotEntries(snapshotHead, entries, new InvalidSnapshotEntries(0));
    }

    /**
     * Builds an indexed snapshot from persisted snapshot entries, skipping invalid entries within the given limit.
     *
     * @param snapshotHead metadata of the persisted snapshot
     * @param entries persisted subscription entries
     * @param invalidEntries collector of skipped entries for this load, including entries skipped before indexing
     * @return an indexed snapshot
     */
    static IndexedSubscriptionSnapshot fromSnapshotEntries(SubscriptionSnapshotHead snapshotHead,
                                                             List<SubscriptionSnapshotEntry> entries,
                                                             InvalidSnapshotEntries invalidEntries) {
        var subscriptionsById = new LinkedHashMap<String, SubscriptionResource>();
        var seenIds = new HashSet<String>();
        var duplicateIds = new HashSet<String>();
        for (var entry : entries) {
            var readableId = subscriptionIdOf(entry);
            if (readableId != null && !seenIds.add(readableId)) {
                // Entry order is not defined, so no entry of a duplicate ID is kept, valid or not.
                var duplicate = new SubscriptionCacheSnapshotException("Duplicate subscription id: " + readableId);
                if (duplicateIds.add(readableId) && subscriptionsById.remove(readableId) != null) {
                    invalidEntries.reject(readableId, duplicate);
                }
                invalidEntries.reject(readableId, duplicate);
                continue;
            }
            if (entry == null || entry.getResource() == null) {
                invalidEntries.reject(entry == null ? null : entry.getSubscriptionId(),
                    new SubscriptionCacheSnapshotException("Invalid subscription snapshot entry without resource"));
                continue;
            }
            var resource = entry.getResource();
            var validationError = validationError(resource);
            if (validationError != null) {
                invalidEntries.reject(entry.getSubscriptionId(), new SubscriptionCacheSnapshotException(validationError));
                continue;
            }
            subscriptionsById.put(readableId, resource);
        }
        return index(SnapshotVersion.from(snapshotHead), subscriptionsById.values(), invalidEntries.count());
    }

    /** Returns the subscription ID of the entry's resource, or {@code null} if it cannot be read. */
    private static String subscriptionIdOf(SubscriptionSnapshotEntry entry) {
        if (entry == null || entry.getResource() == null || entry.getResource().getSpec() == null
                || entry.getResource().getSpec().getSubscription() == null) {
            return null;
        }
        return entry.getResource().getSpec().getSubscription().getSubscriptionId();
    }

    /** Returns the snapshot ID of this snapshot, or {@code null} for the empty snapshot. */
    String snapshotId() {
        return version == null ? null : version.snapshotId();
    }

    /**
     * Looks up one subscription by its subscription ID.
     *
     * @param subscriptionId subscription ID
     * @return the matching subscription, if present
     */
    Optional<SubscriptionResource> getById(String subscriptionId) {
        return Optional.ofNullable(subscriptionsById.get(subscriptionId));
    }

    /**
     * Looks up subscriptions for one environment and event type.
     *
     * @param environment subscription environment
     * @param eventType subscription event type
     * @return matching subscriptions, or an empty list
     */
    List<SubscriptionResource> findByEnvironmentAndEventType(String environment, String eventType) {
        if (environment == null || eventType == null) {
            return List.of();
        }
        return subscriptionsByEnvironmentAndEventType.getOrDefault(
            new EnvironmentEventTypeKey(environment, eventType), List.of());
    }

    /**
     * Returns a copy of all indexed subscriptions.
     *
     * @return all subscriptions in this snapshot
     */
    List<SubscriptionResource> getAll() {
        return new ArrayList<>(subscriptionsById.values());
    }

    /** Builds the lookup indexes from validated subscription resources with unique IDs. */
    private static IndexedSubscriptionSnapshot index(
            SnapshotVersion version,
            Collection<SubscriptionResource> resources,
            int invalidEntryCount) {
        var subscriptionsById = new HashMap<String, SubscriptionResource>();
        var subscriptionsByEnvironmentAndEventType = new HashMap<EnvironmentEventTypeKey, List<SubscriptionResource>>();

        for (var resource : resources) {
            var subscription = resource.getSpec().getSubscription();
            subscriptionsById.put(subscription.getSubscriptionId(), resource);
            var lookupKey = new EnvironmentEventTypeKey(resource.getSpec().getEnvironment(), subscription.getType());
            subscriptionsByEnvironmentAndEventType.computeIfAbsent(lookupKey, ignored -> new ArrayList<>()).add(resource);
        }

        var immutableSubscriptionsByEnvironmentAndEventType = new HashMap<EnvironmentEventTypeKey, List<SubscriptionResource>>();
        subscriptionsByEnvironmentAndEventType.forEach((key, value) ->
            immutableSubscriptionsByEnvironmentAndEventType.put(key, List.copyOf(value)));
        return new IndexedSubscriptionSnapshot(
            version,
            Map.copyOf(subscriptionsById),
            Map.copyOf(immutableSubscriptionsByEnvironmentAndEventType),
            invalidEntryCount);
    }

    /** Returns why a subscription resource lacks the required lookup fields, or {@code null} if it is valid. */
    private static String validationError(SubscriptionResource resource) {
        if (resource.getSpec() == null || resource.getSpec().getSubscription() == null) {
            return "Invalid subscription document without subscription data";
        }
        var subscription = resource.getSpec().getSubscription();
        if (subscription.getSubscriptionId() == null || resource.getSpec().getEnvironment() == null || subscription.getType() == null) {
            return "Invalid subscription document without id, environment or event type";
        }
        return null;
    }

    private record EnvironmentEventTypeKey(String environment, String eventType) {
    }

    /** Identifies snapshot content by its snapshot ID; the remaining fields are informational metadata. */
    record SnapshotVersion(String snapshotId,
                           Long documentCount,
                           Instant created) {

        /** Creates a snapshot version from snapshot head metadata. */
        static SnapshotVersion from(SubscriptionSnapshotHead snapshotHead) {
            return new SnapshotVersion(
                snapshotHead.getSnapshotId(),
                snapshotHead.getDocumentCount(),
                snapshotHead.getCreated() == null ? null : snapshotHead.getCreated().toInstant());
        }

        /** Returns whether {@code other} references the same snapshot (see {@link SubscriptionSnapshotHeads}). */
        boolean matches(SnapshotVersion other) {
            return other != null && snapshotId.equals(other.snapshotId);
        }
    }
}
