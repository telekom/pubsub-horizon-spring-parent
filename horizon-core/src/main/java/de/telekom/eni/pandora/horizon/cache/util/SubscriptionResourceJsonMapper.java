// Copyright 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.eni.pandora.horizon.cache.util;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.telekom.eni.pandora.horizon.filter.FailSafeOperatorModule;
import de.telekom.eni.pandora.horizon.kubernetes.resource.SubscriptionResource;
import org.bson.Document;
import org.bson.json.JsonMode;
import org.bson.json.JsonWriterSettings;
import org.bson.json.StrictJsonWriter;

import java.math.BigDecimal;
import java.time.Instant;

/**
 * Maps subscriptions stored in MongoDB with the same Jackson configuration that is used for subscriptions in Hazelcast,
 * so that all read paths produce identical {@link SubscriptionResource} objects.
 */
public final class SubscriptionResourceJsonMapper {

    // Go's encoding/json, which writes the Hazelcast JSON, writes integral float64 values below 1e21 as plain integers.
    private static final double MAX_PLAIN_INTEGRAL_DOUBLE = 1e21;

    // Plain JSON values as in the Hazelcast JSON written by the publisher, not MongoDB extended JSON.
    private static final JsonWriterSettings JSON_SETTINGS = JsonWriterSettings.builder()
        .outputMode(JsonMode.RELAXED)
        .dateTimeConverter((value, writer) -> writer.writeString(Instant.ofEpochMilli(value).toString()))
        .int64Converter((value, writer) -> writer.writeNumber(Long.toString(value)))
        .doubleConverter(SubscriptionResourceJsonMapper::writeDouble)
        .decimal128Converter((value, writer) -> writer.writeNumber(value.toString()))
        .objectIdConverter((value, writer) -> writer.writeString(value.toHexString()))
        .build();

    private final ObjectMapper objectMapper;

    /** Creates a mapper with the subscription Jackson configuration of {@link #createObjectMapper()}. */
    public SubscriptionResourceJsonMapper() {
        this(createObjectMapper());
    }

    /**
     * Creates a mapper using the supplied Jackson configuration.
     *
     * @param objectMapper mapper used to deserialize subscription resources
     */
    public SubscriptionResourceJsonMapper(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * Creates the Jackson configuration used for subscription resources in Hazelcast.
     *
     * @return a new object mapper with the fail-safe JSON filter operator (de)serializers
     */
    public static ObjectMapper createObjectMapper() {
        var mapper = new ObjectMapper();
        mapper.registerModule(new FailSafeOperatorModule());
        return mapper;
    }

    /**
     * Writes integral doubles below 1e21 as plain integers, as the publisher's Go JSON in Hazelcast does. Otherwise a
     * filter value stored as {@code 5.0} or {@code 1.7E15} would become a {@link Double} instead of an {@link Integer}
     * or {@link Long} and compare differently. {@link BigDecimal#valueOf(double)} uses the shortest decimal digits, as
     * Go does, so values beyond the {@code long} range get the same digits as well.
     */
    private static void writeDouble(Double value, StrictJsonWriter writer) {
        if (!Double.isFinite(value)) {
            // Unchanged RELAXED output for NaN and infinity.
            writer.writeStartObject();
            writer.writeString("$numberDouble", value.toString());
            writer.writeEndObject();
        } else if (value == Math.rint(value) && Math.abs(value) < MAX_PLAIN_INTEGRAL_DOUBLE) {
            writer.writeNumber(BigDecimal.valueOf(value).toBigIntegerExact().toString());
        } else {
            writer.writeNumber(Double.toString(value));
        }
    }

    /**
     * Converts a MongoDB subscription document to a subscription resource; the MongoDB {@code _id} is ignored.
     *
     * @param document subscription custom resource as BSON document
     * @return the mapped subscription resource
     * @throws IllegalArgumentException if the document cannot be mapped
     */
    public SubscriptionResource fromDocument(Document document) {
        var resource = new Document(document);
        resource.remove("_id");
        try {
            return objectMapper.readValue(resource.toJson(JSON_SETTINGS), SubscriptionResource.class);
        } catch (JsonProcessingException exception) {
            throw new IllegalArgumentException("Cannot map MongoDB subscription document", exception);
        }
    }
}
