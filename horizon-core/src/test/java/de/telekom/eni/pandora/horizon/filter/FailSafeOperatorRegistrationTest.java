// Copyright 2024 Deutsche Telekom IT GmbH
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.eni.pandora.horizon.filter;

import com.hazelcast.core.HazelcastInstance;
import com.hazelcast.core.HazelcastJsonValue;
import com.hazelcast.map.IMap;
import de.telekom.eni.pandora.horizon.autoconfigure.KubernetesClientConfiguration;
import de.telekom.eni.pandora.horizon.autoconfigure.cache.JsonCacheAutoconfiguration;
import de.telekom.eni.pandora.horizon.cache.util.Query;
import de.telekom.eni.pandora.horizon.kubernetes.resource.SubscriptionResource;
import de.telekom.eni.pandora.horizon.kubernetes.resource.SubscriptionTrigger;
import de.telekom.eni.pandora.horizon.mongo.config.MongoProperties;
import de.telekom.eni.pandora.horizon.mongo.repository.SubscriptionsMongoRepo;
import io.fabric8.kubernetes.client.utils.Serialization;
import org.junit.jupiter.api.Test;
import org.springframework.context.ApplicationEventPublisher;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Guards the two places that must register {@link FailSafeOperatorModule}. Reverting either one
 * brings back the failure where one invalid filter breaks the whole subscription query.
 */
class FailSafeOperatorRegistrationTest {

    private static final String INVALID_FILTER = "{\"op\":\"eq\",\"field\":\"data.a\",\"value\":\"x\"}";

    @Test
    @SuppressWarnings("unchecked")
    void subscriptionCacheMapperToleratesInvalidFilter() throws Exception {
        var hazelcast = mock(HazelcastInstance.class);
        IMap<String, HazelcastJsonValue> map = mock(IMap.class);
        when(hazelcast.<String, HazelcastJsonValue>getMap("subscriptions.subscriber.horizon.telekom.de.v1")).thenReturn(map);
        when(map.entrySet(any(com.hazelcast.query.Predicate.class))).thenReturn(new LinkedHashSet<>(List.of(
                Map.entry("faulty", new HazelcastJsonValue("{\"spec\":{\"subscription\":{\"subscriptionId\":\"faulty\",\"trigger\":{\"advancedSelectionFilter\":" + INVALID_FILTER + "}}}}")),
                Map.entry("other", new HazelcastJsonValue("{\"spec\":{\"subscription\":{\"subscriptionId\":\"other\"}}}")))));

        var cache = new JsonCacheAutoconfiguration().subscriptionCache(
                hazelcast, mock(ApplicationEventPublisher.class), mock(SubscriptionsMongoRepo.class), new MongoProperties());

        var result = cache.getQuery(Query.builder(SubscriptionResource.class).addMatcher("spec.subscription.type", "t").build());

        assertEquals(2, result.size());
        assertInstanceOf(InvalidOperator.class, result.getFirst().getSpec().getSubscription().getTrigger().getAdvancedSelectionFilter());
    }

    @Test
    void kubernetesClientMapperToleratesInvalidFilter() throws Exception {
        try (var ignored = new KubernetesClientConfiguration().kubernetesClient()) {
            var trigger = Serialization.jsonMapper().readValue("{\"advancedSelectionFilter\":" + INVALID_FILTER + "}", SubscriptionTrigger.class);

            assertInstanceOf(InvalidOperator.class, trigger.getAdvancedSelectionFilter());
        }
    }
}
