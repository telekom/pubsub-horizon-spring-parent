// Copyright 2024 Deutsche Telekom IT GmbH
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.eni.pandora.horizon.filter;

import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.SerializerProvider;
import com.fasterxml.jackson.databind.ser.std.StdSerializer;
import de.telekom.jsonfilter.operator.Operator;
import de.telekom.jsonfilter.serde.OperatorSerializer;

import java.io.IOException;

/**
 * Writes an {@link InvalidOperator} back as the JSON tree it was read from. json-filter's
 * {@link OperatorSerializer} does not know that type and would fail with a ClassCastException.
 * Numbers are written the way Jackson parsed them as doubles, so they can change (1.10 becomes 1.1,
 * 1e5 becomes 100000.0) and big values can lose precision. The write-back is meant to keep a faulty filter
 * readable for the owner, not to be bit exact.
 */
public class FailSafeOperatorSerializer extends StdSerializer<Operator> {

    private final OperatorSerializer delegate = new OperatorSerializer();

    public FailSafeOperatorSerializer() {
        super(Operator.class);
    }

    @Override
    public void serialize(Operator value, JsonGenerator gen, SerializerProvider provider) throws IOException {
        if (value instanceof InvalidOperator invalid) {
            provider.defaultSerializeValue(invalid.raw(), gen);
        } else {
            delegate.serialize(value, gen, provider);
        }
    }
}
