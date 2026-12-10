// Copyright 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.eni.pandora.horizon.cache.service;

import com.mongodb.client.model.Filters;
import de.telekom.eni.pandora.horizon.cache.util.SubscriptionResourceJsonMapper;
import de.telekom.eni.pandora.horizon.exception.SubscriptionCacheSnapshotException;
import de.telekom.eni.pandora.horizon.mongo.model.SubscriptionSnapshotEntry;
import de.telekom.eni.pandora.horizon.mongo.model.SubscriptionSnapshotHead;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;

/**
 * Loads versioned subscription snapshots from MongoDB.
 *
 * <p>The snapshot head identifies the active snapshot and declares the expected
 * number of entries. A loaded snapshot is validated before it is converted into
 * an indexed in-memory representation. Up to a configured number of unreadable, incomplete or duplicate entries are
 * skipped; more invalid entries reject the whole snapshot.</p>
 */
@Slf4j
public class MongoSubscriptionSnapshotLoader {

    private final MongoTemplate mongoTemplate;
    private final String snapshotCollectionName;
    private final Duration loadTimeout;
    private final int maxInvalidEntries;
    private final SubscriptionResourceJsonMapper jsonMapper = new SubscriptionResourceJsonMapper();

    /**
     * Creates a loader for the configured snapshot collections.
     *
     * @param mongoTemplate MongoDB template for the configuration database
     * @param snapshotCollectionName collection containing snapshot entries
     * @param loadTimeout server-side time limit ({@code maxTimeMS}) for each snapshot load
     * @param maxInvalidEntries invalid entries skipped before a snapshot is rejected; zero rejects on the first one
     */
    public MongoSubscriptionSnapshotLoader(MongoTemplate mongoTemplate,
                                           String snapshotCollectionName,
                                           Duration loadTimeout,
                                           int maxInvalidEntries) {
        if (loadTimeout == null || loadTimeout.isNegative() || loadTimeout.toMillis() == 0) {
            throw new IllegalArgumentException("MongoDB load timeout must be at least 1ms");
        }
        if (maxInvalidEntries < 0) {
            throw new IllegalArgumentException("Maximum invalid snapshot entries must not be negative");
        }
        this.mongoTemplate = mongoTemplate;
        this.snapshotCollectionName = snapshotCollectionName;
        this.loadTimeout = loadTimeout;
        this.maxInvalidEntries = maxInvalidEntries;
    }

    /**
     * Loads and indexes all entries belonging to the supplied snapshot.
     *
     * @param snapshotHead validated snapshot metadata
     * @return an indexed, immutable snapshot representation
    * @throws IllegalArgumentException if the head is {@code null}
    * @throws SubscriptionCacheSnapshotException if the head is invalid, the entry count differs
    *                                            from the expected document count, or more entries are invalid than
    *                                            allowed
     */
    public IndexedSubscriptionSnapshot load(SubscriptionSnapshotHead snapshotHead) {
        if (snapshotHead == null) {
            throw new IllegalArgumentException("SnapshotHead must not be null");
        }
        SubscriptionSnapshotHeads.requireValid(snapshotHead);

        // Server-side limit only; the client-side withTimeout requires driver 5.2, but services run Spring Boot 3.2.
        var documents = mongoTemplate.getCollection(snapshotCollectionName)
            .find(Filters.eq("snapshotId", snapshotHead.getSnapshotId()))
            .maxTime(loadTimeout.toMillis(), TimeUnit.MILLISECONDS)
            .into(new ArrayList<>());
        // Counts raw documents, so an incomplete snapshot is still rejected even if invalid entries are skipped.
        if (documents.size() != snapshotHead.getDocumentCount()) {
            throw new SubscriptionCacheSnapshotException("Subscription snapshot document count mismatch: expected "
                    + snapshotHead.getDocumentCount() + ", actual " + documents.size());
        }
        var invalidEntries = new InvalidSnapshotEntries(maxInvalidEntries);
        var entries = new ArrayList<SubscriptionSnapshotEntry>(documents.size());
        for (var document : documents) {
            try {
                entries.add(toEntry(document));
            } catch (SubscriptionCacheSnapshotException exception) {
                invalidEntries.reject(entryId(document), exception);
            }
        }
        var snapshot = IndexedSubscriptionSnapshot.fromSnapshotEntries(snapshotHead, entries, invalidEntries);
        if (invalidEntries.count() > 0) {
            log.warn("Skipped {} invalid entries of subscription snapshot {}; these subscriptions are not available "
                    + "locally: {}", invalidEntries.count(), snapshotHead.getSnapshotId(), invalidEntries.loggedIds());
        }
        return snapshot;
    }

    /** Identifies a snapshot document by its subscription ID, or by its document ID if that is missing. */
    private static String entryId(Document document) {
        var subscriptionId = document.get("subscriptionId");
        return String.valueOf(subscriptionId != null ? subscriptionId : document.get("_id"));
    }

    // Same mapping as for subscriptions read from Hazelcast, not Spring Data entity mapping.
    /** Maps a MongoDB snapshot document to a snapshot entry. */
    private SubscriptionSnapshotEntry toEntry(Document document) {
        try {
            var entry = new SubscriptionSnapshotEntry();
            entry.setSnapshotId(document.getString("snapshotId"));
            entry.setSubscriptionId(document.getString("subscriptionId"));
            var resource = document.get("resource", Document.class);
            entry.setResource(resource == null ? null : jsonMapper.fromDocument(resource));
            return entry;
        } catch (RuntimeException exception) {
            throw new SubscriptionCacheSnapshotException("Invalid subscription snapshot entry "
                + document.get("_id"), exception);
        }
    }
}