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

package stroom.mcp.impl.tools;

import stroom.ai.impl.tools.ToolRefusal;
import stroom.ai.impl.tools.indexing.FieldPlan;
import stroom.ai.impl.tools.indexing.IndexVariable;
import stroom.ai.impl.tools.indexing.PlannedField;
import stroom.ai.impl.tools.validation.XsltExpressions;

import java.util.List;

/// What draft_index_mapping's arguments say of a plan's constants, value expressions and index name variables, and
/// the variables given checked against the plan's index name.
final class IndexPlanArgs {

    /// What the index name is, variables and all.
    static final String INDEX_NAME = "Lucene index doc name, or ES index / data stream name. An ES name may hold "
                                     + "variables set per event, e.g. windows-events{_suffix}-v1, each defined in "
                                     + "index_variables.";
    /// What a constant field is, as the arguments taking fields say it: only on the user's request.
    static final String CONSTANT_FIELD = "Only when the user asks for one: a field holding the same value in every "
                                         + "document, {\"name\": ..., \"type\": \"constant\", \"value\": ...} "
                                         + "with no source (Elasticsearch maps it constant_keyword, Lucene indexes "
                                         + "it as a keyword written in every document).";
    /// How a field's value is computed from its source, said where fields are given.
    static final String VALUE_FIELD = "A field's value may be computed: \"value\", an XPath expression on each value "
                                      + "its source selects (.), the whole Event reachable from it "
                                      + "(ancestor::Event/...), " + XsltExpressions.NO_HIGHER_ORDER + "; each item "
                                      + "it gives is a value, an empty result writes nothing. E.g. a part of a "
                                      + "compound value: \"if (matches(., '^\\d+@')) then replace(., "
                                      + "'^(\\d+)@.*$', '$1') else ()\" (replace() alone gives its input back "
                                      + "where its pattern doesn't match); lower-case(.); hexadecimal (0x17a8) as "
                                      + "a number, type long: \"" + PlannedField.HEX_TO_LONG + "\".";
    /// What an index name variable is, said where the index name is given.
    static final String VARIABLES = "Elasticsearch: the variables in index_name, each set per event: {\"name\": "
                                    + "\"_suffix\", \"cases\": [{\"when\": \"EventDetail/TypeId = ('4103', "
                                    + "'4104')\", \"value\": \"'rs'\"}], \"value\": ..., \"otherwise\": "
                                    + "\"std\"}: the first case whose test holds gives the value, else value (each "
                                    + "an XPath expression on the Event, as drop_when's tests, "
                                    + XsltExpressions.NO_HIGHER_ORDER + "), lower-cased with characters an index "
                                    + "name can't hold made '-'; otherwise (a constant, required) where they give "
                                    + "none. Names start with _ (not indexed). Only when the user asks for an index "
                                    + "name that varies by event.";

    private IndexPlanArgs() {
        // Static only.
    }

    /// The plan with the index name's variables given, refused where they don't fit its name.
    ///
    /// @param plan      The plan drafted.
    /// @param variables The variables given; none leaves the plan as it is.
    /// @return The plan with them.
    /// @throws ToolRefusal if they don't fit its index name (or it has `{...}` with none given).
    static FieldPlan withVariables(final FieldPlan plan, final List<IndexVariable> variables) {
        final FieldPlan with = variables.isEmpty()
                ? plan
                : plan.withIndexVariables(variables);
        final String wrong = with.variablesProblem();
        if (wrong != null) {
            throw new ToolRefusal(wrong + ". Nothing was kept.");
        }
        return with;
    }
}
