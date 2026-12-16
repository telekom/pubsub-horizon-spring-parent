// Copyright 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.eni.pandora.horizon.cache.service;

import com.mongodb.client.model.Filters;
import de.telekom.eni.pandora.horizon.cache.util.SubscriptionResourceJsonMapper;
import de.telekom.eni.pandora.horizon.exception.SubscriptionCacheSnapshotException;
import de.telekom.eni.pandora.horizon.mongo.model.SubscriptionSnapshotEntry;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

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

    // Covers client-side waits that maxTimeMS does not count, e.g. the driver's default server selection timeout (30 s).
    private static final long READ_DEADLINE_MARGIN_SECONDS = 30;

    private final MongoTemplate mongoTemplate;
    private final String snapshotCollectionName;
    private final Duration loadTimeout;
    private final Duration readDeadline;
    private final int maxInvalidEntries;
    private final SubscriptionResourceJsonMapper jsonMapper = new SubscriptionResourceJsonMapper();

    /**
     * Creates a loader for the configured snapshot collections.
     *
     * <p>The caller stops waiting for the MongoDB read {@value #READ_DEADLINE_MARGIN_SECONDS} seconds after the load
     * timeout and cancels it. The read runs on its own thread and therefore outside a MongoDB transaction of the
     * caller.</p>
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
        this(mongoTemplate, snapshotCollectionName, loadTimeout, maxInvalidEntries,
            loadTimeout == null ? null : loadTimeout.plusSeconds(READ_DEADLINE_MARGIN_SECONDS));
    }

    MongoSubscriptionSnapshotLoader(MongoTemplate mongoTemplate,
                                    String snapshotCollectionName,
                                    Duration loadTimeout,
                                    int maxInvalidEntries,
                                    Duration readDeadline) {
        if (loadTimeout == null || loadTimeout.isNegative() || loadTimeout.toMillis() == 0) {
            throw new IllegalArgumentException("MongoDB load timeout must be at least 1ms");
        }
        if (readDeadline == null || readDeadline.isNegative() || readDeadline.toMillis() == 0) {
            throw new IllegalArgumentException("Snapshot read deadline must be at least 1ms");
        }
        if (maxInvalidEntries < 0) {
            throw new IllegalArgumentException("Maximum invalid snapshot entries must not be negative");
        }
        this.mongoTemplate = mongoTemplate;
        this.snapshotCollectionName = snapshotCollectionName;
        this.loadTimeout = loadTimeout;
        this.readDeadline = readDeadline;
        this.maxInvalidEntries = maxInvalidEntries;
    }

    /**
     * Loads and indexes all entries belonging to the supplied snapshot.
     *
     * @param snapshotHead validated snapshot metadata
     * @return an indexed, immutable snapshot representation
    * @throws IllegalArgumentException if the head is {@code null}
     * @throws SubscriptionCacheSnapshotException if the head is invalid, the entry count differs
     *                                            from the expected document count, more entries are invalid than
     *                                            allowed, or the MongoDB read does not complete within the read deadline
     */
    public IndexedSubscriptionSnapshot load(SubscriptionSnapshotHead snapshotHead) {
        if (snapshotHead == null) {
            throw new IllegalArgumentException("SnapshotHead must not be null");
        }
        SubscriptionSnapshotHeads.requireValid(snapshotHead);

        var documents = readDocuments(snapshotHead.getSnapshotId());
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

    /**
     * Reads the raw entries of a snapshot on a virtual thread and stops waiting for it after the read deadline.
     *
     * <p>{@code maxTimeMS} only bounds a server that answers. The client-side {@code timeoutMS} requires driver 5.2,
     * but services run Spring Boot 3.2 with driver 4.11. Interrupting a virtual thread closes its blocked socket, so a
     * connection that never answers cannot block the caller, which is the single watcher thread. Validation and
     * indexing run on the caller and are not covered by the deadline.</p>
     */
    private List<Document> readDocuments(String snapshotId) {
        var read = new FutureTask<List<Document>>(() -> mongoTemplate.getCollection(snapshotCollectionName)
            .find(Filters.eq("snapshotId", snapshotId))
            .maxTime(loadTimeout.toMillis(), TimeUnit.MILLISECONDS)
            .into(new ArrayList<>()));
        Thread.ofVirtual().name("subscription-snapshot-read").start(read);
        try {
            return read.get(readDeadline.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException exception) {
            read.cancel(true);
            throw new SubscriptionCacheSnapshotException("Reading subscription snapshot " + snapshotId
                + " from MongoDB did not complete within " + readDeadline.toMillis() + " ms; the read was cancelled",
                exception);
        } catch (InterruptedException exception) {
            // Shutdown: stop the read as well and keep the interrupt for the caller.
            read.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted while loading subscription snapshot " + snapshotId, exception);
        } catch (ExecutionException exception) {
            if (exception.getCause() instanceof RuntimeException runtimeException) {
                throw runtimeException;
            }
            if (exception.getCause() instanceof Error error) {
                throw error;
            }
            throw new SubscriptionCacheSnapshotException("Could not load subscription snapshot " + snapshotId,
                exception.getCause());
        }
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