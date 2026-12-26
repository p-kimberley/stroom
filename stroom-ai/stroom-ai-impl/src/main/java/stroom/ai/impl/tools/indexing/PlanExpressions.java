/*
 * Copyright 2026 Crown Copyright
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package stroom.ai.impl.tools.indexing;

import stroom.ai.impl.tools.generation.XsltComments;
import stroom.ai.impl.tools.validation.XsltExpressions;
import stroom.ai.impl.tools.validation.XsltExpressions.Definition;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/// An index plan's XPath expressions as functions: each field's value expression (one function for every field
/// giving the same expression) and each index name variable. The indexing XSLT holds the functions and calls them
/// ([#call(String, String)], [#variable(IndexVariable)]); the tools' checks evaluate the same functions on the sample
/// ([PlannedValues], through [XsltExpressions]), so both give the same values. The plan's own functions
/// ([PlanFunction]), which the expressions may call, are written and compiled with them, first.
public final class PlanExpressions {

    // What a function's name may not hold: anything but an NCName's letters, digits, '.', '-' and '_'.
    private static final Pattern NOT_NAME = Pattern.compile("[^\\w.-]", Pattern.UNICODE_CHARACTER_CLASS);

    private final Map<String, Definition> byExpression = new LinkedHashMap<>();
    private final Map<String, String> saidOf = new LinkedHashMap<>();
    private final Map<String, Definition> byVariable = new LinkedHashMap<>();
    private final List<PlanFunction> functions;

    private PlanExpressions(final FieldPlan plan) {
        functions = plan.functions();
        final Set<String> taken = new HashSet<>();
        // The plan's own functions' names are not the generated ones' (PlanFunction.RESERVED), but kept apart anyway.
        functions.forEach(function -> taken.add(function.name()));
        for (final PlannedField field : plan.leafFields()) {
            if (field.hasExpression() && !byExpression.containsKey(field.expression())) {
                final String name = unique("value-" + NOT_NAME.matcher(field.name()).replaceAll("-"), taken);
                byExpression.put(field.expression(), new Definition(name, PlannedField.VALUE_PARAM,
                        PlannedField.select(field.expression())));
                saidOf.put(name, field.name() + ": the value written from each value of " + field.source() + ": "
                                 + field.expression());
            }
        }
        for (final IndexVariable variable : plan.indexVariables()) {
            final String name = unique("variable" + NOT_NAME.matcher(variable.name()).replaceAll("-"), taken);
            byVariable.put(variable.name(), new Definition(name, IndexVariable.EVENT_PARAM, variable.select()));
            saidOf.put(name, "The index name variable {" + variable.name() + "} of " + plan.indexName() + ", from "
                             + "the Event: " + variable.said());
        }
    }

    /// @param plan An index plan.
    /// @return Its expressions as functions.
    public static PlanExpressions of(final FieldPlan plan) {
        return new PlanExpressions(plan);
    }

    /// @return True if the plan has no expression and no function of its own (no function to write).
    public boolean isEmpty() {
        return byExpression.isEmpty() && byVariable.isEmpty() && functions.isEmpty();
    }

    /// @return The plan's own functions, as the evaluator compiles them, in the plan's order.
    public List<XsltExpressions.Declared> declared() {
        return functions.stream().map(PlanFunction::declared).toList();
    }

    /// @return Every function, the fields' first, in the plan's order.
    public List<Definition> definitions() {
        final List<Definition> out = new ArrayList<>(byExpression.values());
        out.addAll(byVariable.values());
        return out;
    }

    /// @param expression A field's value expression.
    /// @return The function evaluating it.
    public Definition definition(final String expression) {
        final Definition definition = byExpression.get(expression);
        if (definition == null) {
            throw new IllegalArgumentException("No function for the value expression " + expression);
        }
        return definition;
    }

    /// @param variable An index name variable of the plan.
    /// @return The function evaluating it.
    public Definition definition(final IndexVariable variable) {
        final Definition definition = byVariable.get(variable.name());
        if (definition == null) {
            throw new IllegalArgumentException("No function for the index name variable " + variable.name());
        }
        return definition;
    }

    /// @param expression A field's value expression.
    /// @param value      What it reads, e.g. `.`.
    /// @return The XPath calling its function on it.
    public String call(final String expression, final String value) {
        return XsltExpressions.PREFIX + ":" + definition(expression).name() + "(" + value + ")";
    }

    /// @param variable An index name variable of the plan.
    /// @return The XPath calling its function on the Event (the context item).
    public String variable(final IndexVariable variable) {
        return XsltExpressions.PREFIX + ":" + definition(variable).name() + "(.)";
    }

    /// @return The functions as the indexing XSLT holds them, each after a comment saying what it gives.
    List<String> xslt() {
        final List<String> out = new ArrayList<>();
        for (final PlanFunction function : functions) {
            out.add("  <!--" + XsltComments.comment("The plan's function " + function.said() + ", which its "
                                                    + "expressions call") + "-->");
            out.add(XsltExpressions.function(function.declared(), "  "));
        }
        for (final Definition definition : definitions()) {
            out.add("  <!--" + XsltComments.comment(saidOf.get(definition.name())) + "-->");
            out.add(XsltExpressions.function(definition, "  "));
        }
        return out;
    }

    private static String unique(final String name, final Set<String> taken) {
        String candidate = name;
        int n = 2;
        while (!taken.add(candidate)) {
            candidate = name + "-" + n++;
        }
        return candidate;
    }
}
