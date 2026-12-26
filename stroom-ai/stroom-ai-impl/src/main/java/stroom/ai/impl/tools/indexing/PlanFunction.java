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
import stroom.ai.impl.tools.validation.XsltExpressions;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

/// A function an index plan defines itself, for logic several of its expressions share: its fields' value
/// expressions and its index name variables call it as `plan:<name>(...)`. The indexing XSLT holds it as an
/// `xsl:function` beside the functions generated for the expressions ([PlanExpressions]), and the tools' checks
/// compile and call the same text ([XsltExpressions]). E.g. `{"name": "code", "params": ["t"], "body":
/// "replace($t, '^(\\d+)@.*$', '$1')"}`, called as `plan:code(.)`.
///
/// @param name   Its local name: a letter or `_`, then letters, digits, `.`, `-` or `_`; none starting as the
///               generated functions' names do ([#RESERVED]).
/// @param params Its parameters' names, as `name` is written, each read in the body as `$<name>` (any sequence);
///               none for a function of no arguments.
/// @param as     Its result's sequence type, e.g. `xs:string?`; null for any sequence.
/// @param body   An XPath expression on its parameters giving its result: no context item (the parameters are
///               what it reads), no inline or higher-order functions, and no call of itself, directly or through
///               another (refused: [PlanFunctions]).
public record PlanFunction(String name, List<String> params, String as, String body) {

    /// How the names of the functions generated for a plan's expressions start: a plan's own function may not.
    public static final List<String> RESERVED = List.of("value-", "variable_");

    private static final Pattern NAME = Pattern.compile("^[A-Za-z_][A-Za-z0-9_.-]*$");

    /// Fills in the defaults for nulls.
    public PlanFunction {
        params = List.copyOf(Objects.requireNonNullElse(params, List.of()));
    }

    /// Reads one from JSON-like values, validating it with lax types and its own checks.
    ///
    /// @param reader The reader, collecting the errors.
    /// @param input  The value given.
    /// @param loc    Where it is.
    /// @return It, or null (with the errors noted) if it doesn't validate.
    public static PlanFunction read(final ModelReader reader, final Object input, final List<Object> loc) {
        final ModelReader.Fields fields = reader.fields(input, loc, "PlanFunction");
        if (fields == null) {
            return null;
        }
        final PlanFunction function = new PlanFunction(
                fields.requiredString("name"),
                fields.strings("params"),
                fields.optionalString("as"),
                fields.requiredString("body"));
        if (fields.ok()) {
            final String wrong = problem(function);
            if (wrong != null) {
                fields.valueError(wrong);
            }
        }
        return fields.ok()
                ? function
                : null;
    }

    // What is wrong with a function on its own, or null: its name, its parameters' names, an empty body or one
    // refused. Whether it compiles is checked with the plan's other functions, which it may call.
    private static String problem(final PlanFunction function) {
        if (!NAME.matcher(function.name()).matches()) {
            return "function '" + function.name() + "': name it with a letter or _ first, then letters, digits, "
                   + "., - or _ (e.g. event-code), and call it as plan:<name>(...)";
        }
        for (final String reserved : RESERVED) {
            if (function.name().startsWith(reserved)) {
                return "function " + function.name() + ": a name starting " + reserved + " is the tools' own (the "
                       + "functions they write for the plan's expressions); name it otherwise";
            }
        }
        final Set<String> seen = new HashSet<>();
        for (final String param : function.params()) {
            if (!NAME.matcher(param).matches()) {
                return "function " + function.name() + "'s parameter '" + param + "': name it with a letter or _ "
                       + "first, then letters, digits, ., - or _, and read it in the body as $<name>";
            }
            if (!seen.add(param)) {
                return "function " + function.name() + " has the parameter " + param + " twice";
            }
        }
        if (function.body().isBlank()) {
            return "function " + function.name() + "'s body is empty: give the XPath expression giving its result";
        }
        if (function.as() != null && function.as().isBlank()) {
            return "function " + function.name() + "'s as is empty: give its result's sequence type (e.g. "
                   + "xs:string?), or leave it out for any";
        }
        final String refused = XsltExpressions.refused(function.body());
        if (refused != null) {
            return "function " + function.name() + "'s body can't be written: " + refused;
        }
        return null;
    }

    /// @return It as the evaluator compiles it and the indexing XSLT holds it.
    public XsltExpressions.Declared declared() {
        return new XsltExpressions.Declared(name, params, as, body);
    }

    /// @return How it is called, e.g. `plan:code($t)`.
    public String said() {
        return XsltExpressions.PREFIX + ":" + name + "(" + String.join(", ",
                params.stream().map(param -> "$" + param).toList()) + ")";
    }

    /// @return It as JSON, the form it is kept in.
    public Map<String, Object> toJson() {
        final Map<String, Object> json = new LinkedHashMap<>();
        json.put("name", name);
        json.put("params", List.copyOf(params));
        if (as != null) {
            json.put("as", as);
        }
        json.put("body", body);
        return json;
    }
}
