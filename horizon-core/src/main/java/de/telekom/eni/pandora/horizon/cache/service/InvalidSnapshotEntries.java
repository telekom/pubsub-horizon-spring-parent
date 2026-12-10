// Copyright 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.eni.pandora.horizon.cache.service;

import de.telekom.eni.pandora.horizon.exception.SubscriptionCacheSnapshotException;

import java.util.ArrayList;
import java.util.List;

/**
 * Collects the entries skipped while one snapshot is loaded and rejects the snapshot once more than the allowed number
 * of entries is invalid. A limit of zero rejects the snapshot with the first entry's own error.
 */
final class InvalidSnapshotEntries {

    private static final int MAX_LOGGED_IDS = 20;

    private final int maxInvalidEntries;
    private final List<String> entryIds = new ArrayList<>();

    /**
     * Creates a collector for one snapshot load.
     *
     * @param maxInvalidEntries number of invalid entries that are skipped before the snapshot is rejected
     * @throws IllegalArgumentException if the limit is negative
     */
    InvalidSnapshotEntries(int maxInvalidEntries) {
        if (maxInvalidEntries < 0) {
            throw new IllegalArgumentException("Maximum invalid snapshot entries must not be negative");
        }
        this.maxInvalidEntries = maxInvalidEntries;
    }

    /**
     * Records a skipped entry.
     *
     * @param entryId subscription ID or document ID of the entry, if known
     * @param cause why the entry is invalid
     * @throws SubscriptionCacheSnapshotException if more than the allowed number of entries is invalid
     */
    void reject(String entryId, SubscriptionCacheSnapshotException cause) {
        entryIds.add(String.valueOf(entryId));
        if (entryIds.size() > maxInvalidEntries) {
            if (maxInvalidEntries == 0) {
                throw cause;
            }
            throw new SubscriptionCacheSnapshotException("More than " + maxInvalidEntries
                + " invalid subscription snapshot entries, last: " + cause.getMessage(), cause);
        }
    }

    /** Returns the number of skipped entries. */
    int count() {
        return entryIds.size();
    }

    /** Returns the IDs of the first skipped entries, bounded for logging. */
    List<String> loggedIds() {
        return List.copyOf(entryIds.subList(0, Math.min(entryIds.size(), MAX_LOGGED_IDS)));
    }
}
