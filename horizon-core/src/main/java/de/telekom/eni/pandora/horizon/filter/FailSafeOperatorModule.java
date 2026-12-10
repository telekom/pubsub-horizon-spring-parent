// Copyright 2024 Deutsche Telekom IT GmbH
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.eni.pandora.horizon.filter;

import com.fasterxml.jackson.databind.module.SimpleModule;
import de.telekom.jsonfilter.operator.Operator;

/**
 * Jackson module to register on every mapper that reads or writes subscriptions. Use it instead of
 * json-filter's {@code OperatorDeserializer}/{@code OperatorSerializer}, see {@link InvalidOperator}.
 */
public class FailSafeOperatorModule extends SimpleModule {

    public FailSafeOperatorModule() {
        addDeserializer(Operator.class, new FailSafeOperatorDeserializer());
        addSerializer(Operator.class, new FailSafeOperatorSerializer());
    }
}
