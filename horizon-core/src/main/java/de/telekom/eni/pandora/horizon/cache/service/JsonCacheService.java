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
import de.telekom.eni.pandora.horizon.cache.fallback.JsonCacheFallback;
import de.telekom.eni.pandora.horizon.cache.listener.AbstractHazelcastJsonEntryMapEventBroadcaster;
import de.telekom.eni.pandora.horizon.cache.listener.AbstractHazelcastJsonEvent;
import de.telekom.eni.pandora.horizon.cache.util.Query;
import de.telekom.eni.pandora.horizon.exception.JsonCacheException;
import lombok.Getter;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
public class JsonCacheService<T> {

    private final Class<T> mapClass;

    @Setter
    private JsonCacheFallback<T> jsonCacheFallback;

    @Setter
    private AbstractHazelcastJsonEntryMapEventBroadcaster<? extends AbstractHazelcastJsonEvent<T>> jsonEntryMapEventBroadcaster;

    @Getter
    private IMap<String, HazelcastJsonValue> map;

    private final ObjectMapper mapper;

    private final HazelcastInstance hazelcastInstance;

    private final String cacheMapName;

    private boolean listenerAdded = false;

    private static final long SKIPPED_ENTRY_LOG_INTERVAL_MILLIS = 60_000;
    private static final int MAX_TRACKED_SKIPPED_ENTRIES = 100;

    private final Map<String, Long> skippedEntryLogTimes = new ConcurrentHashMap<>();

    public JsonCacheService(Class<T> mapClass, IMap<String, HazelcastJsonValue> map, ObjectMapper mapper, HazelcastInstance hazelcastInstance, String cacheMapName) {
        this.mapClass = mapClass;
        this.map = map;
        this.mapper = mapper;
        this.hazelcastInstance = hazelcastInstance;
        this.cacheMapName = cacheMapName;
    }

    public Optional<T> getByKey(String key) throws JsonCacheException {
        IMap<String, HazelcastJsonValue> map = getCacheMap();

        if (map != null) {
            HazelcastJsonValue value = map.get(key);
            if (value != null) {
                try {
                    T mappedValue = mapper.readValue(value.getValue(), mapClass);
                    log.debug("Hazelcast getByKey result {}: {}", key, mappedValue);

                    return Optional.of(mappedValue);
                } catch (JsonProcessingException e) {
                    String msg = String.format("Could not map %s from hazelcast map %s to %s", key, map.getName(), mapClass.getName());
                    throw new JsonCacheException(msg, e);
                }
            }
        } else if (jsonCacheFallback != null) {
            return jsonCacheFallback.getByKey(key);
        }

        return Optional.empty();
    }

    public List<T> getQuery(Query query) throws JsonCacheException {
        IMap<String, HazelcastJsonValue> map = getCacheMap();
        Collection<Map.Entry<String, HazelcastJsonValue>> entries;

        if (map != null) {
            entries = map.entrySet(query.toSqlPredicate()); //subscription resources with their keys
            List<T> result = mapAll(entries);
            log.debug("Hazelcast getQuery result: {}", result);
            return result;
        }
        else if (jsonCacheFallback != null) {
            return jsonCacheFallback.getQuery(query);
        }

        return null;
    }

    public List<T> getAll() throws JsonCacheException {
        IMap<String, HazelcastJsonValue> map = getCacheMap();
        Collection<Map.Entry<String, HazelcastJsonValue>> entries;

        if (map != null) {
            entries = map.entrySet();
            return mapAll(entries);
        }
        else if (jsonCacheFallback != null) {
            return jsonCacheFallback.getAll();
        }

        return null;
    }

    public void set(String key, Object value) throws JsonCacheException {
        if (map != null) {
            try {
                var jsonValue = mapper.writeValueAsString(value);
                var hazelcastValue = new HazelcastJsonValue(jsonValue);
                map.set(key, hazelcastValue);
            } catch (JsonProcessingException e) {
                var msg = String.format("Could not set value of %s in hazelcast map %s: %s", key, map.getName(), e.getMessage());
                throw new JsonCacheException(msg, e);
            }
        }
    }

    public void remove(String key) {
        if (map != null) {
            map.remove(key);
        }
    }

    /**
     * Indicates whether this cache can serve reads from Hazelcast or its fallback.
     *
     * @return {@code true} if the Hazelcast map is available or the fallback is ready
     */
    public boolean isReady() {
        return getCacheMap() != null
                || jsonCacheFallback != null && jsonCacheFallback.isReady();
    }

    private List<T> mapAll(Collection<Map.Entry<String, HazelcastJsonValue>> entries) {
        var mappedValues = new ArrayList<T>();

        for (var entry : entries) {
            try {
                var mappedValue = mapper.readValue(entry.getValue().getValue(), mapClass);
                mappedValues.add(mappedValue);
            } catch (JsonProcessingException e) {
                // One unreadable entry must not hide all other entries of the query. The query runs for every event,
                // so the entry is logged by key only (the JSON holds customer data such as callback URLs), and a
                // permanently broken entry at most once a minute.
                if (shouldLogSkippedEntry(entry.getKey())) {
                    log.error("Skipping unreadable entry {} of hazelcast map {} (not a {}): {}", entry.getKey(), map.getName(), mapClass.getSimpleName(), abbreviate(e.getOriginalMessage()));
                } else {
                    log.debug("Skipping unreadable entry {} of hazelcast map {}", entry.getKey(), map.getName());
                }
            }
        }
        return mappedValues;
    }

    private boolean shouldLogSkippedEntry(String key) {
        long now = System.currentTimeMillis();
        if (skippedEntryLogTimes.size() >= MAX_TRACKED_SKIPPED_ENTRIES) {
            skippedEntryLogTimes.clear();
        }
        var last = skippedEntryLogTimes.get(key);
        if (last != null && now - last < SKIPPED_ENTRY_LOG_INTERVAL_MILLIS) {
            return false;
        }
        skippedEntryLogTimes.put(key, now);
        return true;
    }

    private static String abbreviate(String text) {
        return text == null || text.length() <= 200 ? text : text.substring(0, 200) + "...";
    }

    private IMap<String, HazelcastJsonValue> getCacheMap() {
            try {
                if (map == null) {
                    listenerAdded = false;
                }

                map = hazelcastInstance.getMap(cacheMapName);
                map.size();

                if (!listenerAdded && jsonEntryMapEventBroadcaster != null) {
                    map.addEntryListener(jsonEntryMapEventBroadcaster, true);
                    listenerAdded = true;
                }
            } catch (HazelcastClientOfflineException e) {
                log.warn("Hazelcast map is not available, using MongoDB instead " + e.getMessage());
                map = null; // stay null to retry later
            }
        return map;
    }
}
