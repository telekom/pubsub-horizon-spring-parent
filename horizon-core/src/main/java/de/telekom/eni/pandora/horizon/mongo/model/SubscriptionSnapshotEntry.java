// Copyright 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.eni.pandora.horizon.mongo.model;

import de.telekom.eni.pandora.horizon.kubernetes.resource.SubscriptionResource;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * One subscription resource stored as an entry in a versioned MongoDB snapshot. The snapshot loader reads the raw
 * documents from the configured snapshot collection and maps them by hand; this is not a Spring Data entity.
 */
@Getter
@Setter
@NoArgsConstructor
public class SubscriptionSnapshotEntry {

    private String snapshotId;

    private String subscriptionId;

    private SubscriptionResource resource;
}
