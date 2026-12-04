// Copyright 2024 Deutsche Telekom IT GmbH
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.eni.pandora.horizon.filter;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import de.telekom.eni.pandora.horizon.kubernetes.resource.SubscriptionTrigger;
import de.telekom.jsonfilter.operator.Operator;
import de.telekom.jsonfilter.serde.OperatorDeserializer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;

class FailSafeOperatorTest {

    private static final String PAYLOAD = "{\"data\":{\"a\":\"x\"}}";

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new FailSafeOperatorModule());

    private SubscriptionTrigger readTrigger(String filterJson) throws JsonProcessingException {
        return mapper.readValue("{\"advancedSelectionFilter\":" + filterJson + "}", SubscriptionTrigger.class);
    }

    @Test
    void validFilterIsParsedAndEvaluated() throws JsonProcessingException {
        var filter = readTrigger("{\"eq\":{\"field\":\"data.a\",\"value\":\"x\"}}").getAdvancedSelectionFilter();

        assertFalse(filter instanceof InvalidOperator);
        assertTrue(filter.evaluate(PAYLOAD).isMatch());
        assertFalse(filter.evaluate("{\"data\":{\"a\":\"other\"}}").isMatch());
    }

    @Test
    void missingFilterStaysNull() throws JsonProcessingException {
        assertNull(mapper.readValue("{}", SubscriptionTrigger.class).getAdvancedSelectionFilter());
        assertNull(readTrigger("null").getAdvancedSelectionFilter());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"foo\":{\"field\":\"data.a\",\"value\":\"x\"}}",   // unknown operator
            "{\"op\":\"eq\",\"field\":\"data.a\",\"value\":\"x\"}", // "op: eq" instead of "eq:"
            "{\"eq\":{\"value\":\"x\"}}",                          // missing field
            "{\"eq\":{\"field\":\"data.a\"}}",                     // missing value
            "{\"rx\":{\"field\":\"data.a\",\"value\":\"[\"}}",     // invalid regex
            "{\"in\":{\"field\":\"data.a\",\"value\":\"x\"}}",   // json-filter throws ClassCastException
            "{\"rx\":{\"field\":\"data.a\",\"value\":5}}",       // json-filter throws ClassCastException
            "{}",                                                  // no operator at all
            "\"just a string\"",
            "[1,2]"
    })
    void invalidFilterDoesNotThrowAndNeverMatches(String invalidFilter) throws JsonProcessingException {
        var filter = readTrigger(invalidFilter).getAdvancedSelectionFilter();

        assertInstanceOf(InvalidOperator.class, filter);
        var result = filter.evaluate(PAYLOAD);
        assertFalse(result.isMatch());
        assertTrue(result.getCauseDescription().startsWith("Invalid filter: "), result.getCauseDescription());
        assertNotNull(filter.getOperator());
        assertFalse(filter.validate().isValid());
    }

    @Test
    void filterOverComplexityLimitIsInvalid() throws JsonProcessingException {
        var children = IntStream.range(0, 50)
                .mapToObj(i -> "{\"eq\":{\"field\":\"data.a\",\"value\":\"x\"}}")
                .collect(Collectors.joining(","));

        var filter = readTrigger("{\"and\":[" + children + "]}").getAdvancedSelectionFilter();

        assertInstanceOf(InvalidOperator.class, filter);
        assertFalse(filter.evaluate(PAYLOAD).isMatch());
    }

    @Test
    void validFilterIsParsedWhenTheParserHasNoCodec() throws Exception {
        try (var parser = new JsonFactory().createParser("{\"eq\":{\"field\":\"data.a\",\"value\":\"x\"}}")) {
            var filter = mapper.readValue(parser, Operator.class);

            assertFalse(filter instanceof InvalidOperator);
            assertTrue(filter.evaluate(PAYLOAD).isMatch());
        }
    }

    @Test
    void invalidFilterIsWrittenBackUnchanged() throws JsonProcessingException {
        var raw = "{\"op\":\"eq\",\"field\":\"data.a\",\"value\":\"x\"}";
        var trigger = readTrigger(raw);

        JsonNode written = mapper.readTree(mapper.writeValueAsString(trigger));

        assertEquals(mapper.readTree(raw), written.get("advancedSelectionFilter"));
    }

    @Test
    void validFilterIsWrittenBackAsBefore() throws JsonProcessingException {
        var raw = "{\"eq\":{\"field\":\"data.a\",\"value\":\"x\"}}";
        var trigger = readTrigger(raw);

        JsonNode written = mapper.readTree(mapper.writeValueAsString(trigger));

        assertEquals(mapper.readTree(raw), written.get("advancedSelectionFilter"));
    }

    @Test
    void evaluationResultOfInvalidFilterIsPrintable() throws JsonProcessingException {
        var filter = readTrigger("{\"foo\":{}}").getAdvancedSelectionFilter();

        var text = filter.evaluate(PAYLOAD).toString();

        assertNotEquals("invalid EvaluationResult", text);
        assertTrue(text.contains("Invalid filter"));
    }

    @Test
    void invalidFiltersWithSameContentAreEqual() throws JsonProcessingException {
        var raw = "{\"foo\":{}}";

        assertEquals(readTrigger(raw), readTrigger(raw));
    }

    @Test
    void settingsOfTheCallingMapperApplyLikeWithTheStrictDeserializer() throws Exception {
        var filter = "{\"advancedSelectionFilter\":{\"eq\":{\"field\":\"$.a\",\"value\":1.10}}}";
        var strictModule = new SimpleModule().addDeserializer(Operator.class, new OperatorDeserializer());
        var strictMapper = new ObjectMapper().configure(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, true).registerModule(strictModule);
        var failSafeMapper = new ObjectMapper().configure(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS, true).registerModule(new FailSafeOperatorModule());

        var strict = strictMapper.readValue(filter, SubscriptionTrigger.class).getAdvancedSelectionFilter();
        var failSafe = failSafeMapper.readValue(filter, SubscriptionTrigger.class).getAdvancedSelectionFilter();

        assertFalse(failSafe instanceof InvalidOperator);
        assertEquals(strict.evaluate("{\"a\":1.1}").isMatch(), failSafe.evaluate("{\"a\":1.1}").isMatch());
        assertEquals(strict.evaluate("{\"a\":1.10}").isMatch(), failSafe.evaluate("{\"a\":1.10}").isMatch());
    }
}
