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

import stroom.ai.impl.tools.generation.MappingChanges;
import stroom.ai.impl.tools.generation.MappingValidationException;
import stroom.ai.impl.tools.sample.ToolJson;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// A plan's value expressions and index name variables: the indexing XSLT writes what the draft's sample values
/// (read by [PlannedValues]) say it writes, event by event.
class TestPlanExpressions {

    private static final String NS = "event-logging:3";
    private static final String CODE = "if (matches(., '^\\d+@')) then replace(., '^(\\d+)@.*$', '$1') else ()";
    private static final String LOG = "if (matches(., '^[^@]+@[^@]+@')) then replace(., '^[^@]+@([^@]+)@.*$', '$1') "
                                      + "else ()";
    private static final String VERSION = "if (matches(., '@\\d+$')) then replace(., '^.*@(\\d+)$', '$1') else ()";
    private static final String KIND = "if (matches(., 'log(on|off)', 'i')) then "
                                       + "lower-case(replace(., '^.*(log(on|off)).*$', '$1', 'i')) else 'other'";

    @Test
    void theXsltWritesWhatTheSampleValuesSayEventByEvent() throws Exception {
        final FieldPlan plan = plan("elasticsearch", "windows-{_log}-{_kind}-v1", variables());
        final List<String> records = records();

        final List<Map<String, Object>> documents = documents(plan, records);
        final PlannedValues values = PlannedValues.of(plan, records);

        assertThat(documents).hasSize(records.size());
        for (final String field : List.of("event.code", "event.provider", "event.version", "event.action",
                "user.name", "related.user", "host.label", "user.ids", "event.outcome", "process.pid")) {
            final List<List<String>> written = documents.stream().map(document -> written(document, field)).toList();
            assertThat(values.written(field).perEvent()).as(field).isEqualTo(written);
        }
        // The index names, as Stroom's indexing filter fills them from the documents' _ fields.
        final Map<String, Integer> named = new LinkedHashMap<>();
        documents.forEach(document -> named.merge("windows-" + document.get("_log") + "-" + document.get("_kind")
                                                  + "-v1", 1, Integer::sum));
        assertThat(values.indexNames()).isEqualTo(named);
    }

    @Test
    void aCompoundTypeIdIsSplitThreeWaysAndANonMatchingOneWritesNothing() {
        final PlannedValues values = PlannedValues.of(plan("elasticsearch", "windows-v1", List.of()), records());

        assertThat(values.written("event.code").perEvent()).containsExactly(List.of("4624"), List.of("4634"),
                List.of(), List.of("7"));
        assertThat(values.written("event.provider").perEvent()).containsExactly(
                List.of("Microsoft-Windows/Security"), List.of("Microsoft-Windows/Security"), List.of(),
                List.of("Sys mon"));
        assertThat(values.written("event.version").perEvent()).containsExactly(List.of("1"), List.of("0"),
                List.of(), List.of("2"));
    }

    @Test
    void regexGroupsAlternationAndTheCaseInsensitiveFlagAreEvaluated() {
        final PlannedValues values = PlannedValues.of(plan("elasticsearch", "windows-v1", List.of()), records());

        assertThat(values.written("event.action").perEvent()).containsExactly(List.of("logon"), List.of("logoff"),
                List.of("other"), List.of("other"));
    }

    @Test
    void lowerCaseTakesNonAsciiLettersAndEachValueOfAnArray() {
        final List<Map<String, Object>> documents = documents(plan("elasticsearch", "windows-v1", List.of()),
                records());

        assertThat(written(documents.getFirst(), "user.name")).containsExactly("émile");
        assertThat(written(documents.getFirst(), "related.user")).containsExactly("émile", "bob", "émile");
        assertThat(documents.getFirst().get("related")).isInstanceOf(Map.class);
        assertThat(((Map<?, ?>) documents.getFirst().get("related")).get("user")).isInstanceOf(List.class);
    }

    @Test
    void anExpressionReadsTheWholeEventAndDistinctValuesWritesEachOnce() {
        final List<Map<String, Object>> documents = documents(plan("elasticsearch", "windows-v1", List.of()),
                records());

        assertThat(written(documents.getFirst(), "host.label")).containsExactly("ws01/WinSec");
        assertThat(written(documents.getFirst(), "user.ids")).containsExactly("ÉMILE", "bob", "émile");
        assertThat(written(documents.get(1), "user.ids")).containsExactly("carol");
        // A constant isn't written: Elasticsearch fills it from the mapping, and it is searched as every event's.
        assertThat(written(documents.getFirst(), "organisation")).isEmpty();
        assertThat(PlannedValues.of(plan("elasticsearch", "windows-v1", List.of()), records()).written("organisation")
                .perEvent()).containsOnly(List.of("Acme"));
    }

    @Test
    void aValueExpressionThenTheOutcomeAndHexExpressionsAreWritten() {
        final List<Map<String, Object>> documents = documents(plan("elasticsearch", "windows-v1", List.of()),
                records());

        assertThat(documents.stream().map(document -> written(document, "event.outcome")).toList())
                .containsExactly(List.of("success"), List.of("failure"), List.of(), List.of());
        assertThat(documents.stream().map(document -> written(document, "process.pid")).toList())
                .containsExactly(List.of("6056"), List.of(), List.of("26"), List.of());
        // A number field is written as a JSON number.
        assertThat(((Map<?, ?>) documents.getFirst().get("event")).get("code")).isEqualTo(4624L);
    }

    @Test
    void aLuceneRecordHoldsWhatTheSampleValuesSay() {
        final FieldPlan plan = plan("lucene", "windows", List.of());
        final String written = IndexingFixtures.transformWithHexToDec(plan.xslt(), records().getFirst());

        assertThat(written).contains("<data name=\"event.code\" value=\"4624\"")
                .contains("<data name=\"event.provider\" value=\"Microsoft-Windows/Security\"")
                .contains("<data name=\"user.name\" value=\"émile\"")
                .contains("<data name=\"related.user\" value=\"émile\"")
                .contains("<data name=\"related.user\" value=\"bob\"")
                .contains("<data name=\"process.pid\" value=\"6056\"");
        assertThat(IndexingFixtures.transformWithHexToDec(plan.xslt(), records().get(2)))
                .doesNotContain("event.code");
    }

    @Test
    void theIndexVariablesNameEachEventsIndex() throws Exception {
        final FieldPlan plan = plan("elasticsearch", "windows-{_log}-{_kind}-v1", variables());
        final List<Map<String, Object>> documents = documents(plan, records());

        // The first case that holds, its value lower-cased and its slash made a hyphen.
        assertThat(documents.getFirst()).containsEntry("_log", "microsoft-windows-security")
                .containsEntry("_kind", "auth");
        // No case holds and the value gives nothing: otherwise.
        assertThat(documents.get(2)).containsEntry("_log", "unknown").containsEntry("_kind", "other");
        // A space made a hyphen too.
        assertThat(documents.get(3)).containsEntry("_log", "sys-mon");
        assertThat(PlannedValues.of(plan, records()).indexNames()).containsExactly(
                Map.entry("windows-microsoft-windows-security-auth-v1", 2),
                Map.entry("windows-unknown-other-v1", 1),
                Map.entry("windows-sys-mon-other-v1", 1));
    }

    @Test
    void valuesAndVariablesReadBackAsGivenAndAreKeptByChanges() {
        final FieldPlan plan = plan("elasticsearch", "windows-{_log}-{_kind}-v1", variables());

        final Map<String, Object> json = plan.toJson();
        assertThat(FieldPlan.fromJson(json)).isEqualTo(plan);
        assertThat(ToolJson.dumps(FieldPlan.fromJson(IndexingFixtures.json(ToolJson.dumps(json))).toJson()))
                .isEqualTo(ToolJson.dumps(json));
        assertThat(json.get("index_variables")).isEqualTo(variables().stream().map(IndexVariable::toJson).toList());
        // A plan without variables is written as it always has been.
        assertThat(plan("elasticsearch", "windows-v1", List.of()).toJson()).doesNotContainKey("index_variables");

        // changes= for one field keeps the others' values and the variables.
        final MappingChanges.Applied applied = MappingChanges.applyPlanChanges(new LinkedHashMap<>(json),
                Map.of("fields", List.of(Map.of("name", "user.name", "type", "keyword", "source",
                        "EventSource/User/Id", "value", "upper-case(.)"))));
        final FieldPlan changed = FieldPlan.fromJson(applied.merged());
        assertThat(changed.indexVariables()).isEqualTo(plan.indexVariables());
        assertThat(field(changed, "user.name").expression()).isEqualTo("upper-case(.)");
        assertThat(field(changed, "event.code").expression()).isEqualTo(CODE);
        // And changes= of index_variables replaces them.
        final Map<String, Object> otherwise = new LinkedHashMap<>(variables().getFirst().toJson());
        otherwise.put("otherwise", "none");
        final FieldPlan replaced = FieldPlan.fromJson(MappingChanges.applyPlanChanges(new LinkedHashMap<>(json),
                Map.of("index_variables", List.of(otherwise, variables().get(1).toJson()))).merged());
        assertThat(replaced.indexVariables().getFirst().otherwise()).isEqualTo("none");
    }

    @Test
    void variablesAreCheckedAgainstTheIndexNameAndTheBackend() {
        assertThatThrownBy(() -> plan("elasticsearch", "windows-{_log}-v1", List.of()))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("{_log}");
        assertThatThrownBy(() -> plan("elasticsearch", "windows-{_log}-v1", variables()))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("_kind");
        assertThatThrownBy(() -> plan("lucene", "windows-{_log}-{_kind}", variables()))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("Lucene");
        assertThatThrownBy(() -> plan("elasticsearch", "windows-{_log}-{_log}-{_kind}",
                List.of(variables().getFirst(), variables().getFirst(), variables().get(1))))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("twice");
        // Every variable its otherwise: still a name Elasticsearch takes.
        assertThatThrownBy(() -> plan("elasticsearch", "{_log}-{_kind}", List.of(
                variable("_log", "EventDetail/TypeId", "-x"), variables().get(1))))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("starts with -");
    }

    @Test
    void aVariablesOwnMistakesAreRefused() {
        assertThatThrownBy(() -> plan("elasticsearch", "w-{log}", List.of(variable("log", "'a'", "x"))))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("name it _");
        assertThatThrownBy(() -> plan("elasticsearch", "w-{_log}", List.of(variable("_log", "'a'", "Upper"))))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("isn't lower case");
        assertThatThrownBy(() -> plan("elasticsearch", "w-{_log}", List.of(variable("_log", "'a'", "a b"))))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("holds a character");
        assertThatThrownBy(() -> plan("elasticsearch", "w-{_log}", List.of(variable("_log", "'a'", ""))))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("is empty");
        assertThatThrownBy(() -> plan("elasticsearch", "w-{_log}", List.of(new IndexVariable("_log", List.of(),
                null, "x"))))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("neither cases nor value");
        assertThatThrownBy(() -> plan("elasticsearch", "w-{_log}", List.of(variable("_log", "doc('x')", "x"))))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("_log");
        assertThatThrownBy(() -> plan("elasticsearch", "w-{_log}", List.of(variable("_log", "replace(., 'a",
                "x"))))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("_log");
        assertThatThrownBy(() -> plan("elasticsearch", "w-{_log}", List.of(variable("_log",
                "replace(EventDetail/TypeId, '.*', '')", "x"))))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("FORX0003");
    }

    @Test
    void anIndexNameIsCheckedAsElasticsearchChecksIt() {
        assertThat(IndexVariable.nameProblem("windows-security-v1")).isNull();
        assertThat(IndexVariable.nameProblem("Windows")).contains("lower case");
        assertThat(IndexVariable.nameProblem("win#dows")).contains("character");
        assertThat(IndexVariable.nameProblem("_windows")).contains("starts with _");
        assertThat(IndexVariable.nameProblem("+windows")).contains("starts with +");
        assertThat(IndexVariable.nameProblem("..")).contains("isn't one");
        assertThat(IndexVariable.nameProblem("a".repeat(255))).isNull();
        assertThat(IndexVariable.nameProblem("a".repeat(256))).contains("256 bytes");
        // Bytes, not characters.
        assertThat(IndexVariable.nameProblem("é".repeat(128))).contains("256 bytes");
    }

    @Test
    void aFieldsValueExpressionsOwnMistakesAreRefused() {
        assertThatThrownBy(() -> PlannedField.fromJson(Map.of("name", "event.code", "type", "long", "source",
                "EventDetail/TypeId", "value", "replace(., '\\d*', 'x')")))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("FORX0003");
        assertThatThrownBy(() -> PlannedField.fromJson(Map.of("name", "event.code", "type", "long", "source",
                "EventDetail/TypeId", "value", "unparsed-text('/etc/passwd')")))
                .isInstanceOf(MappingValidationException.class);
        assertThatThrownBy(() -> PlannedField.fromJson(Map.of("name", "event.code", "type", "long", "source",
                "EventDetail/TypeId", "value", "stroom:lookup('codes', .)")))
                .isInstanceOf(MappingValidationException.class).hasMessageContaining("stroom:lookup");
        assertThatThrownBy(() -> PlannedField.fromJson(Map.of("name", "event.code", "type", "long", "source",
                "EventDetail/TypeId", "value", "for-each(., function($x) { $x })")))
                .isInstanceOf(MappingValidationException.class);
    }

    @Test
    void aValueFailingOnAnEventIsUnknownInTheSampleValues() {
        final FieldPlan plan = FieldPlan.of("elasticsearch", "windows", "@timestamp", List.of(
                PlannedField.of("@timestamp", "date", "EventTime/TimeCreated"),
                PlannedField.builder().name("event.code").type("long").source("EventDetail/TypeId")
                        .expression("xs:integer(.)").build()));

        assertThat(PlannedValues.of(plan, records()).written("event.code").unknown()).contains("FORG0001");
    }

    // Four events: Windows Security logon and logoff, one without a TypeId or user, and a Sysmon one.
    private static List<String> records() {
        return List.of(
                event("4624@Microsoft-Windows/Security@1", "Logon", "ÉMILE",
                        List.of("ÉMILE", "bob", "émile"), "true", "0x17a8"),
                event("4634@Microsoft-Windows/Security@0", "LOGOFF", null, List.of("carol"), "false", "zz"),
                event("heartbeat", "Ping", null, List.of(), null, "1A"),
                event("7@Sys mon@2", "Process", "dave", List.of(), null, null));
    }

    private static String event(final String typeId,
                                final String action,
                                final String user,
                                final List<String> related,
                                final String outcome,
                                final String processId) {
        final StringBuilder xml = new StringBuilder("<Events xmlns=\"" + NS + "\"><Event>"
                                                    + "<EventTime><TimeCreated>2026-01-01T00:00:00.000Z</TimeCreated>"
                                                    + "</EventTime><EventSource><System><Name>WinSec</Name></System>"
                                                    + "<Device><HostName>ws01</HostName></Device>");
        if (user != null) {
            xml.append("<User><Id>").append(user).append("</Id></User>");
        }
        if (processId != null) {
            xml.append("<Process><Id>").append(processId).append("</Id></Process>");
        }
        xml.append("</EventSource><EventDetail><TypeId>").append(typeId).append("</TypeId><Authenticate><Action>")
                .append(action).append("</Action>");
        related.forEach(id -> xml.append("<User><Id>").append(id).append("</Id></User>"));
        if (outcome != null) {
            xml.append("<Outcome><Success>").append(outcome).append("</Success></Outcome>");
        }
        return xml.append("</Authenticate></EventDetail></Event></Events>").toString();
    }

    private static FieldPlan plan(final String backend, final String indexName, final List<IndexVariable> variables) {
        final List<Map<String, Object>> fields = new ArrayList<>();
        fields.add(field("@timestamp", "date", "EventTime/TimeCreated", null, false));
        fields.add(field("event.code", "long", "EventDetail/TypeId", CODE, false));
        fields.add(field("event.provider", "keyword", "EventDetail/TypeId", LOG, false));
        fields.add(field("event.version", "keyword", "EventDetail/TypeId", VERSION, false));
        fields.add(field("event.action", "keyword", "EventDetail/Authenticate/Action", KIND, false));
        fields.add(field("user.name", "keyword", "EventSource/User/Id", "lower-case(.)", false));
        fields.add(field("related.user", "keyword", "EventDetail/Authenticate/User/Id", "lower-case(.)", true));
        fields.add(field("host.label", "keyword", "EventSource/Device/HostName",
                "concat(., '/', ancestor::Event/EventSource/System/Name)", false));
        fields.add(field("user.ids", "keyword", "EventDetail", "distinct-values(.//User/Id)", true));
        fields.add(field("event.outcome", "keyword", "EventDetail/Authenticate/Outcome/Success", PlannedField.OUTCOME,
                false));
        fields.add(field("process.pid", "long", "EventSource/Process/Id", PlannedField.HEX_TO_LONG, false));
        final Map<String, Object> constant = new LinkedHashMap<>();
        constant.put("name", "organisation");
        constant.put("type", "constant");
        constant.put("value", "Acme");
        fields.add(constant);
        final Map<String, Object> json = new LinkedHashMap<>();
        json.put("backend", backend);
        json.put("index_name", indexName);
        json.put("time_field", "@timestamp");
        json.put("fields", fields);
        json.put("index_variables", variables.stream().map(IndexVariable::toJson).toList());
        return FieldPlan.fromJson(json);
    }

    private static Map<String, Object> field(final String name,
                                             final String type,
                                             final String source,
                                             final String value,
                                             final boolean multiple) {
        final Map<String, Object> json = new LinkedHashMap<>();
        json.put("name", name);
        json.put("type", type);
        json.put("source", source);
        if (value != null) {
            json.put("value", value);
        }
        json.put("multiple", multiple);
        return json;
    }

    // _log from the TypeId's middle part (regex-derived), _kind by cases.
    private static List<IndexVariable> variables() {
        return List.of(
                variable("_log", LOG.replace("matches(., ", "matches(EventDetail/TypeId, ")
                        .replace("replace(., ", "replace(EventDetail/TypeId, "), "unknown"),
                new IndexVariable("_kind", List.of(
                        new IndexVariable.Case("matches(EventDetail/Authenticate/Action, 'log(on|off)', 'i')",
                                "'auth'"),
                        new IndexVariable.Case("EventDetail/TypeId = 'heartbeat'", "()")),
                        null, "other"));
    }

    private static IndexVariable variable(final String name, final String value, final String otherwise) {
        return new IndexVariable(name, List.of(), value, otherwise);
    }

    private static PlannedField field(final FieldPlan plan, final String name) {
        return plan.fields().stream().filter(field -> field.name().equals(name)).findFirst().orElseThrow();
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
            return list.stream().map(TestPlanExpressions::text).toList();
        }
        return List.of(text(value));
    }

    private static String text(final Object value) {
        return value instanceof final Double number && number == Math.rint(number)
                ? Long.toString(number.longValue())
                : String.valueOf(value);
    }
}
