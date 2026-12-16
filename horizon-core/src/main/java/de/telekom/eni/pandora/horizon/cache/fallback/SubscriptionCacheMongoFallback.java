// Copyright 2024 Deutsche Telekom IT GmbH
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.eni.pandora.horizon.cache.fallback;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.mongodb.MongoCommandException;
import com.mongodb.MongoTimeoutException;
import com.mongodb.client.model.Filters;
import de.telekom.eni.pandora.horizon.cache.util.Query;
import de.telekom.eni.pandora.horizon.cache.util.SubscriptionResourceJsonMapper;
import de.telekom.eni.pandora.horizon.exception.JsonCacheException;
import de.telekom.eni.pandora.horizon.kubernetes.resource.SubscriptionResource;
import de.telekom.eni.pandora.horizon.mongo.config.MongoProperties;
import de.telekom.eni.pandora.horizon.mongo.model.SubscriptionMongoDocument;
import lombok.extern.slf4j.Slf4j;
import org.bson.Document;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.mongodb.core.query.Criteria;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Reads subscriptions from MongoDB when Hazelcast is unavailable; documents are mapped with the Hazelcast Jackson
 * configuration (see {@link SubscriptionResourceJsonMapper}).
 */
@Slf4j
public class SubscriptionCacheMongoFallback implements JsonCacheFallback<SubscriptionResource> {

    static final String COLLECTION_NAME = SubscriptionMongoDocument.class
        .getAnnotation(org.springframework.data.mongodb.core.mapping.Document.class).collection();

    private static final long SKIPPED_DOCUMENT_LOG_INTERVAL_MILLIS = 60_000;
    private static final int MAX_TRACKED_SKIPPED_DOCUMENTS = 100;

    private final Map<String, Long> skippedDocumentLogTimes = new ConcurrentHashMap<>();

    private final MongoTemplate mongoTemplate;
    private final MongoProperties mongoProperties;
    private final SubscriptionResourceJsonMapper jsonMapper;

    public SubscriptionCacheMongoFallback(MongoTemplate mongoTemplate, MongoProperties mongoProperties,
                                          SubscriptionResourceJsonMapper jsonMapper) {
        this.mongoTemplate = mongoTemplate;
        this.mongoProperties = mongoProperties;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public Optional<SubscriptionResource> getByKey(String key) throws JsonCacheException {
        List<Document> docs = List.of();

        try {
            docs = mongoTemplate.execute(COLLECTION_NAME,
                collection -> collection.find(Filters.eq("_id", key)).into(new ArrayList<>()));
        } catch (MongoCommandException | MongoTimeoutException e) {
            log.error("MongoDB fallback error occurred executing query: ", e.getCause());
            if (mongoProperties.isRethrowExceptions()) {
                throw new RuntimeException(e.getCause());
            }
        }

        if (!docs.isEmpty() && docs.getFirst() != null) {
            SubscriptionResource resource;
            try {
                resource = jsonMapper.fromDocument(docs.getFirst());
            } catch (IllegalArgumentException exception) {
                // Same exception as JsonCacheService.getByKey for an unreadable Hazelcast entry.
                throw new JsonCacheException(String.format("Could not map %s from MongoDB collection %s to %s",
                    key, COLLECTION_NAME, SubscriptionResource.class.getName()), exception);
            }
            var result = Optional.of(resource);
            log.debug("MongoDB fallback getByKey result: {}", result);
            return result;
        }

        return Optional.empty();
    }

    @Override
    public List<SubscriptionResource> getQuery(Query query) {
        var criteria = Criteria.where("spec.subscription.type").is(query.getEventType());
        if (query.getEnvironment() != null) {
            criteria = criteria.and("spec.environment").is(query.getEnvironment());
        }
        var docs = mongoTemplate.find(org.springframework.data.mongodb.core.query.Query.query(criteria),
            Document.class, COLLECTION_NAME);
        var result = mapDocuments(docs);
        log.debug("MongoDB fallback getQuery result: {}", result);
        return result;
    }

    @Override
    public List<SubscriptionResource> getAll() {
        return mapDocuments(mongoTemplate.findAll(Document.class, COLLECTION_NAME));
    }

    /**
     * Converts MongoDB documents into subscription resources.
     *
     * <p>As in {@code JsonCacheService}, one unreadable document must not hide all other subscriptions of the result.
     * It is logged by {@code _id} only (the document holds customer data such as callback URLs), and a permanently
     * broken document at most once a minute.</p>
     */
    private List<SubscriptionResource> mapDocuments(List<Document> docs) {
        var result = new ArrayList<SubscriptionResource>(docs.size());
        for (var doc : docs) {
            try {
                result.add(jsonMapper.fromDocument(doc));
            } catch (IllegalArgumentException exception) {
                var id = String.valueOf(doc.get("_id"));
                if (shouldLogSkippedDocument(id)) {
                    log.error("Skipping unreadable document {} of MongoDB collection {}: {}", id, COLLECTION_NAME,
                        abbreviate(rootMessage(exception)));
                } else {
                    log.debug("Skipping unreadable document {} of MongoDB collection {}", id, COLLECTION_NAME);
                }
            }
        }
        return result;
    }

    private boolean shouldLogSkippedDocument(String id) {
        long now = System.currentTimeMillis();
        if (skippedDocumentLogTimes.size() >= MAX_TRACKED_SKIPPED_DOCUMENTS) {
            skippedDocumentLogTimes.clear();
        }
        var last = skippedDocumentLogTimes.get(id);
        if (last != null && now - last < SKIPPED_DOCUMENT_LOG_INTERVAL_MILLIS) {
            return false;
        }
        skippedDocumentLogTimes.put(id, now);
        return true;
    }

    // The Jackson message of the cause names the failing field; the wrapper message is generic.
    private static String rootMessage(Exception exception) {
        return exception.getCause() instanceof JsonProcessingException jsonException
            ? jsonException.getOriginalMessage()
            : exception.getMessage();
    }

    private static String abbreviate(String text) {
        return text == null || text.length() <= 200 ? text : text.substring(0, 200) + "...";
    }
}
