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

import stroom.ai.impl.tools.generation.ModelReader;
import stroom.ai.impl.tools.generation.XPathText;
import stroom.ai.impl.tools.validation.XsltExpressions;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/// A variable in an Elasticsearch plan's index name (`windows-events{_suffix}-v1`), set for each event: Stroom's
/// Elasticsearch indexing filter sends each document to the index its root field of that name completes. The value
/// is the first case's whose test holds, else the variable's own (each an XPath expression on the Event, as
/// `drop_when`'s tests are), lower-cased with every character an index name can't hold made a `-`; one that is
/// empty is the constant `otherwise` (the filter fails a document whose variable is empty or missing). E.g.
/// `_suffix`: `rs` (short retention) for PowerShell's event types, `std` for the rest.
///
/// @param name      The variable's name, as the index name holds it in braces: `_` then letters, digits or `_`, so
///                  the indexing filter leaves it out of the document (it drops fields whose names start with `_`).
/// @param cases     Its values by condition, the first whose test holds; none for the variable's own value alone.
/// @param value     `value`: its value where no case holds, an XPath expression on the Event, e.g.
///                  `EventSource/System/Environment`; null for `otherwise` there.
/// @param otherwise The value where the others give none: a constant, a valid part of an index name (lower case, none
///                  of `\ / * ? " < > | , # :` or white space).
public record IndexVariable(String name, List<Case> cases, String value, String otherwise) {

    /// The parameter a variable's function reads: the Event.
    public static final String EVENT_PARAM = "event";
    /// The characters an index name can't hold (Elasticsearch's, and its colon), as an XPath and a Java regular
    /// expression alike: each is written as `-`.
    public static final String INVALID = "[\\\\/*?\"<>|,#:\\s]";
    /// The longest index name Elasticsearch takes, in UTF-8 bytes.
    public static final int LONGEST_NAME = 255;

    private static final Pattern NAME = Pattern.compile("^_[A-Za-z0-9_]+$");
    private static final Pattern INVALID_CHARACTER = Pattern.compile(INVALID);

    /// Fills in the defaults for nulls.
    public IndexVariable {
        cases = List.copyOf(Objects.requireNonNullElse(cases, List.of()));
    }

    /// Reads one from JSON-like values, validating it with lax types and its own checks.
    ///
    /// @param reader The reader, collecting the errors.
    /// @param input  The value given.
    /// @param loc    Where it is.
    /// @return It, or null (with the errors noted) if it doesn't validate.
    public static IndexVariable read(final ModelReader reader, final Object input, final List<Object> loc) {
        final ModelReader.Fields fields = reader.fields(input, loc, "IndexVariable");
        if (fields == null) {
            return null;
        }
        final IndexVariable variable = new IndexVariable(
                fields.requiredString("name"),
                fields.models("cases", (value, at) -> Case.read(reader, value, at)),
                fields.optionalString("value"),
                fields.requiredString("otherwise"));
        if (fields.ok()) {
            final String wrong = problem(variable);
            if (wrong != null) {
                fields.valueError(wrong);
            }
        }
        return fields.ok()
                ? variable
                : null;
    }

    // What is wrong with a variable on its own, or null.
    private static String problem(final IndexVariable variable) {
        if (!NAME.matcher(variable.name()).matches()) {
            return "index variable '" + variable.name() + "': name it _ then letters, digits or _ (e.g. _suffix): "
                   + "Stroom's Elasticsearch indexing filter leaves a field whose name starts with _ out of the "
                   + "document, so the variable names the index without being indexed";
        }
        final String otherwise = partProblem(variable.otherwise());
        if (otherwise != null) {
            return "index variable " + variable.name() + "'s otherwise '" + variable.otherwise() + "' " + otherwise
                   + ": it is the value where the expressions give none, so every document has one";
        }
        if (variable.cases().isEmpty() && variable.value() == null) {
            return "index variable " + variable.name() + " has neither cases nor value: give either (each an XPath "
                   + "expression on the Event); a name part every document shares is written in the index name "
                   + "itself";
        }
        for (final Case given : variable.cases()) {
            final String when = expressionProblem("boolean(" + given.when() + ")", given.when());
            if (when != null) {
                return "index variable " + variable.name() + "'s case when " + given.when() + " can't be tested: "
                       + when;
            }
            final String value = expressionProblem("(" + given.value() + ")", given.value());
            if (value != null) {
                return "index variable " + variable.name() + "'s case value " + given.value() + " can't be "
                       + "written: " + value;
            }
        }
        if (variable.value() != null) {
            final String value = expressionProblem("(" + variable.value() + ")", variable.value());
            if (value != null) {
                return "index variable " + variable.name() + "'s value " + variable.value() + " can't be written: "
                       + value;
            }
        }
        return null;
    }

    private static String expressionProblem(final String body, final String expression) {
        if (expression.isBlank()) {
            return "it is empty";
        }
        return XsltExpressions.problem(EVENT_PARAM, "$" + EVENT_PARAM + " ! " + body, expression);
    }

    /// @param part A part of an index name (a variable's value).
    /// @return What makes it no valid part, or null: empty, not lower case, or holding a character an index name
    /// can't (`\ / * ? " < > | , # :` or white space).
    public static String partProblem(final String part) {
        if (part == null || part.isEmpty()) {
            return "is empty";
        }
        if (!part.equals(part.toLowerCase())) {
            return "isn't lower case";
        }
        if (INVALID_CHARACTER.matcher(part).find()) {
            return "holds a character an index name can't (\\ / * ? \" < > | , # : or white space)";
        }
        return null;
    }

    /// @param name A whole index name, its variables filled in.
    /// @return Why Elasticsearch would refuse it, or null: not lower case, a character it can't hold, starting with
    /// `-`, `_` or `+`, `.` or `..`, or longer than [#LONGEST_NAME] bytes.
    public static String nameProblem(final String name) {
        final String part = partProblem(name);
        if (part != null) {
            return "the index name '" + name + "' " + part;
        }
        if (name.startsWith("-") || name.startsWith("_") || name.startsWith("+")) {
            return "the index name '" + name + "' starts with " + name.charAt(0) + ", which Elasticsearch refuses";
        }
        if (".".equals(name) || "..".equals(name)) {
            return "the index name '" + name + "' isn't one Elasticsearch takes";
        }
        final int bytes = name.getBytes(StandardCharsets.UTF_8).length;
        if (bytes > LONGEST_NAME) {
            return "the index name '" + name + "' is " + bytes + " bytes long, past Elasticsearch's "
                   + LONGEST_NAME;
        }
        return null;
    }

    /// The body of the function giving the variable's value from the Event (`$event`): the first case's whose test
    /// holds, else its own value; each value lower-cased and its invalid characters made `-`; the first that isn't
    /// empty, else `otherwise`.
    ///
    /// @return The XPath.
    public String select() {
        String chosen = value == null
                ? "()"
                : "(" + value + ")";
        for (int n = cases.size() - 1; n >= 0; n--) {
            chosen = "if (" + cases.get(n).when() + ") then (" + cases.get(n).value() + ") else " + chosen;
        }
        return "$" + EVENT_PARAM + " ! ((((" + chosen + ") ! replace(lower-case(string(.)), "
               + XPathText.literal(INVALID) + ", '-'))[. != ''], " + XPathText.literal(otherwise) + ")[1])";
    }

    /// @return What it is, as a comment or a table says it: its cases, its own value and its otherwise.
    public String said() {
        final List<String> parts = new ArrayList<>();
        cases.forEach(given -> parts.add("when " + given.when() + " then " + given.value()));
        if (value != null) {
            parts.add((cases.isEmpty()
                    ? ""
                    : "else ") + value);
        }
        parts.add("otherwise '" + otherwise + "'");
        return String.join("; ", parts);
    }

    /// @return It as JSON, the form it is kept in.
    public Map<String, Object> toJson() {
        final Map<String, Object> json = new LinkedHashMap<>();
        json.put("name", name);
        if (!cases.isEmpty()) {
            json.put("cases", cases.stream().map(Case::toJson).toList());
        }
        if (value != null) {
            json.put("value", value);
        }
        json.put("otherwise", otherwise);
        return json;
    }


    // --------------------------------------------------------------------------------


    /// A variable's value where a test holds.
    ///
    /// @param when  An XPath test on the Event, e.g. `EventDetail/TypeId = ('4103', '4104')`.
    /// @param value The value then, an XPath expression on the Event, e.g. `'rs'`.
    public record Case(String when, String value) {

        static Case read(final ModelReader reader, final Object input, final List<Object> loc) {
            final ModelReader.Fields fields = reader.fields(input, loc, "IndexVariableCase");
            if (fields == null) {
                return null;
            }
            final Case given = new Case(fields.requiredString("when"), fields.requiredString("value"));
            return fields.ok()
                    ? given
                    : null;
        }

        /// @return It as JSON, the form it is kept in.
        public Map<String, Object> toJson() {
            final Map<String, Object> json = new LinkedHashMap<>();
            json.put("when", when);
            json.put("value", value);
            return json;
        }
    }
}
