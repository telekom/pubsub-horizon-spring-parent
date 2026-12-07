// Copyright 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.eni.pandora.horizon.cache.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import de.telekom.eni.pandora.horizon.exception.SubscriptionCacheSnapshotException;
import de.telekom.eni.pandora.horizon.mongo.model.SubscriptionSnapshotHead;

import java.io.IOException;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.Date;

/** Parses the ZooKeeper JSON representation of a subscription snapshot head. */
public class ZooKeeperSubscriptionSnapshotHeadParser {

    private final ObjectMapper objectMapper;

    /**
     * Creates a parser using the supplied JSON mapper.
     *
     * @param objectMapper mapper used to read the head payload
     */
    public ZooKeeperSubscriptionSnapshotHeadParser(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    /**
     * Parses a ZooKeeper head; {@code id} and unknown fields are ignored, {@code created} accepts any ISO-8601 offset.
     *
     * <p>The head is validated with {@link SubscriptionSnapshotHeads#requireValid(SubscriptionSnapshotHead)}, so an
     * invalid head is handled like an unreadable one.</p>
     *
     * @param data serialized JSON head
     * @return the validated head
     * @throws SubscriptionCacheSnapshotException if the payload is malformed or invalid
     */
    public SubscriptionSnapshotHead parse(byte[] data) {
        try {
            var snapshotHead = objectMapper.readValue(data, SubscriptionSnapshotHead.class);
            return SubscriptionSnapshotHeads.requireValid(snapshotHead);
        } catch (IOException ex) {
            throw new SubscriptionCacheSnapshotException("Invalid ZooKeeper subscription head", ex);
        }
    }

}