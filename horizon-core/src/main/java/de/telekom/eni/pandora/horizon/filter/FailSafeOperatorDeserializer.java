// Copyright 2024 Deutsche Telekom IT GmbH
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.eni.pandora.horizon.filter;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.ObjectCodec;
import com.fasterxml.jackson.databind.DeserializationContext;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.deser.std.StdDeserializer;
import com.fasterxml.jackson.databind.util.TokenBuffer;
import de.telekom.jsonfilter.operator.Operator;
import de.telekom.jsonfilter.serde.OperatorDeserializer;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Parses a filter with json-filter's {@link OperatorDeserializer}, but returns an {@link InvalidOperator}
 * instead of throwing when the filter is invalid. One broken filter can therefore not make the
 * deserialization of a whole subscription (and every query that contains it) fail.
 */
@Slf4j
public class FailSafeOperatorDeserializer extends StdDeserializer<Operator> {

    private static final String ERROR_PREFIX = "Error: ";

    // json-filter's deserializer calls p.getCodec().readTree(p). It gets the codec of the calling mapper, so
    // the mapper's settings apply to the filter values as before. A parser without a codec gets this one,
    // otherwise json-filter would fail with a NullPointerException and a valid filter would be marked invalid.
    private static final ObjectMapper FALLBACK_CODEC = new ObjectMapper();

    // The cache parses every filter again on every query, so a broken filter would flood the log.
    private static final long WARN_INTERVAL_MILLIS = 60_000;
    private static final AtomicLong LAST_WARN_MILLIS = new AtomicLong();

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
        ObjectCodec codec = p.getCodec() != null ? p.getCodec() : FALLBACK_CODEC;

        try (JsonParser tokens = buffer.asParser(codec)) {
            tokens.nextToken();
            return delegate.deserialize(tokens, ctxt);
        } catch (IOException | RuntimeException e) {
            // RuntimeException too: json-filter leaks e.g. ClassCastException for {"in":{"field":"a","value":"x"}}.
            logInvalid(e);
            try (JsonParser tokens = buffer.asParser(codec)) {
                return new InvalidOperator(codec.readTree(tokens), describe(e));
            }
        }
    }

    // At most one warning a minute, so that a fault that makes EVERY filter invalid (for example a json-filter
    // upgrade that breaks parsing) is visible in the log. Everything else goes to debug.
    private static void logInvalid(Exception e) {
        long now = System.currentTimeMillis();
        long last = LAST_WARN_MILLIS.get();
        if (now - last >= WARN_INTERVAL_MILLIS && LAST_WARN_MILLIS.compareAndSet(last, now)) {
            log.warn("Reading an invalid advancedSelectionFilter as InvalidOperator (logged at most once a minute): {}", e.toString());
        } else {
            log.debug("Reading an invalid advancedSelectionFilter as InvalidOperator: {}", e.toString());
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
