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

import stroom.ai.impl.tools.ToolText;
import stroom.ai.impl.tools.validation.XsltExpressions;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/// An index plan's own functions ([PlanFunction]) checked with the expressions calling them: every function called
/// is defined, none calls itself (directly or through another), each compiles (beside the others), and each
/// expression calling them compiles beside them; and the functions no expression reaches, which the draft notes.
public final class PlanFunctions {

    private PlanFunctions() {
        // Static only.
    }

    /// What is wrong with the plan's functions and the expressions calling them, or null: `drop_when` calling one
    /// (its tests are read as plain XPath), a discovery plan with any, a function given twice, a call of one the plan
    /// doesn't define, a function calling itself, and each function or calling expression that doesn't compile, said
    /// by its name.
    ///
    /// @param plan An index plan.
    /// @return The problem (every function's and expression's that doesn't compile, together), or null.
    public static String problem(final FieldPlan plan) {
        final Map<String, String> callers = callers(plan);
        final boolean called = callers.keySet().stream().anyMatch(said -> !XsltExpressions.calls(callers.get(said))
                .isEmpty());
        final List<String> dropCalls = plan.dropWhen().stream()
                .filter(test -> !XsltExpressions.calls(test).isEmpty())
                .toList();
        if (plan.functions().isEmpty() && !called && dropCalls.isEmpty()) {
            return null;
        }
        if (!dropCalls.isEmpty()) {
            return "drop_when " + dropCalls.getFirst() + " calls a function of the plan: drop_when's tests are read as "
                   + "plain XPath on the Event, so write the test there in full";
        }
        if (plan.discovery() != null && !plan.functions().isEmpty()) {
            return "a discovery index copies its records as they are, with no expressions: it has no functions";
        }
        final Map<String, PlanFunction> byName = new LinkedHashMap<>();
        for (final PlanFunction function : plan.functions()) {
            if (byName.put(function.name(), function) != null) {
                return "function " + function.name() + " is given twice: give each once";
            }
        }
        final String undefined = undefined(callers, byName);
        if (undefined != null) {
            return undefined;
        }
        final String recursion = recursion(byName);
        if (recursion != null) {
            return recursion;
        }
        final List<XsltExpressions.Declared> declared = plan.functions().stream().map(PlanFunction::declared)
                .toList();
        final List<String> problems = new ArrayList<>();
        XsltExpressions.functionProblems(declared).forEach((name, wrong) -> problems.add(name.isEmpty()
                ? "the plan's functions don't compile: " + wrong
                : "function " + byName.get(name).said() + " doesn't compile: " + wrong));
        if (!problems.isEmpty()) {
            return String.join("; ", problems);
        }
        for (final Calling calling : calling(plan)) {
            if (XsltExpressions.calls(calling.expression()).isEmpty()) {
                // Compiled on its own when it was read.
                continue;
            }
            final String wrong = XsltExpressions.problem(calling.param(), calling.select(), calling.expression(),
                    declared);
            if (wrong != null) {
                problems.add(calling.said() + " " + calling.expression() + " can't be written: " + wrong);
            }
        }
        return problems.isEmpty()
                ? null
                : String.join("; ", problems);
    }

    /// @param plan An index plan.
    /// @return Its functions that no field value expression or index variable calls, directly or through another
    /// function, by name, in the plan's order.
    public static List<String> unused(final FieldPlan plan) {
        if (plan.functions().isEmpty()) {
            return List.of();
        }
        final Map<String, PlanFunction> byName = new LinkedHashMap<>();
        plan.functions().forEach(function -> byName.putIfAbsent(function.name(), function));
        final Set<String> reached = new HashSet<>();
        final Deque<String> next = new ArrayDeque<>();
        callers(plan).values().forEach(expression -> next.addAll(XsltExpressions.calls(expression)));
        while (!next.isEmpty()) {
            final String name = next.pop();
            if (reached.add(name) && byName.containsKey(name)) {
                next.addAll(XsltExpressions.calls(byName.get(name).body()));
            }
        }
        return byName.keySet().stream().filter(name -> !reached.contains(name)).toList();
    }

    /// @param plan An index plan.
    /// @return A note for each function no expression calls, for a draft's notes; none when every one is called.
    public static List<String> unusedNotes(final FieldPlan plan) {
        return unused(plan).stream()
                .map(name -> "function " + name + " is called by no field value or index variable (directly or "
                             + "through another function): the indexing XSLT holds it unused; call it as plan:"
                             + name + "(...), or remove it")
                .toList();
    }

    // Each expression of the plan that may call its functions, by what it is (e.g. "field event.code's value").
    private static Map<String, String> callers(final FieldPlan plan) {
        final Map<String, String> out = new LinkedHashMap<>();
        calling(plan).forEach(calling -> out.put(calling.said() + " " + calling.expression(), calling.expression()));
        return out;
    }

    // Each field value expression and index variable expression, as the function it is evaluated in reads it.
    private static List<Calling> calling(final FieldPlan plan) {
        final List<Calling> out = new ArrayList<>();
        for (final PlannedField field : plan.leafFields()) {
            if (field.hasExpression()) {
                out.add(new Calling("field " + field.name() + "'s value", PlannedField.VALUE_PARAM,
                        PlannedField.select(field.expression()), field.expression()));
            }
        }
        final String event = "$" + IndexVariable.EVENT_PARAM + " ! ";
        for (final IndexVariable variable : plan.indexVariables()) {
            for (final IndexVariable.Case given : variable.cases()) {
                out.add(new Calling("index variable " + variable.name() + "'s case when",
                        IndexVariable.EVENT_PARAM, event + "boolean(" + given.when() + ")", given.when()));
                out.add(new Calling("index variable " + variable.name() + "'s case value",
                        IndexVariable.EVENT_PARAM, event + "(" + given.value() + ")", given.value()));
            }
            if (variable.value() != null) {
                out.add(new Calling("index variable " + variable.name() + "'s value", IndexVariable.EVENT_PARAM,
                        event + "(" + variable.value() + ")", variable.value()));
            }
        }
        return out;
    }

    // A call, from an expression or a function, of a function the plan doesn't define; or null.
    private static String undefined(final Map<String, String> callers, final Map<String, PlanFunction> byName) {
        final Map<String, String> calls = new LinkedHashMap<>(callers);
        byName.values().forEach(function -> calls.put("function " + function.said(), function.body()));
        for (final Map.Entry<String, String> caller : calls.entrySet()) {
            for (final String name : XsltExpressions.calls(caller.getValue())) {
                if (!byName.containsKey(name)) {
                    return caller.getKey() + " calls plan:" + name + "(), which isn't one of the plan's functions ("
                           + (byName.isEmpty()
                            ? "it has none: define it in functions"
                            : ToolText.list(List.copyOf(byName.keySet()))) + ")";
                }
            }
        }
        return null;
    }

    // A function calling itself, directly or through others, said with the calls; or null.
    private static String recursion(final Map<String, PlanFunction> byName) {
        for (final String start : byName.keySet()) {
            final List<String> path = cycle(start, start, byName, new ArrayList<>(List.of(start)), new HashSet<>());
            if (path != null) {
                return "function " + start + " calls itself (" + String.join(" -> ", path.stream()
                        .map(name -> "plan:" + name).toList()) + "): a plan's functions may not recurse, as an "
                       + "indexing XSLT that never ends would hold up the pipeline";
            }
        }
        return null;
    }

    private static List<String> cycle(final String start,
                                      final String at,
                                      final Map<String, PlanFunction> byName,
                                      final List<String> path,
                                      final Set<String> seen) {
        for (final String name : new LinkedHashSet<>(XsltExpressions.calls(byName.get(at).body()))) {
            if (name.equals(start)) {
                final List<String> found = new ArrayList<>(path);
                found.add(name);
                return found;
            }
            if (byName.containsKey(name) && seen.add(name)) {
                path.add(name);
                final List<String> found = cycle(start, name, byName, path, seen);
                if (found != null) {
                    return found;
                }
                path.removeLast();
            }
        }
        return null;
    }


    // --------------------------------------------------------------------------------


    // An expression of the plan, as the function it is evaluated in reads it.
    private record Calling(String said, String param, String select, String expression) {

    }
}
