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

import stroom.ai.impl.tools.ToolRefusal;
import stroom.ai.impl.tools.generation.MappingChanges;
import stroom.ai.impl.tools.generation.MappingValidationException;
import stroom.ai.impl.tools.generation.XsltStyle;
import stroom.ai.impl.tools.sample.ToolJson;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// An index plan's own functions: called from its value expressions and index variables, written into the indexing
/// XSLT and evaluated by the draft's sample values alike, kept with the plan, amended by changes=, and refused where
/// they or their calls can't be written.
class TestPlanFunctions {

    private static final String NS = "event-logging:3";
    // The n-th part of a compound TypeId (4624@Microsoft-Windows/Security@1), none where there is no such part.
    private static final Map<String, Object> PART = function("type-part", List.of("t", "n"), "xs:string?",
            "tokenize(string($t), '@')[$n]");
    // The log part, through the function above.
    private static final Map<String, Object> LOG = function("log-name", List.of("t"), null,
            "plan:type-part($t, 2)");

    @Test
    void theXsltAndTheSampleValuesCallTheFunctionsAlike() throws Exception {
        final FieldPlan plan = plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG));
        final List<String> records = records();

        final List<Map<String, Object>> documents = documents(plan, records);
        final PlannedValues values = PlannedValues.of(plan, records);

        assertThat(documents).hasSize(records.size());
        for (final String field : List.of("event.code", "event.provider", "event.version")) {
            assertThat(values.written(field).perEvent()).as(field)
                    .isEqualTo(documents.stream().map(document -> written(document, field)).toList());
        }
        assertThat(values.written("event.code").perEvent()).containsExactly(List.of("4624"), List.of(),
                List.of("7"));
        assertThat(values.written("event.provider").perEvent()).containsExactly(
                List.of("Microsoft-Windows/Security"), List.of(), List.of("Sysmon"));
        assertThat(documents.stream().map(document -> document.get("_log")).toList())
                .containsExactly("microsoft-windows-security", "unknown", "sysmon");
        assertThat(values.indexNames()).containsExactly(Map.entry("windows-microsoft-windows-security-v1", 1),
                Map.entry("windows-unknown-v1", 1), Map.entry("windows-sysmon-v1", 1));
    }

    @Test
    void theXsltHoldsTheFunctionsBeforeTheGeneratedOnes() {
        final String xslt = plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG)).xslt();

        assertThat(xslt).contains("<xsl:function name=\"plan:type-part\" as=\"xs:string?\" visibility=\"public\">\n"
                                  + "    <xsl:param name=\"t\" as=\"item()*\"/>\n"
                                  + "    <xsl:param name=\"n\" as=\"item()*\"/>\n"
                                  + "    <xsl:sequence select=\"tokenize(string($t), '@')[$n]\"/>")
                .contains("<xsl:function name=\"plan:log-name\" as=\"item()*\"")
                .contains("<!-- The plan's function plan:type-part($t, $n), which its expressions call -->");
        assertThat(xslt.indexOf("plan:type-part\" as")).isLessThan(xslt.indexOf("plan:value-event.code\""));
        // A Lucene plan's XSLT calls them too.
        final String lucene = IndexingFixtures.transformWithHexToDec(plan("lucene", "windows", List.of(PART, LOG))
                .xslt(), records().getFirst());
        assertThat(lucene).contains("<data name=\"event.code\" value=\"4624\"")
                .contains("<data name=\"event.provider\" value=\"Microsoft-Windows/Security\"");
    }

    @Test
    void functionsReadBackAsGivenAndAPlanWithoutAnyIsWrittenAsBefore() {
        final FieldPlan plan = plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG));

        final Map<String, Object> json = plan.toJson();
        assertThat(json.get("functions")).isEqualTo(List.of(PART, LOG));
        assertThat(FieldPlan.fromJson(json)).isEqualTo(plan);
        assertThat(ToolJson.dumps(FieldPlan.fromJson(IndexingFixtures.json(ToolJson.dumps(json))).toJson()))
                .isEqualTo(ToolJson.dumps(json));
        assertThat(plan.withFunctions(List.of()).withFields(List.of(PlannedField.of("@timestamp", "date",
                "EventTime/TimeCreated"))).withIndexVariables(List.of()).withIndexName("windows").toJson())
                .doesNotContainKey("functions");
        // Every copy of the plan keeps them.
        assertThat(plan.withStyle(XsltStyle.DEFAULT).withEventsNamespace("acme:1").withImports(List.of("x"))
                .withConvention("ecs", List.of("acme")).withStandIns(Map.of("-", Discovery.LEAVE_OUT)).functions())
                .isEqualTo(plan.functions());
    }

    @Test
    void changesAddReplaceAndRemoveFunctionsByName() {
        final Map<String, Object> json = plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG)).toJson();
        final Map<String, Object> unused = function("upper", List.of("s"), null, "upper-case($s)");
        final Map<String, Object> narrower = function("type-part", List.of("t", "n"), "xs:string?",
                "tokenize(normalize-space($t), '@')[$n]");

        final MappingChanges.Applied added = MappingChanges.applyPlanChanges(new LinkedHashMap<>(json),
                Map.of("functions", List.of(unused, narrower)));
        final FieldPlan changed = FieldPlan.fromJson(added.merged());
        assertThat(added.done()).containsExactly("function 'upper' added", "function 'type-part' replaced");
        assertThat(changed.functions()).extracting(PlanFunction::name).containsExactly("type-part", "log-name",
                "upper");
        assertThat(changed.functions().getFirst().body()).isEqualTo("tokenize(normalize-space($t), '@')[$n]");
        // A change of a field leaves the functions as they are.
        assertThat(FieldPlan.fromJson(MappingChanges.applyPlanChanges(new LinkedHashMap<>(json), Map.of("fields",
                List.of(field("user.name", "keyword", "EventSource/User/Id", "lower-case(.)")))).merged())
                .functions()).isEqualTo(FieldPlan.fromJson(json).functions());

        final MappingChanges.Applied removed = MappingChanges.applyPlanChanges(added.merged(),
                Map.of("functions", List.of(Map.of("name", "upper", "remove", true))));
        assertThat(removed.done()).containsExactly("function 'upper' removed");
        assertThat(FieldPlan.fromJson(removed.merged()).functions()).extracting(PlanFunction::name)
                .containsExactly("type-part", "log-name");
        assertThatThrownBy(() -> MappingChanges.applyPlanChanges(new LinkedHashMap<>(json),
                Map.of("functions", List.of(Map.of("name", "nope", "remove", true)))))
                .isInstanceOf(ToolRefusal.class).hasMessageContaining("changes.functions removes 'nope'")
                .hasMessageContaining("type-part");
        // Removing a function an expression still calls leaves a plan that isn't valid.
        final Map<String, Object> called = MappingChanges.applyPlanChanges(new LinkedHashMap<>(json),
                Map.of("functions", List.of(Map.of("name", "log-name", "remove", true)))).merged();
        assertThatThrownBy(() -> FieldPlan.fromJson(called)).isInstanceOf(MappingValidationException.class)
                .hasMessageContaining("calls plan:log-name()");
    }

    @Test
    void aFunctionNoExpressionReachesIsUnused() {
        final Map<String, Object> upper = function("upper", List.of("s"), null, "upper-case($s)");
        final Map<String, Object> shout = function("shout", List.of("s"), null, "concat(plan:upper($s), '!')");

        final FieldPlan plan = plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG, upper, shout));

        // shout is called by nothing, and upper only by shout.
        assertThat(PlanFunctions.unused(plan)).containsExactly("upper", "shout");
        assertThat(PlanFunctions.unusedNotes(plan)).first().asString().startsWith("function upper is called by no "
                                                                                  + "field value or index variable");
        assertThat(PlanFunctions.unused(plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG)))).isEmpty();
    }

    @Test
    void aFunctionThatDoesNotCompileIsNamed() {
        final Map<String, Object> bad = function("bad", List.of("a"), null, "concat($a, ");
        final Map<String, Object> badType = function("typed", List.of("a"), "xs:nosuch", "string($a)");

        assertThatThrownBy(() -> plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG, bad)))
                .isInstanceOf(MappingValidationException.class)
                .hasMessageContaining("function plan:bad($a) doesn't compile")
                .hasMessageNotContaining("plan:type-part($t, $n) doesn't compile");
        assertThatThrownBy(() -> plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG, badType)))
                .isInstanceOf(MappingValidationException.class)
                .hasMessageContaining("function plan:typed($a) doesn't compile");
        // A parameter the body doesn't declare.
        assertThatThrownBy(() -> plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG,
                function("loose", List.of("a"), null, "string($b)"))))
                .isInstanceOf(MappingValidationException.class)
                .hasMessageContaining("function plan:loose($a) doesn't compile");
        // No inline functions in Saxon-HE.
        assertThatThrownBy(() -> plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG,
                function("inline", List.of("a"), null, "function($x) { $x }($a)"))))
                .isInstanceOf(MappingValidationException.class)
                .hasMessageContaining("plan:inline($a)");
    }

    @Test
    void aCallThatDoesNotFitTheFunctionIsRefusedNamingTheExpression() {
        final List<Map<String, Object>> fields = new ArrayList<>(fields());
        fields.add(field("event.kind", "keyword", "EventDetail/TypeId", "plan:type-part(.)"));

        assertThatThrownBy(() -> plan("elasticsearch", "windows-{_log}-v1", fields, List.of(PART, LOG)))
                .isInstanceOf(MappingValidationException.class)
                .hasMessageContaining("field event.kind's value plan:type-part(.) can't be written")
                .hasMessageContaining("XPST0017");
    }

    @Test
    void functionsReadingOutsideTheEventOrCallingStroomsOthersAreRefused() {
        assertThatThrownBy(() -> plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG,
                function("leak", List.of(), null, "unparsed-text('/etc/passwd')"))))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("function leak's body");
        assertThatThrownBy(() -> plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG,
                function("lookup", List.of("k"), null, "stroom:lookup('codes', $k)"))))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("stroom:lookup");
        // An expression calling a function is still refused for what it reads itself.
        final List<Map<String, Object>> fields = new ArrayList<>(fields());
        fields.add(field("event.kind", "keyword", "EventDetail/TypeId", "plan:type-part(doc('x.xml'), 1)"));
        assertThatThrownBy(() -> plan("elasticsearch", "windows-{_log}-v1", fields, List.of(PART, LOG)))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("it calls doc()");
    }

    @Test
    void namesParametersAndCallsAreChecked() {
        assertThatThrownBy(() -> plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG,
                function("value-x", List.of(), null, "1"))))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("the tools' own");
        assertThatThrownBy(() -> plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG,
                function("variable_x", List.of(), null, "1"))))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("the tools' own");
        assertThatThrownBy(() -> plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG,
                function("plan:x", List.of(), null, "1"))))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("name it with a letter");
        assertThatThrownBy(() -> plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG,
                function("x", List.of("$a"), null, "1"))))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("parameter '$a'");
        assertThatThrownBy(() -> plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG,
                function("x", List.of("a", "a"), null, "$a"))))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("twice");
        assertThatThrownBy(() -> plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG,
                function("x", List.of(), null, " "))))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("body is empty");
        assertThatThrownBy(() -> plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG, PART)))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("type-part is given twice");
        // Called but not defined.
        assertThatThrownBy(() -> plan("elasticsearch", "windows-{_log}-v1", List.of(PART)))
                .isInstanceOf(MappingValidationException.class)
                .hasMessageContaining("calls plan:log-name(), which isn't one of the plan's functions");
        assertThatThrownBy(() -> plan("elasticsearch", "windows-{_log}-v1", List.of()))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("it has none");
        // A call inside a string literal is no call.
        assertThat(PlanFunctions.unused(plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG,
                function("quoted", List.of(), null, "'plan:type-part(1)'"))))).containsExactly("quoted");
    }

    @Test
    void aFunctionCallingItselfIsRefused() {
        assertThatThrownBy(() -> plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG,
                function("loop", List.of("a"), null, "plan:loop($a)"))))
                .isInstanceOf(MappingValidationException.class)
                .hasMessageContaining("function loop calls itself (plan:loop -> plan:loop)");
        assertThatThrownBy(() -> plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG,
                function("ping", List.of("a"), null, "plan:pong($a)"),
                function("pong", List.of("a"), null, "plan:ping($a)"))))
                .isInstanceOf(MappingValidationException.class)
                .hasMessageContaining("function ping calls itself (plan:ping -> plan:pong -> plan:ping)");
    }

    @Test
    void dropWhenAndDiscoveryPlansCallNoFunction() {
        final Map<String, Object> json = plan("elasticsearch", "windows-{_log}-v1", List.of(PART, LOG)).toJson();
        json.put("drop_when", List.of("plan:type-part(EventDetail/TypeId, 1) = '4634'"));

        assertThatThrownBy(() -> FieldPlan.fromJson(json)).isInstanceOf(MappingValidationException.class)
                .hasMessageContaining("drop_when's tests are read as plain XPath");
        final FieldPlan discovery = FieldPlan.forDiscovery("raw", new Discovery("json", null, "ts", false,
                null, Map.of(), List.of(), true, 1024, 2000, Map.of()))
                .withFunctions(List.of(new PlanFunction("one", List.of(), null, "1")));
        assertThat(PlanFunctions.problem(discovery)).contains("discovery index");
    }

    // Three events: a Windows Security logon, a heartbeat with no compound TypeId, a Sysmon one.
    private static List<String> records() {
        return List.of(event("4624@Microsoft-Windows/Security@1"), event("heartbeat"), event("7@Sysmon@2"));
    }

    private static String event(final String typeId) {
        return "<Events xmlns=\"" + NS + "\"><Event><EventTime><TimeCreated>2026-01-01T00:00:00.000Z</TimeCreated>"
               + "</EventTime><EventSource><User><Id>Émile</Id></User></EventSource><EventDetail><TypeId>" + typeId
               + "</TypeId></EventDetail></Event></Events>";
    }

    private static FieldPlan plan(final String backend,
                                  final String indexName,
                                  final List<Map<String, Object>> functions) {
        return plan(backend, indexName, fields(), functions);
    }

    private static FieldPlan plan(final String backend,
                                  final String indexName,
                                  final List<Map<String, Object>> fields,
                                  final List<Map<String, Object>> functions) {
        final Map<String, Object> json = new LinkedHashMap<>();
        json.put("backend", backend);
        json.put("index_name", indexName);
        json.put("time_field", "@timestamp");
        json.put("fields", fields);
        if (indexName.contains("{_log}")) {
            final Map<String, Object> variable = new LinkedHashMap<>();
            variable.put("name", "_log");
            variable.put("value", "plan:log-name(EventDetail/TypeId)");
            variable.put("otherwise", "unknown");
            json.put("index_variables", List.of(variable));
        }
        json.put("functions", functions);
        return FieldPlan.fromJson(json);
    }

    private static List<Map<String, Object>> fields() {
        return List.of(
                field("@timestamp", "date", "EventTime/TimeCreated", null),
                field("event.code", "long", "EventDetail/TypeId", "plan:type-part(., 1)[matches(., '^\\d+$')]"),
                field("event.provider", "keyword", "EventDetail/TypeId", "plan:log-name(.)"),
                field("event.version", "keyword", "EventDetail/TypeId", "plan:type-part(., 3)"),
                field("user.name", "keyword", "EventSource/User/Id", "lower-case(.)"));
    }

    private static Map<String, Object> field(final String name,
                                             final String type,
                                             final String source,
                                             final String value) {
        final Map<String, Object> json = new LinkedHashMap<>();
        json.put("name", name);
        json.put("type", type);
        json.put("source", source);
        if (value != null) {
            json.put("value", value);
        }
        return json;
    }

    private static Map<String, Object> function(final String name,
                                                final List<String> params,
                                                final String as,
                                                final String body) {
        final Map<String, Object> json = new LinkedHashMap<>();
        json.put("name", name);
        json.put("params", params);
        if (as != null) {
            json.put("as", as);
        }
        json.put("body", body);
        return json;
    }

    // Each record's document, as JSON (the fields nested by their dotted names).
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> documents(final FieldPlan plan, final List<String> records) {
        return records.stream()
                .map(record -> (List<Object>) ToolJson.loads(IndexingFixtures.xmlToJson(
                        IndexingFixtures.transformWithHexToDec(plan.xslt(), record))))
                .flatMap(List::stream)
                .map(document -> (Map<String, Object>) document)
                .toList();
    }

    // A field's values in a document, as text: none, one, or an array's.
    private static List<String> written(final Map<String, Object> document, final String field) {
        Object value = document;
        for (final String part : field.split("\\.")) {
            if (!(value instanceof final Map<?, ?> map)) {
                return List.of();
            }
            value = map.get(part);
        }
        if (value == null) {
            return List.of();
        }
        if (value instanceof final List<?> list) {
            return list.stream().map(TestPlanFunctions::text).toList();
        }
        return List.of(text(value));
    }

    private static String text(final Object value) {
        return value instanceof final Double number && number == Math.rint(number)
                ? Long.toString(number.longValue())
                : String.valueOf(value);
    }
}
