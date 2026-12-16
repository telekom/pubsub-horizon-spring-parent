// Copyright 2026 Deutsche Telekom AG
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.eni.pandora.horizon.cache.service;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

import java.util.Date;

/**
 * Content of a ZooKeeper snapshot head (PREPARED or ACTIVATED) that identifies one complete subscription snapshot. The
 * entries themselves are stored in MongoDB under {@code snapshotId}.
 */
@Getter
@Setter
@NoArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class SubscriptionSnapshotHead {

    private String snapshotId;

    private Long documentCount;

    private Date created;
}
