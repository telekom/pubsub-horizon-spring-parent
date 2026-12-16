// Copyright 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.eni.pandora.horizon.cache.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.mongodb.client.FindIterable;
import com.mongodb.client.MongoCollection;
import com.mongodb.client.model.Filters;
import de.telekom.eni.pandora.horizon.cache.util.SubscriptionResourceJsonMapper;
import de.telekom.eni.pandora.horizon.exception.SubscriptionCacheSnapshotException;
import de.telekom.eni.pandora.horizon.filter.InvalidOperator;
import de.telekom.eni.pandora.horizon.kubernetes.resource.Subscription;
import de.telekom.eni.pandora.horizon.kubernetes.resource.SubscriptionResource;
import de.telekom.eni.pandora.horizon.kubernetes.resource.SubscriptionResourceSpec;
import org.bson.Document;
import org.bson.conversions.Bson;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.time.Duration;
import java.util.Collection;
import java.util.Date;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MongoSubscriptionSnapshotLoaderTest {

    private static final String SNAPSHOT_COLLECTION = "subscription-snapshots";
    private static final Duration LOAD_TIMEOUT = Duration.ofSeconds(60);

    private final MongoTemplate mongoTemplate = mock(MongoTemplate.class);
    @SuppressWarnings("unchecked")
    private final MongoCollection<Document> collection = mock(MongoCollection.class);
    @SuppressWarnings("unchecked")
    private final FindIterable<Document> findIterable = mock(FindIterable.class);
    // Strict loader: existing tests check that the first invalid entry rejects the snapshot.
    private final MongoSubscriptionSnapshotLoader loader = new MongoSubscriptionSnapshotLoader(
            mongoTemplate, SNAPSHOT_COLLECTION, LOAD_TIMEOUT, 0);

    @Test
    void shouldLoadEntriesBySnapshotIdWithServerSideTimeout() {
        var head = snapshotHead("snapshot-1", 1L);
        returnEntries(snapshotEntry("snapshot-1", "subscription-1"));

        var snapshot = loader.load(head);

        var filterCaptor = ArgumentCaptor.forClass(Bson.class);
        verify(collection).find(filterCaptor.capture());
        verify(findIterable).maxTime(LOAD_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        assertEquals(Filters.eq("snapshotId", "snapshot-1").toBsonDocument(), filterCaptor.getValue().toBsonDocument());
        assertEquals("snapshot-1", snapshot.snapshotId());
        assertEquals("subscription-1", snapshot.getById("subscription-1").orElseThrow()
                .getSpec().getSubscription().getSubscriptionId());
    }

    @Test
    void shouldPropagateLoadTimeout() {
        var head = snapshotHead("snapshot-1", 1L);
        returnEntries();
        var timeout = new IllegalStateException("operation timed out");
        doThrow(timeout).when(findIterable).into(any());

        assertSame(timeout, assertThrows(IllegalStateException.class, () -> loader.load(head)));
    }

    @Test
    void shouldAbandonLoadWhenMongoDoesNotAnswerWithinReadDeadline() throws InterruptedException {
        var head = snapshotHead("snapshot-1", 1L);
        var read = blockReadUntilInterrupted();
        var deadlineLoader = new MongoSubscriptionSnapshotLoader(
                mongoTemplate, SNAPSHOT_COLLECTION, LOAD_TIMEOUT, 0, Duration.ofSeconds(1));
        try {
            var exception = assertTimeoutPreemptively(Duration.ofSeconds(10),
                    () -> assertThrows(SubscriptionCacheSnapshotException.class, () -> deadlineLoader.load(head)));

            assertTrue(exception.getMessage().contains("did not complete"));
            // Cancelling before the read thread ran is also correct; otherwise its blocked read must be interrupted.
            if (read.started().await(1, TimeUnit.SECONDS)) {
                assertTrue(read.interrupted().await(10, TimeUnit.SECONDS), "the blocked read must be interrupted");
            }
        } finally {
            read.release().countDown();
        }
    }

    @Test
    void shouldStopReadAndKeepInterruptWhenCallerIsInterrupted() throws Exception {
        var head = snapshotHead("snapshot-1", 1L);
        var read = blockReadUntilInterrupted();
        var callerInterrupted = new AtomicBoolean();
        var outcome = new AtomicReference<Throwable>();

        var caller = Thread.ofPlatform().start(() -> {
            try {
                loader.load(head);
            } catch (RuntimeException exception) {
                outcome.set(exception);
                callerInterrupted.set(Thread.currentThread().isInterrupted());
            }
        });
        try {
            assertTrue(read.started().await(10, TimeUnit.SECONDS));
            // Only a virtual thread releases a socket read blocked on a connection that never answers.
            assertTrue(read.virtualThread().get(), "the MongoDB read must run on a virtual thread");
            caller.interrupt();
            caller.join(10_000);
            assertFalse(caller.isAlive(), "the interrupted caller must return");

            assertInstanceOf(InterruptedException.class, outcome.get().getCause());
            assertTrue(callerInterrupted.get(), "the caller keeps its interrupt for the reconciler");
            assertTrue(read.interrupted().await(10, TimeUnit.SECONDS), "the blocked read must be interrupted");
        } finally {
            read.release().countDown();
        }
    }

    @Test
    void shouldRejectDocumentCountMismatch() {
        var head = snapshotHead("snapshot-1", 2L);
        returnEntries(snapshotEntry("snapshot-1", "subscription-1"));

        var exception = assertThrows(SubscriptionCacheSnapshotException.class, () -> loader.load(head));

        assertEquals("Subscription snapshot document count mismatch: expected 2, actual 1", exception.getMessage());
    }

    @Test
    void shouldRejectNonPositiveLoadTimeout() {
        assertThrows(IllegalArgumentException.class, () -> new MongoSubscriptionSnapshotLoader(
                mongoTemplate, SNAPSHOT_COLLECTION, Duration.ZERO, 0));
        assertThrows(IllegalArgumentException.class, () -> new MongoSubscriptionSnapshotLoader(
                mongoTemplate, SNAPSHOT_COLLECTION, null, 0));
        assertThrows(IllegalArgumentException.class, () -> new MongoSubscriptionSnapshotLoader(
                mongoTemplate, SNAPSHOT_COLLECTION, LOAD_TIMEOUT, -1));
    }

    @Test
    void shouldRejectInvalidHeadBeforeQueryingEntries() {
        var head = snapshotHead(" ", 1L);

        assertThrows(SubscriptionCacheSnapshotException.class, () -> loader.load(head));
        verify(mongoTemplate, never()).getCollection(anyString());
    }

    @Test
    void shouldLoadEmptySnapshot() {
        var head = snapshotHead("snapshot-1", 0L);
        returnEntries();

        var snapshot = loader.load(head);

        assertEquals("snapshot-1", snapshot.snapshotId());
        assertTrue(snapshot.subscriptionsById().isEmpty());
    }

    @Test
    void shouldRejectEntryWithoutResource() {
        var entry = snapshotEntry("snapshot-1", "subscription-1");
        entry.remove("resource");
        returnEntries(entry);

        var exception = assertThrows(SubscriptionCacheSnapshotException.class,
                () -> loader.load(snapshotHead("snapshot-1", 1L)));

        assertEquals("Invalid subscription snapshot entry without resource", exception.getMessage());
    }

    @Test
    void shouldRejectEntryWithoutSubscriptionData() {
        var entry = snapshotEntry("snapshot-1", "subscription-1");
        entry.get("resource", Document.class).get("spec", Document.class).remove("subscription");
        returnEntries(entry);

        var exception = assertThrows(SubscriptionCacheSnapshotException.class,
                () -> loader.load(snapshotHead("snapshot-1", 1L)));

        assertEquals("Invalid subscription document without subscription data", exception.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"spec.environment", "spec.subscription.subscriptionId", "spec.subscription.type"})
    void shouldRejectEntryWithoutLookupField(String missingField) {
        var entry = snapshotEntry("snapshot-1", "subscription-1");
        var path = missingField.split("\\.");
        var parent = entry.get("resource", Document.class);
        for (int i = 0; i < path.length - 1; i++) {
            parent = parent.get(path[i], Document.class);
        }
        parent.remove(path[path.length - 1]);
        returnEntries(entry);

        var exception = assertThrows(SubscriptionCacheSnapshotException.class,
                () -> loader.load(snapshotHead("snapshot-1", 1L)));

        assertEquals("Invalid subscription document without id, environment or event type", exception.getMessage());
    }

    @Test
    void shouldRejectUnmappableEntry() {
        var entry = snapshotEntry("snapshot-1", "subscription-1").append("_id", "entry-1");
        entry.put("resource", "not-a-document");
        returnEntries(entry);

        var exception = assertThrows(SubscriptionCacheSnapshotException.class,
                () -> loader.load(snapshotHead("snapshot-1", 1L)));

        assertEquals("Invalid subscription snapshot entry entry-1", exception.getMessage());
    }

    @Test
    void shouldLoadSnapshotWithInvalidFilterAndIsolateAffectedSubscription() {
        var faulty = snapshotEntry("snapshot-1", "faulty");
        faulty.get("resource", Document.class).get("spec", Document.class).get("subscription", Document.class)
                .append("trigger", new Document("advancedSelectionFilter",
                        new Document("foo", new Document("field", "$.a").append("value", "x"))));
        returnEntries(faulty, snapshotEntry("snapshot-1", "healthy"));

        var snapshot = loader.load(snapshotHead("snapshot-1", 2L));

        var filter = snapshot.getById("faulty").orElseThrow()
                .getSpec().getSubscription().getTrigger().getAdvancedSelectionFilter();
        assertInstanceOf(InvalidOperator.class, filter);
        assertFalse(filter.evaluate("{\"a\":\"x\"}").isMatch());
        assertTrue(snapshot.getById("healthy").isPresent());
    }

    @Test
    void shouldSkipInvalidEntriesWithinLimit() {
        var unmappable = snapshotEntry("snapshot-1", "unmappable");
        unmappable.put("resource", "not-a-document");
        var incomplete = snapshotEntry("snapshot-1", "incomplete");
        subscriptionOf(incomplete).remove("type");
        returnEntries(unmappable, incomplete, snapshotEntry("snapshot-1", "healthy"));

        var snapshot = tolerantLoader(2).load(snapshotHead("snapshot-1", 3L));

        assertEquals(2, snapshot.invalidEntryCount());
        assertTrue(snapshot.getById("healthy").isPresent());
        assertTrue(snapshot.getById("unmappable").isEmpty());
        assertTrue(snapshot.getById("incomplete").isEmpty());
    }

    @Test
    void shouldRejectDuplicateSubscriptionIdWhenNoInvalidEntriesAreAllowed() {
        returnEntries(snapshotEntry("snapshot-1", "duplicate"), snapshotEntry("snapshot-1", "duplicate"));

        var exception = assertThrows(SubscriptionCacheSnapshotException.class,
                () -> loader.load(snapshotHead("snapshot-1", 2L)));

        assertEquals("Duplicate subscription id: duplicate", exception.getMessage());
    }

    @Test
    void shouldSkipAllEntriesOfDuplicateSubscriptionId() {
        returnEntries(snapshotEntry("snapshot-1", "duplicate"), snapshotEntry("snapshot-1", "duplicate"),
                snapshotEntry("snapshot-1", "healthy"));

        var snapshot = tolerantLoader(10).load(snapshotHead("snapshot-1", 3L));

        assertEquals(2, snapshot.invalidEntryCount());
        assertTrue(snapshot.getById("duplicate").isEmpty());
        assertEquals(1, snapshot.findByEnvironmentAndEventType("production", "event-type").size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void shouldSkipValidEntrySharingItsIdWithInvalidEntry(boolean invalidFirst) {
        var valid = snapshotEntry("snapshot-1", "shared");
        var invalid = snapshotEntry("snapshot-1", "shared");
        subscriptionOf(invalid).remove("type");
        var shared = invalidFirst ? List.of(invalid, valid) : List.of(valid, invalid);
        returnEntries(shared.get(0), shared.get(1), snapshotEntry("snapshot-1", "healthy"));

        var snapshot = tolerantLoader(10).load(snapshotHead("snapshot-1", 3L));

        assertEquals(2, snapshot.invalidEntryCount());
        assertTrue(snapshot.getById("shared").isEmpty());
        assertTrue(snapshot.getById("healthy").isPresent());
    }

    @Test
    void shouldRejectSnapshotWithMoreInvalidEntriesThanAllowed() {
        var first = snapshotEntry("snapshot-1", "first");
        first.put("resource", "not-a-document");
        var second = snapshotEntry("snapshot-1", "second");
        subscriptionOf(second).remove("type");
        returnEntries(first, second, snapshotEntry("snapshot-1", "healthy"));

        var exception = assertThrows(SubscriptionCacheSnapshotException.class,
                () -> tolerantLoader(1).load(snapshotHead("snapshot-1", 3L)));

        assertEquals("More than 1 invalid subscription snapshot entries, last: "
                + "Invalid subscription document without id, environment or event type", exception.getMessage());
    }

    @Test
    void shouldStillRejectDocumentCountMismatchWhenSkippingInvalidEntries() {
        returnEntries(snapshotEntry("snapshot-1", "subscription-1"));

        assertThrows(SubscriptionCacheSnapshotException.class,
                () -> tolerantLoader(10).load(snapshotHead("snapshot-1", 2L)));
    }

    private MongoSubscriptionSnapshotLoader tolerantLoader(int maxInvalidEntries) {
        return new MongoSubscriptionSnapshotLoader(mongoTemplate, SNAPSHOT_COLLECTION, LOAD_TIMEOUT, maxInvalidEntries);
    }

    private static Document subscriptionOf(Document entry) {
        return entry.get("resource", Document.class).get("spec", Document.class).get("subscription", Document.class);
    }

    private record BlockedRead(CountDownLatch started, CountDownLatch interrupted, CountDownLatch release,
                               AtomicBoolean virtualThread) {
    }

    private BlockedRead blockReadUntilInterrupted() {
        var read = new BlockedRead(new CountDownLatch(1), new CountDownLatch(1), new CountDownLatch(1),
                new AtomicBoolean());
        returnEntries();
        doAnswer(invocation -> {
            read.virtualThread().set(Thread.currentThread().isVirtual());
            read.started().countDown();
            try {
                read.release().await(60, TimeUnit.SECONDS);
            } catch (InterruptedException exception) {
                read.interrupted().countDown();
                throw new IllegalStateException("read interrupted", exception);
            }
            return invocation.getArgument(0);
        }).when(findIterable).into(any());
        return read;
    }

    private void returnEntries(Document... entries) {
        when(mongoTemplate.getCollection(SNAPSHOT_COLLECTION)).thenReturn(collection);
        when(collection.find(any(Bson.class))).thenReturn(findIterable);
        when(findIterable.maxTime(anyLong(), any(TimeUnit.class))).thenReturn(findIterable);
        when(findIterable.into(any())).thenAnswer(invocation -> {
            Collection<Document> target = invocation.getArgument(0);
            target.addAll(List.of(entries));
            return target;
        });
    }

    private SubscriptionSnapshotHead snapshotHead(String snapshotId, long documentCount) {
        var head = new SubscriptionSnapshotHead();
        head.setSnapshotId(snapshotId);
        head.setDocumentCount(documentCount);
        head.setCreated(new Date(0));
        return head;
    }

    private Document snapshotEntry(String snapshotId, String subscriptionId) {
        var subscription = new Subscription();
        subscription.setSubscriptionId(subscriptionId);
        subscription.setType("event-type");
        var spec = new SubscriptionResourceSpec();
        spec.setEnvironment("production");
        spec.setSubscription(subscription);
        var resource = new SubscriptionResource();
        resource.setSpec(spec);
        try {
            return new Document("snapshotId", snapshotId)
                    .append("subscriptionId", subscriptionId)
                    .append("resource", Document.parse(
                            SubscriptionResourceJsonMapper.createObjectMapper().writeValueAsString(resource)));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException(exception);
        }
    }
}