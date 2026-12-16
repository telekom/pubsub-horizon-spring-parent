// Copyright 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.eni.pandora.horizon.cache.util;

import com.fasterxml.jackson.databind.ObjectMapper;
import de.telekom.eni.pandora.horizon.kubernetes.resource.Subscription;
import de.telekom.eni.pandora.horizon.kubernetes.resource.SubscriptionResource;
import de.telekom.eni.pandora.horizon.kubernetes.resource.SubscriptionResourceSpec;
import de.telekom.eni.pandora.horizon.kubernetes.resource.SubscriptionTrigger;
import de.telekom.jsonfilter.operator.comparison.EqualsOperator;
import de.telekom.jsonfilter.operator.comparison.GreaterEqualOperator;
import de.telekom.jsonfilter.operator.logic.AndOperator;
import org.bson.Document;
import org.bson.types.Decimal128;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class SubscriptionResourceJsonMapperTest {

    private static final String CREATED_AT = "2026-09-30T12:30:00Z";

    private final ObjectMapper objectMapper = SubscriptionResourceJsonMapper.createObjectMapper();
    private final SubscriptionResourceJsonMapper jsonMapper = new SubscriptionResourceJsonMapper(objectMapper);

    @Test
    void mapsMongoDocumentLikeHazelcastJson() throws Exception {
        var json = objectMapper.writeValueAsString(subscriptionWithFilters());
        var fromHazelcast = objectMapper.readValue(json, SubscriptionResource.class);

        var document = Document.parse(json);
        document.put("_id", new ObjectId());

        assertSameContent(fromHazelcast, jsonMapper.fromDocument(document));
    }

    @Test
    void convertsBsonTypesToPlainJsonValues() throws Exception {
        var json = objectMapper.writeValueAsString(subscriptionWithFilters());
        var fromHazelcast = objectMapper.readValue(json, SubscriptionResource.class);

        // Types a BSON writer may produce for the same CR: dates, int64 and decimal128 instead of JSON strings/ints.
        var document = (Document) toBsonTypes(Document.parse(json));
        var subscription = document.get("spec", Document.class).get("subscription", Document.class);
        subscription.put("createdAt", Date.from(Instant.parse(CREATED_AT)));
        subscription.put("retryableStatusCodes", List.of(429L, 503L));

        assertSameContent(fromHazelcast, jsonMapper.fromDocument(document));
    }

    @Test
    void mapsIntegralDoublesLikeHazelcastJson() throws Exception {
        var json = objectMapper.writeValueAsString(subscriptionWithFilters());
        var fromHazelcast = objectMapper.readValue(json, SubscriptionResource.class);

        // A publisher may store integral numbers as BSON doubles (e.g. 12.0), while its Hazelcast JSON contains 12.
        var document = (Document) toDoubles(Document.parse(json));

        assertSameContent(fromHazelcast, jsonMapper.fromDocument(document));
    }

    @Test
    void keepsFractionalDoubles() throws Exception {
        var json = objectMapper.writeValueAsString(subscriptionWithFilters(12.5));
        var fromHazelcast = objectMapper.readValue(json, SubscriptionResource.class);

        assertSameContent(fromHazelcast, jsonMapper.fromDocument(Document.parse(json)));
    }

    // Expected values are the output of Go's encoding/json, which writes the Hazelcast JSON.
    @ParameterizedTest
    @CsvSource({
        "999999999999999.0, 999999999999999",
        "1.7E15, 1700000000000000",
        "1.2345678901234568E18, 1234567890123456800",
        "1.0E20, 100000000000000000000",
        "1.0E21, 1e+21"
    })
    void mapsLargeDoublesLikeGoJsonInHazelcast(double storedValue, String hazelcastJson) throws Exception {
        var json = """
            {"spec":{"environment":"e","subscription":{"subscriptionId":"s","type":"t",
            "trigger":{"advancedSelectionFilter":{"eq":{"field":"$.x","value":%s}}}}}}""";
        var fromHazelcast = objectMapper.readValue(json.formatted(hazelcastJson), SubscriptionResource.class);

        var document = Document.parse(json.formatted("0"));
        document.get("spec", Document.class).get("subscription", Document.class).get("trigger", Document.class)
            .get("advancedSelectionFilter", Document.class).get("eq", Document.class).put("value", storedValue);

        assertSameContent(fromHazelcast, jsonMapper.fromDocument(document));
    }

    @Test
    void rejectsDocumentsThatCannotBeMapped() {
        var document = new Document("spec", new Document("subscription", new Document("retryableStatusCodes", "no list")));

        assertThrows(IllegalArgumentException.class, () -> jsonMapper.fromDocument(document));
    }

    private void assertSameContent(SubscriptionResource expected, SubscriptionResource actual) throws Exception {
        assertEquals(objectMapper.readTree(objectMapper.writeValueAsString(expected)),
            objectMapper.readTree(objectMapper.writeValueAsString(actual)));
    }

    private static Object toBsonTypes(Object node) {
        if (node instanceof Document document) {
            document.replaceAll((key, value) -> toBsonTypes(value));
            return document;
        }
        if (node instanceof List<?> list) {
            return list.stream().map(SubscriptionResourceJsonMapperTest::toBsonTypes).toList();
        }
        if (node instanceof Integer number) {
            return new Decimal128(BigDecimal.valueOf(number));
        }
        return node;
    }

    private static Object toDoubles(Object node) {
        if (node instanceof Document document) {
            document.replaceAll((key, value) -> toDoubles(value));
            return document;
        }
        if (node instanceof List<?> list) {
            return list.stream().map(SubscriptionResourceJsonMapperTest::toDoubles).toList();
        }
        if (node instanceof Integer number) {
            return number.doubleValue();
        }
        return node;
    }

    private static SubscriptionResource subscriptionWithFilters() {
        return subscriptionWithFilters(12);
    }

    private static <T extends Comparable<T>> SubscriptionResource subscriptionWithFilters(T threshold) {
        var trigger = new SubscriptionTrigger();
        trigger.setResponseFilter(List.of("$.data.id"));
        trigger.setSelectionFilter(Map.of("type", "order"));
        trigger.setAdvancedSelectionFilter(new AndOperator(List.of(
            new EqualsOperator<>("$.foo", "bar"),
            new GreaterEqualOperator<>("$.number", threshold))));

        var subscription = new Subscription();
        subscription.setSubscriptionId("subscription-id");
        subscription.setSubscriberId("subscriber-id");
        subscription.setPublisherId("publisher-id");
        subscription.setAdditionalPublisherIds(List.of("other-publisher"));
        subscription.setCreatedAt(CREATED_AT);
        subscription.setTrigger(trigger);
        subscription.setType("de.telekom.test.v1");
        subscription.setCallback("https://example.test/callback");
        subscription.setDeliveryType("callback");
        subscription.setCircuitBreakerOptOut(true);
        subscription.setRetryableStatusCodes(List.of(429, 503));

        var spec = new SubscriptionResourceSpec();
        spec.setEnvironment("integration");
        spec.setSubscription(subscription);

        var resource = new SubscriptionResource();
        resource.setSpec(spec);
        return resource;
    }
}
