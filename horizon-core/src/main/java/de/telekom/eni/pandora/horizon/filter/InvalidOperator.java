// Copyright 2024 Deutsche Telekom IT GmbH
//
// SPDX-License-Identifier: Apache-2.0

package de.telekom.eni.pandora.horizon.filter;

import com.fasterxml.jackson.databind.JsonNode;
import de.telekom.jsonfilter.operator.EvaluationResult;
import de.telekom.jsonfilter.operator.Operator;
import de.telekom.jsonfilter.operator.OperatorEnum;
import de.telekom.jsonfilter.operator.ValidationResult;
import de.telekom.jsonfilter.operator.comparison.NotEqualsOperator;

/**
 * Stands in for a filter that could not be parsed. It keeps the JSON tree, so the subscription can still be
 * read, cached and written back. Evaluating it never matches, so only the subscription with the broken filter
 * is affected and its events are dropped with the parse error as cause.
 *
 * @param raw   the filter as it was stored
 * @param error why parsing failed
 */
public record InvalidOperator(JsonNode raw, String error) implements Operator {

    // Same placeholder the Multiplexer uses for an invalid payload.
    private static final Operator PLACEHOLDER = new NotEqualsOperator<>("", "");

    @Override
    public OperatorEnum getOperator() {
        return PLACEHOLDER.getOperator();
    }

    @Override
    public ValidationResult validate() {
        return ValidationResult.withError(error, getOperator());
    }

    @Override
    public EvaluationResult evaluate(String json) {
        return EvaluationResult.withError(PLACEHOLDER, "Invalid filter: " + error);
    }

    @Override
    public String toString() {
        return raw.toString();
    }
}
