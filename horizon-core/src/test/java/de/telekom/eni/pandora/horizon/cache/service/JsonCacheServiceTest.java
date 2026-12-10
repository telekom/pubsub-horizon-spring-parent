// Copyright 2024 Deutsche Telekom IT GmbH
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.eni.pandora.horizon.cache.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hazelcast.client.HazelcastClientOfflineException;
import com.hazelcast.core.HazelcastInstance;
import com.hazelcast.core.HazelcastJsonValue;
import com.hazelcast.map.IMap;
import de.telekom.eni.pandora.horizon.cache.fallback.SubscriptionCacheMongoFallback;
import de.telekom.eni.pandora.horizon.cache.util.Query;
import de.telekom.eni.pandora.horizon.cache.util.SubscriptionResourceJsonMapper;
import de.telekom.eni.pandora.horizon.exception.JsonCacheException;
import de.telekom.eni.pandora.horizon.filter.FailSafeOperatorModule;
import de.telekom.eni.pandora.horizon.filter.InvalidOperator;
import de.telekom.eni.pandora.horizon.kubernetes.resource.Subscription;
import de.telekom.eni.pandora.horizon.kubernetes.resource.SubscriptionResource;
import de.telekom.eni.pandora.horizon.kubernetes.resource.SubscriptionResourceSpec;
import de.telekom.eni.pandora.horizon.model.dummy.CacheDummy;
import de.telekom.eni.pandora.horizon.mongo.config.MongoProperties;
import de.telekom.eni.pandora.horizon.mongo.model.SubscriptionMongoDocument;
import org.bson.Document;
import de.telekom.eni.pandora.horizon.mongo.repository.SubscriptionsMongoRepo;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.mongodb.core.CollectionCallback;
import org.springframework.data.mongodb.core.MongoTemplate;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class JsonCacheServiceTest {

    private HazelcastInstance hazelcastInstance;
    private MongoTemplate mongoTemplate;
    private JsonCacheService<SubscriptionResource> jsonCacheService;

    private static final String TEST_MAP_NAME = "testMap";
    private static final String TEST_SUBSCRIPTION_ID = "123";
    private static final String TEST_SUBSCRIPTION_TYPE = "testSubscriptionType";
    private static final MongoProperties mongoProperties = new MongoProperties();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        hazelcastInstance = mock(HazelcastInstance.class);
        mongoTemplate = mock(MongoTemplate.class);
        IMap<String, HazelcastJsonValue> mockMap = mock(IMap.class);

        jsonCacheService = new JsonCacheService<>(
                SubscriptionResource.class,
                mockMap,
                new ObjectMapper(),
                hazelcastInstance,
                TEST_MAP_NAME
        );
        jsonCacheService.setJsonCacheFallback(new SubscriptionCacheMongoFallback(mongoTemplate, mongoProperties,
                new SubscriptionResourceJsonMapper()));
    }

    @Test
    @SuppressWarnings("unchecked")
    void testGetQueryHazelcastAvailable() throws JsonCacheException {

        // Prepare test data and simulate Hazelcast
        IMap<String, HazelcastJsonValue> mockMap = mock(IMap.class);
        when(hazelcastInstance.<String, HazelcastJsonValue>getMap(TEST_MAP_NAME)).thenReturn(mockMap);

        HazelcastJsonValue mockValue = new HazelcastJsonValue("{\"spec\":{\"subscription\":{\"subscriptionId\":\"123\"}}}");
        Query query = Query.builder(SubscriptionResource.class)
                .addMatcher("spec.subscription.subscriptionId", TEST_SUBSCRIPTION_ID)
                .build();

        when(mockMap.entrySet(query.toSqlPredicate())).thenReturn(entries(mockValue));
        when(mockMap.size()).thenReturn(1);

        // Call method to test
        List<SubscriptionResource> result = jsonCacheService.getQuery(query);

        // Verify results
        verify(hazelcastInstance, times(1)).getMap(TEST_MAP_NAME);
        verify(mockMap, times(1)).entrySet(query.toSqlPredicate());
        assertFalse(result.isEmpty(), "Result should be filled");
        assertEquals(TEST_SUBSCRIPTION_ID, result.getFirst().getSpec().getSubscription().getSubscriptionId(), "SubscriptionId should match");
    }

    @Test
    @SuppressWarnings("unchecked")
    void testGetQueryReturnsAllSubscriptionsWhenOneHasInvalidFilter() throws JsonCacheException {
        IMap<String, HazelcastJsonValue> mockMap = mock(IMap.class);
        when(hazelcastInstance.<String, HazelcastJsonValue>getMap(TEST_MAP_NAME)).thenReturn(mockMap);
        when(mockMap.size()).thenReturn(2);

        var healthy = new HazelcastJsonValue("{\"spec\":{\"subscription\":{\"subscriptionId\":\"healthy\",\"trigger\":{\"advancedSelectionFilter\":{\"eq\":{\"field\":\"data.a\",\"value\":\"x\"}}}}}}");
        var faulty = new HazelcastJsonValue("{\"spec\":{\"subscription\":{\"subscriptionId\":\"faulty\",\"trigger\":{\"advancedSelectionFilter\":{\"op\":\"eq\",\"field\":\"data.a\",\"value\":\"x\"}}}}}");
        Query query = Query.builder(SubscriptionResource.class)
                .addMatcher("spec.subscription.type", TEST_SUBSCRIPTION_TYPE)
                .build();
        when(mockMap.entrySet(query.toSqlPredicate())).thenReturn(entries(faulty, healthy));

        var service = new JsonCacheService<>(
                SubscriptionResource.class,
                mockMap,
                new ObjectMapper().registerModule(new FailSafeOperatorModule()),
                hazelcastInstance,
                TEST_MAP_NAME
        );

        List<SubscriptionResource> result = service.getQuery(query);

        assertEquals(2, result.size(), "A faulty filter must not remove any subscription from the result");
        var faultyFilter = result.get(0).getSpec().getSubscription().getTrigger().getAdvancedSelectionFilter();
        var healthyFilter = result.get(1).getSpec().getSubscription().getTrigger().getAdvancedSelectionFilter();
        assertInstanceOf(InvalidOperator.class, faultyFilter);
        assertFalse(faultyFilter.evaluate("{\"data\":{\"a\":\"x\"}}").isMatch());
        assertTrue(healthyFilter.evaluate("{\"data\":{\"a\":\"x\"}}").isMatch());
    }

    @Test
    @SuppressWarnings("unchecked")
    void testGetQuerySkipsEntriesThatCannotBeRead() throws JsonCacheException {
        IMap<String, HazelcastJsonValue> mockMap = mock(IMap.class);
        when(hazelcastInstance.<String, HazelcastJsonValue>getMap(TEST_MAP_NAME)).thenReturn(mockMap);
        when(mockMap.size()).thenReturn(3);

        // deeper than Jackson's nesting limit, the filter deserializer never gets a chance to isolate it
        var tooDeep = "{\"and\":[".repeat(1100) + "{\"eq\":{\"field\":\"a\",\"value\":1}}" + "]}".repeat(1100);
        var deepEntry = new HazelcastJsonValue("{\"spec\":{\"subscription\":{\"subscriptionId\":\"deep\",\"trigger\":{\"advancedSelectionFilter\":" + tooDeep + "}}}}");
        var brokenEntry = new HazelcastJsonValue("{\"spec\":");
        var healthy = new HazelcastJsonValue("{\"spec\":{\"subscription\":{\"subscriptionId\":\"healthy\"}}}");
        Query query = Query.builder(SubscriptionResource.class)
                .addMatcher("spec.subscription.type", TEST_SUBSCRIPTION_TYPE)
                .build();
        when(mockMap.entrySet(query.toSqlPredicate())).thenReturn(entries(deepEntry, brokenEntry, healthy));

        var service = new JsonCacheService<>(
                SubscriptionResource.class,
                mockMap,
                new ObjectMapper().registerModule(new FailSafeOperatorModule()),
                hazelcastInstance,
                TEST_MAP_NAME
        );

        List<SubscriptionResource> result = service.getQuery(query);

        assertEquals(1, result.size());
        assertEquals("healthy", result.getFirst().getSpec().getSubscription().getSubscriptionId());
    }

    @Test
    @SuppressWarnings("unchecked")
    void testSkippedEntryIsLoggedByKeyWithoutJsonAndOncePerMinute() throws JsonCacheException {
        IMap<String, HazelcastJsonValue> mockMap = mock(IMap.class);
        when(hazelcastInstance.<String, HazelcastJsonValue>getMap(TEST_MAP_NAME)).thenReturn(mockMap);
        when(mockMap.size()).thenReturn(1);
        // unreadable because of the unknown enum value, the JSON holds a secret that must not reach the log
        var broken = new HazelcastJsonValue("{\"spec\":{\"subscription\":{\"subscriptionId\":\"s\",\"callback\":\"https://example.org/?token=SECRET\",\"trigger\":{\"responseFilterMode\":\"NOPE\"}}}}");
        Query query = Query.builder(SubscriptionResource.class)
                .addMatcher("spec.subscription.type", TEST_SUBSCRIPTION_TYPE)
                .build();
        when(mockMap.entrySet(query.toSqlPredicate())).thenReturn(Set.of(Map.entry("broken-key", broken)));
        var service = new JsonCacheService<>(SubscriptionResource.class, mockMap, new ObjectMapper(), hazelcastInstance, TEST_MAP_NAME);

        var logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger(JsonCacheService.class);
        var appender = new ListAppender<ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            service.getQuery(query);
            service.getQuery(query);
        } finally {
            logger.detachAppender(appender);
        }

        var errors = appender.list.stream().filter(e -> e.getLevel() == Level.ERROR).toList();
        assertEquals(1, errors.size(), "A permanently broken entry must be logged once, not once per query");
        var message = errors.getFirst().getFormattedMessage();
        assertTrue(message.contains("broken-key"), message);
        assertFalse(message.contains("SECRET"), message);
        assertFalse(message.contains("example.org"), message);
    }

    @Test
    void testGetQueryFallback() throws JsonCacheException {

        // Prepare test data and simulate Hazelcast map unavailability
        when(hazelcastInstance.getMap(TEST_MAP_NAME)).thenThrow(new HazelcastClientOfflineException());
        SubscriptionMongoDocument mockDocument = createMockSubscriptionDocument(TEST_SUBSCRIPTION_ID, TEST_SUBSCRIPTION_TYPE);
        stubMongoFind(mockDocument);

        // Call method to test
        Query query = Query.builder(SubscriptionMongoDocument.class)
                .addMatcher("spec.subscription.type", TEST_SUBSCRIPTION_TYPE)
                .build();

        List<SubscriptionResource> cacheResult = jsonCacheService.getQuery(query);

        // Verify result
        verify(hazelcastInstance, times(1)).getMap(TEST_MAP_NAME);
        verify(mongoTemplate, times(1)).find(anyMongoQuery(), eq(Document.class), anyString());
        assertFalse(cacheResult.isEmpty(), "Result should be filled");
        assertEquals(TEST_SUBSCRIPTION_ID, cacheResult.getFirst().getSpec().getSubscription().getSubscriptionId(), "SubscriptionId should match");
    }

    @Test
    void testGetByKeyHazelcastAvailable() throws JsonCacheException {

        // Prepare test data and simulate Hazelcast
        // noinspection unchecked
        IMap<String, HazelcastJsonValue> mockMap = mock(IMap.class);
        when(hazelcastInstance.<String, HazelcastJsonValue>getMap(TEST_MAP_NAME)).thenReturn(mockMap);

        HazelcastJsonValue mockValue = new HazelcastJsonValue("{\"spec\":{\"subscription\":{\"subscriptionId\":\"123\"}}}");
        when(mockMap.get(TEST_SUBSCRIPTION_ID)).thenReturn(mockValue);
        when(mockMap.size()).thenReturn(1);

        // Call method to test
        Optional<SubscriptionResource> result = jsonCacheService.getByKey(TEST_SUBSCRIPTION_ID);

        // Verify results
        verify(hazelcastInstance, times(1)).getMap(TEST_MAP_NAME);
        verify(mockMap, times(1)).get(TEST_SUBSCRIPTION_ID);
        assertFalse(result.isEmpty(), "Result should be filled");
        assertEquals(TEST_SUBSCRIPTION_ID, result.get().getSpec().getSubscription().getSubscriptionId(), "SubscriptionId should match");
    }

    @Test
    void testGetByKeyFallback() throws JsonCacheException {

        // Prepare test data and simulate Hazelcast map unavailability
        SubscriptionMongoDocument mockDocument = createMockSubscriptionDocument(TEST_SUBSCRIPTION_ID, TEST_SUBSCRIPTION_TYPE);
        when(hazelcastInstance.getMap(TEST_MAP_NAME)).thenThrow(new HazelcastClientOfflineException());
        stubMongoFindById(mockDocument);

        // Call method to test
        Optional<SubscriptionResource> result = jsonCacheService.getByKey(TEST_SUBSCRIPTION_ID);

        // Verify result
        verify(hazelcastInstance, times(1)).getMap(TEST_MAP_NAME);
        verify(mongoTemplate, times(1)).execute(anyString(), any(CollectionCallback.class));
        assertTrue(result.isPresent(), "Result should be present");
        assertEquals(TEST_SUBSCRIPTION_ID, result.get().getSpec().getSubscription().getSubscriptionId(), "SubscriptionId should match");
    }

    @Test
    @SuppressWarnings("unchecked")
    void testGetAllHazelcastAvailable() throws JsonCacheException {

        // Prepare test data and simulate Hazelcast
        IMap<String, HazelcastJsonValue> mockMap = mock(IMap.class);
        when(hazelcastInstance.<String, HazelcastJsonValue>getMap(TEST_MAP_NAME)).thenReturn(mockMap);

        HazelcastJsonValue mockValue = new HazelcastJsonValue("{\"spec\":{\"subscription\":{\"subscriptionId\":\"123\"}}}");
        when(mockMap.entrySet()).thenReturn(entries(mockValue));
        when(mockMap.size()).thenReturn(1);

        // Call method to test
        List<SubscriptionResource> result = jsonCacheService.getAll();

        // Verify results
        verify(hazelcastInstance, times(1)).getMap(TEST_MAP_NAME);
        verify(mockMap, times(1)).entrySet();
        assertFalse(result.isEmpty(), "Result should be filled");
        assertEquals(TEST_SUBSCRIPTION_ID, result.getFirst().getSpec().getSubscription().getSubscriptionId(), "SubscriptionId should match");
    }

    @Test
    void testGetAllFallback() throws JsonCacheException {

        // Prepare test data and simulate Hazelcast map unavailability
        SubscriptionMongoDocument mockDocument = createMockSubscriptionDocument(TEST_SUBSCRIPTION_ID, TEST_SUBSCRIPTION_TYPE);
        when(hazelcastInstance.getMap(TEST_MAP_NAME)).thenThrow(new HazelcastClientOfflineException());
        when(mongoTemplate.findAll(eq(Document.class), anyString())).thenReturn(List.of(toDocument(mockDocument)));

        // Call method to test
        List<SubscriptionResource> result = jsonCacheService.getAll();

        // Verify result
        verify(hazelcastInstance, times(1)).getMap(TEST_MAP_NAME);
        verify(mongoTemplate, times(1)).findAll(eq(Document.class), anyString());
        assertFalse(result.isEmpty(), "Result should be filled");
        assertEquals(TEST_SUBSCRIPTION_ID, result.getFirst().getSpec().getSubscription().getSubscriptionId(), "SubscriptionId should match");
    }

    @Test
    void testRemove() {

        //Prepare test data
        String testKey = "testKey";

        // Call method to test
        jsonCacheService.remove(testKey);

        // Verify that the hazelcast remove method was called
        verify(jsonCacheService.getMap(), times(1)).remove(testKey);
    }

    @Test
    void testSet() throws JsonCacheException, JsonProcessingException {

        // Prepare test data
        var cacheObject = new CacheDummy("bar");
        var expectedJsonValue = new HazelcastJsonValue(new ObjectMapper().writeValueAsString(cacheObject));
        String key = "foo";

        // Call method to test
        jsonCacheService.set(key, cacheObject);

        // Verify results
        ArgumentCaptor<HazelcastJsonValue> captor = ArgumentCaptor.forClass(HazelcastJsonValue.class);
        verify(jsonCacheService.getMap(), times(1)).set(eq(key), captor.capture());
        HazelcastJsonValue actualJsonValue = captor.getValue();
        assertEquals(expectedJsonValue.getValue(), actualJsonValue.getValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void testGetCacheMap() throws JsonCacheException {
        
        // Prepare test data and simulate Hazelcast
        IMap<String, HazelcastJsonValue> mockMap = mock(IMap.class);
        when(hazelcastInstance.<String, HazelcastJsonValue>getMap(TEST_MAP_NAME)).thenReturn(mockMap);
        when(mockMap.size()).thenReturn(1);

        // Call method to test indirectly, because its private
        Optional<SubscriptionResource> result = jsonCacheService.getByKey(TEST_SUBSCRIPTION_ID);

        // Verify results
        verify(hazelcastInstance, times(1)).getMap(TEST_MAP_NAME);
        assertNotNull(result, "Map should be filled");
    }

    @Test
    void testGetCacheMapFallback() throws JsonCacheException {

        // Prepare test data and simulate Hazelcast
        SubscriptionMongoDocument mockDocument = createMockSubscriptionDocument(TEST_SUBSCRIPTION_ID, TEST_SUBSCRIPTION_TYPE);
        when(hazelcastInstance.getMap(TEST_MAP_NAME)).thenThrow(new HazelcastClientOfflineException());
        stubMongoFindById(mockDocument);

        // Call method to test indirectly, because its private
        Optional<SubscriptionResource> result = jsonCacheService.getByKey(TEST_SUBSCRIPTION_ID);

        // Verify results
        verify(hazelcastInstance, times(1)).getMap(TEST_MAP_NAME);
        assertNotNull(result, "Map should be filled");
    }

    @Test
    @SuppressWarnings("unchecked")
    void shouldBeReadyWithoutCheckingMongoWhenHazelcastIsAvailable() {
        IMap<String, HazelcastJsonValue> mockMap = mock(IMap.class);
        when(hazelcastInstance.<String, HazelcastJsonValue>getMap(TEST_MAP_NAME)).thenReturn(mockMap);

        assertTrue(jsonCacheService.isReady());

        verify(mongoTemplate, never()).exists(anyMongoQuery(), anyString());
    }

    @Test
    void shouldBeReadyWhenHazelcastIsUnavailableAndMongoIsReachable() {
        when(hazelcastInstance.getMap(TEST_MAP_NAME)).thenThrow(new HazelcastClientOfflineException());

        assertTrue(jsonCacheService.isReady());

        verify(mongoTemplate).exists(anyMongoQuery(), anyString());
    }

    @Test
    void shouldNotBeReadyWhenHazelcastAndMongoAreUnavailable() {
        when(hazelcastInstance.getMap(TEST_MAP_NAME)).thenThrow(new HazelcastClientOfflineException());
        when(mongoTemplate.exists(anyMongoQuery(), anyString())).thenThrow(new IllegalStateException("MongoDB unavailable"));

        assertFalse(jsonCacheService.isReady());
    }

    @Test
    @SuppressWarnings("unchecked")
    void testMapSubscriptions() throws JsonCacheException, JsonProcessingException {

        // Prepare test data and simulate Hazelcast
        IMap<String, HazelcastJsonValue> mockMap = mock(IMap.class);
        when(hazelcastInstance.<String, HazelcastJsonValue>getMap(TEST_MAP_NAME)).thenReturn(mockMap);

        SubscriptionMongoDocument mongoDocument = createMockSubscriptionDocument("subscription-123", "subscription-type");
        String jsonString = new ObjectMapper().writeValueAsString(mongoDocument);
        HazelcastJsonValue hazelcastJsonValue = new HazelcastJsonValue(jsonString);

        Query query = Query.builder(SubscriptionResource.class)
                .addMatcher("spec.subscription.subscriptionId", TEST_SUBSCRIPTION_ID)
                .build();

        when(mockMap.entrySet(query.toSqlPredicate())).thenReturn(entries(hazelcastJsonValue));
        when(mockMap.size()).thenReturn(1);

        // Call method getQuery to map cache subscriptions
        List<SubscriptionResource> result = jsonCacheService.getQuery(query);

        // Verify results
        assertFalse(result.isEmpty(), "Result should be filled");
        assertEquals(1, result.size(), "Size should be 1");
        assertInstanceOf(SubscriptionResource.class, result.getFirst(), "Result should be of type SubscriptionResource");

        var mockSubscription = mongoDocument.getSpec().getSubscription();
        var resultSubscription = result.getFirst().getSpec().getSubscription();

        assertEquals(mockSubscription.getSubscriptionId(), resultSubscription.getSubscriptionId(), "SubscriptionId should match");
        assertEquals(mockSubscription.getSubscriberId(), resultSubscription.getSubscriberId(), "SubscriberId should match");
        assertEquals(mockSubscription.getPublisherId(), resultSubscription.getPublisherId(), "PublisherId should match");
        assertEquals(mockSubscription.getDeliveryType(), resultSubscription.getDeliveryType(), "DeliveryType should match");
        assertEquals(mockSubscription.getType(), resultSubscription.getType(), "Type should match");
        assertEquals(mockSubscription.getCallback(), resultSubscription.getCallback(), "Callback should match");
    }

    @Test
    void testMapSubscriptionsFallback() throws JsonCacheException {

        // Prepare test data and simulate Hazelcast map unavailability
        when(hazelcastInstance.getMap(TEST_MAP_NAME)).thenThrow(new HazelcastClientOfflineException());
        SubscriptionMongoDocument mockDocument = createMockSubscriptionDocument(TEST_SUBSCRIPTION_ID, TEST_SUBSCRIPTION_TYPE);
        stubMongoFind(mockDocument);

        // Call method getQuery to map subscriptions for fallback scenario
        Query query = Query.builder(SubscriptionMongoDocument.class)
                .addMatcher("spec.subscription.type" , TEST_SUBSCRIPTION_TYPE)
                .build();
        List<SubscriptionResource> result = jsonCacheService.getQuery(query);

        // Verify results
        assertNotNull(result, "Result should be filled");
        assertEquals(1, result.size(), "Size should be 1");
        assertInstanceOf(SubscriptionResource.class, result.getFirst(), "Result should be of type SubscriptionResource");

        var mockSubscription = mockDocument.getSpec().getSubscription();
        var resultSubscription = result.getFirst().getSpec().getSubscription();

        assertEquals(mockSubscription.getSubscriptionId(), resultSubscription.getSubscriptionId(), "SubscriptionId should match");
        assertEquals(mockSubscription.getSubscriberId(), resultSubscription.getSubscriberId(), "SubscriberId should match");
        assertEquals(mockSubscription.getPublisherId(), resultSubscription.getPublisherId(), "PublisherId should match");
        assertEquals(mockSubscription.getDeliveryType(), resultSubscription.getDeliveryType(), "DeliveryType should match");
        assertEquals(mockSubscription.getType(), resultSubscription.getType(), "Type should match");
        assertEquals(mockSubscription.getCallback(), resultSubscription.getCallback(), "Callback should match");

    }

    private void stubMongoFind(SubscriptionMongoDocument document) {
        when(mongoTemplate.find(anyMongoQuery(), eq(Document.class), anyString()))
                .thenReturn(List.of(toDocument(document)));
    }

    @SuppressWarnings("unchecked")
    private void stubMongoFindById(SubscriptionMongoDocument document) {
        when(mongoTemplate.execute(anyString(), any(CollectionCallback.class)))
                .thenReturn(new ArrayList<>(List.of(toDocument(document))));
    }

    private static org.springframework.data.mongodb.core.query.Query anyMongoQuery() {
        return any(org.springframework.data.mongodb.core.query.Query.class);
    }

    private static Document toDocument(SubscriptionMongoDocument document) {
        try {
            return Document.parse(SubscriptionResourceJsonMapper.createObjectMapper().writeValueAsString(document));
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException(exception);
        }
    }

    // Helper method to create a mock SubscriptionMongoDocument
    @SuppressWarnings("SameParameterValue")
    private SubscriptionMongoDocument createMockSubscriptionDocument(String subscriptionId, String type) {
        SubscriptionMongoDocument document = new SubscriptionMongoDocument();
        SubscriptionResourceSpec spec = new SubscriptionResourceSpec();
        Subscription subscription = new Subscription();
        subscription.setSubscriptionId(subscriptionId);
        subscription.setType(type);
        subscription.setDeliveryType("callback");
        subscription.setCallback("http://callback.url");
        subscription.setSubscriberId("testSubscriberId");
        subscription.setPublisherId("testPublisherId");
        spec.setSubscription(subscription);
        document.setSpec(spec);
        return document;
    }

    private static Set<Map.Entry<String, HazelcastJsonValue>> entries(HazelcastJsonValue... values) {
        var result = new LinkedHashSet<Map.Entry<String, HazelcastJsonValue>>();
        for (int i = 0; i < values.length; i++) {
            result.add(Map.entry("key-" + i, values[i]));
        }
        return result;
    }
}
