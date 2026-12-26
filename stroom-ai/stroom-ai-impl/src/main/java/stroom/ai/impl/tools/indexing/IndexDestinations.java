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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/// The concrete indices an Elasticsearch plan's index name stands for, as far as the plan alone tells them: each
/// variable's constant values (its cases' and its own value where each is a string literal, e.g. `'rs'`, and its
/// `otherwise` where an event can come to it), written as the indexing XSLT writes them (lower-cased, each character
/// an index name can't hold made `-`, an empty value the `otherwise`). A variable whose value is read from the event
/// (any other expression, e.g. `EventSource/System/Environment`) has values only the events tell: the names are then
/// incomplete, and the index name's pattern (each variable `*`) stands for the rest. Used where a check needs a
/// concrete index name before anything is indexed (which index template applies to it), and the index name's pattern
/// where every destination is meant (an Elastic Index doc's search, a template's index_patterns).
public final class IndexDestinations {

    /// The most names given: past these, the names are incomplete.
    public static final int MOST = 50;

    // A string literal in XPath: '...' (a quote doubled within) or "..." (likewise).
    private static final Pattern LITERAL = Pattern.compile("^\\s*(?:'((?:[^']|'')*)'|\"((?:[^\"]|\"\")*)\")\\s*$");
    private static final Pattern INVALID = Pattern.compile(IndexVariable.INVALID);

    private IndexDestinations() {
        // Static only.
    }

    /// @param plan An index plan.
    /// @return The concrete indices its index name stands for, as far as the plan tells them.
    public static Known of(final FieldPlan plan) {
        return of(plan.indexName(), plan.indexVariables());
    }

    /// @param indexName An index name, perhaps with variables, e.g. `windows-events{_suffix}-v1`.
    /// @param variables The definitions of its variables; one not defined has values only the events tell.
    /// @return The concrete indices it stands for, as far as the definitions tell them: the name itself, complete,
    /// without variables.
    public static Known of(final String indexName, final List<IndexVariable> variables) {
        final Set<String> named = IndexNamePatterns.variables(indexName);
        if (named.isEmpty()) {
            return new Known(indexName, indexName, List.of(indexName), true);
        }
        final Map<String, IndexVariable> byName = variables == null
                ? Map.of()
                : variables.stream().collect(Collectors.toMap(IndexVariable::name, Function.identity(),
                        (first, second) -> first));
        boolean complete = true;
        List<Map<String, String>> combinations = new ArrayList<>();
        combinations.add(Map.of());
        for (final String name : named) {
            final Values values = values(byName.get(name));
            complete &= values.complete();
            final List<Map<String, String>> next = new ArrayList<>();
            for (final Map<String, String> combination : combinations) {
                for (final String value : values.values()) {
                    if (next.size() >= MOST) {
                        complete = false;
                        break;
                    }
                    final Map<String, String> extended = new LinkedHashMap<>(combination);
                    extended.put(name, value);
                    next.add(extended);
                }
            }
            combinations = next;
        }
        final Set<String> names = new LinkedHashSet<>();
        for (final Map<String, String> combination : combinations) {
            names.add(IndexNamePatterns.VARIABLE.matcher(indexName).replaceAll(match -> Matcher.quoteReplacement(
                    combination.getOrDefault(match.group(1), match.group()))));
        }
        return new Known(indexName, IndexNamePatterns.wildcarded(indexName), List.copyOf(names), complete);
    }

    /// @param value A variable's value as the plan gives it (an XPath expression).
    /// @return Its value as the indexing XSLT writes it, where it is a string literal (lower-cased, each character an
    /// index name can't hold made `-`; empty where it writes nothing, so the variable's `otherwise` is taken);
    /// empty where it isn't a literal.
    static Optional<String> literal(final String value) {
        if (value == null) {
            return Optional.empty();
        }
        final Matcher matcher = LITERAL.matcher(value);
        if (!matcher.matches()) {
            return Optional.empty();
        }
        final String text = matcher.group(1) != null
                ? matcher.group(1).replace("''", "'")
                : matcher.group(2).replace("\"\"", "\"");
        return Optional.of(INVALID.matcher(text.toLowerCase(Locale.ROOT)).replaceAll("-"));
    }

    // The values a variable can take that the plan tells, and whether they are all it can take.
    private static Values values(final IndexVariable variable) {
        if (variable == null) {
            return new Values(List.of(), false);
        }
        final Set<String> values = new LinkedHashSet<>();
        boolean complete = true;
        boolean toOtherwise = false;
        for (final IndexVariable.Case given : variable.cases()) {
            final Optional<String> written = literal(given.value());
            if (written.isEmpty()) {
                complete = false;
                // A value read from the event may be empty: the otherwise then.
                toOtherwise = true;
            } else if (written.get().isEmpty()) {
                toOtherwise = true;
            } else {
                values.add(written.get());
            }
        }
        if (variable.value() == null) {
            toOtherwise = true;
        } else {
            final Optional<String> written = literal(variable.value());
            if (written.isEmpty()) {
                complete = false;
                toOtherwise = true;
            } else if (written.get().isEmpty()) {
                toOtherwise = true;
            } else {
                values.add(written.get());
            }
        }
        if (toOtherwise) {
            values.add(variable.otherwise());
        }
        return new Values(List.copyOf(values), complete);
    }


    // --------------------------------------------------------------------------------


    /// The concrete indices an index name stands for.
    ///
    /// @param indexName The index name, perhaps with variables.
    /// @param pattern   It with each variable `*`: every index it can stand for, as a search or a template's
    ///                  index_patterns names them.
    /// @param names     The concrete indices told, in the order of the variables' values; the name itself without
    ///                  variables.
    /// @param complete  True where they are every index it can stand for; false where a variable's value is read from
    ///                  the event (or the names are past [#MOST]).
    public record Known(String indexName, String pattern, List<String> names, boolean complete) {

        /// Null names are none.
        public Known {
            names = names == null
                    ? List.of()
                    : List.copyOf(names);
        }

        /// @return True where the index name holds variables.
        public boolean variable() {
            return !pattern.equals(indexName);
        }

        /// @return The names as a check says them: each concrete name, and the pattern for the rest where they are
        /// incomplete.
        public String said() {
            final List<String> quoted = new ArrayList<>(names.stream().map(name -> "'" + name + "'").toList());
            if (!complete) {
                quoted.add("any other index '" + pattern + "' covers (a variable's value is read from the event)");
            }
            return String.join(", ", quoted);
        }
    }


    // --------------------------------------------------------------------------------


    // A variable's values the plan tells, and whether they are all.
    private record Values(List<String> values, boolean complete) {

    }
}
