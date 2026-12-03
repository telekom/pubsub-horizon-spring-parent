// Copyright 2024 Deutsche Telekom IT GmbH
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.eni.pandora.horizon.filter;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.util.TokenBuffer;
import de.telekom.jsonfilter.operator.Operator;
import de.telekom.jsonfilter.serde.OperatorDeserializer;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;

/**
 * Parses a filter with json-filter's {@link OperatorDeserializer}, but returns an {@link InvalidOperator}
 * instead of throwing when the filter is invalid. One broken filter can therefore not make the
 * deserialization of a whole subscription (and every query that contains it) fail.
 */
@Slf4j
public class FailSafeOperatorDeserializer extends StdDeserializer<Operator> {

    private static final String ERROR_PREFIX = "Error: ";

    // json-filter's deserializer calls p.getCodec().readTree(p). Always hand it a parser with a codec, so a
    // parser without one cannot make it fail with a NullPointerException and mark a valid filter invalid.
    private static final ObjectMapper TREE_CODEC = new ObjectMapper();

    private final OperatorDeserializer delegate = new OperatorDeserializer();

    public FailSafeOperatorDeserializer() {
        super(Operator.class);
    }

    @Override
    public Operator deserialize(JsonParser p, DeserializationContext ctxt) throws IOException {
        // Buffer the tokens, the library consumes the parser. A JsonNode is only built if the filter is invalid.
        // A document nested deeper than Jackson's limit (1000) still fails right here, outside the try below.
        // JsonCacheService.mapAll skips such an entry, so it cannot break the query of other subscriptions.
        TokenBuffer buffer = ctxt.bufferForInputBuffering(p);
        buffer.copyCurrentStructure(p);

        try (JsonParser tokens = buffer.asParser(TREE_CODEC)) {
            tokens.nextToken();
            return delegate.deserialize(tokens, ctxt);
        } catch (IOException | RuntimeException e) {
            // RuntimeException too: json-filter leaks e.g. ClassCastException for {"in":{"field":"a","value":"x"}}.
            // Debug only, the cache re-parses every filter on every query.
            log.debug("Invalid advancedSelectionFilter, using InvalidOperator: {}", e.toString());
            try (JsonParser tokens = buffer.asParser(TREE_CODEC)) {
                return new InvalidOperator(TREE_CODEC.readTree(tokens), describe(e));
            }
        }
    }

    // json-filter's message repeats the whole node. Only the line after "Error: " is useful as a cause.
    private static String describe(Exception e) {
        var message = String.valueOf(e.getMessage());
        var start = message.indexOf(ERROR_PREFIX);
        var cause = start >= 0 ? message.substring(start + ERROR_PREFIX.length()) : message;
        return cause.lines().findFirst().orElse(cause);
    }
}
