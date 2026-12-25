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

import stroom.ai.impl.tools.indexing.TemplateMappings;
import stroom.ai.impl.tools.sample.ToolJson;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/// How an index template committed by hand maps the agreed template's fields.
class TestTemplateFit {

    private static final TemplateMappings.Mapping AGREED = mapping("""
            {"dynamic": false, "properties": {"@timestamp": {"type": "date", "format": "strict_date_optional_time"},
             "user": {"properties": {"name": {"type": "keyword"}, "id": {"type": "keyword"}}},
             "event": {"properties": {"code": {"type": "keyword"}, "duration": {"type": "long"}}},
             "message": {"type": "text"}, "details": {"type": "object", "dynamic": true}}}""");

    @Test
    void theSameTypesFitAndTypesOfTheSameFamilyAreNoted() {
        final TemplateFit.Fit fit = TemplateFit.compare(AGREED, mapping("""
                {"properties": {"@timestamp": {"type": "date_nanos"},
                 "user": {"properties": {"name": {"type": "wildcard"}, "id": {"type": "constant_keyword"}}},
                 "event": {"properties": {"code": {"type": "keyword"}, "duration": {"type": "integer"}}},
                 "message": {"type": "match_only_text"}, "details": {"type": "object"}}}"""), List.of());

        assertThat(fit.fits()).isTrue();
        assertThat(fit.noted()).containsExactly(
                "@timestamp: mapped date_nanos where the plan maps date (both date types: searched the same way)",
                "user.name: mapped wildcard where the plan maps keyword (both keyword types: searched the same way)",
                "user.id: mapped constant_keyword where the plan maps keyword (both keyword types: searched the same "
                + "way)",
                "event.duration: mapped integer where the plan maps long (both whole number types: searched the same "
                + "way)",
                "message: mapped match_only_text where the plan maps text (both text types: searched the same way)");
        assertThat(fit.dynamic()).isEmpty();
    }

    @Test
    void aTypeOfAnotherFamilyIsRefused() {
        final TemplateFit.Fit fit = TemplateFit.compare(AGREED, mapping("""
                {"properties": {"@timestamp": {"type": "date"}, "user": {"properties": {"name": {"type": "text"},
                 "id": {"type": "long"}}}, "event": {"properties": {"code": {"type": "keyword"},
                 "duration": {"type": "keyword"}}}, "message": {"type": "keyword"}, "details": {"type": "flattened"}}}\
                """), List.of());

        assertThat(fit.fits()).isFalse();
        assertThat(fit.refused()).containsExactly(
                "user.name: their template maps it as text, the plan as keyword",
                "user.id: their template maps it as long, the plan as keyword",
                "event.duration: their template maps it as keyword, the plan as long",
                "message: their template maps it as keyword, the plan as text",
                "details: their template maps it as flattened, the plan as object");
        // The same date type in another format is noted, not refused.
        assertThat(fit.noted()).containsExactly("@timestamp: the plan's date format is strict_date_optional_time, "
                                                + "theirs Elasticsearch's default");
    }

    @Test
    void aFieldBelowOneTheirTemplateMapsAsAValueIsRefused() {
        final TemplateFit.Fit fit = TemplateFit.compare(AGREED, mapping("""
                {"properties": {"@timestamp": {"type": "date", "format": "strict_date_optional_time"},
                 "user": {"type": "keyword"}, "event": {"properties": {"code": {"type": "keyword"},
                 "duration": {"type": "long"}}}, "message": {"type": "text"}, "details": {"type": "object"}}}"""),
                List.of());

        assertThat(fit.refused()).containsExactly(
                "user.name: their template maps 'user' as keyword, a value, so no field can be below it (the plan "
                + "maps keyword)",
                "user.id: their template maps 'user' as keyword, a value, so no field can be below it (the plan maps "
                + "keyword)");
    }

    @Test
    void fieldsTheirTemplateLeavesOutAreDynamicUnderDynamicMappingAndRefusedWithout() {
        final String without = """
                {%s"properties": {"@timestamp": {"type": "date", "format": "strict_date_optional_time"},
                 "event": {"properties": {"code": {"type": "keyword"}}},
                 "user": {"dynamic": "strict", "properties": {"name": {"type": "keyword"}}}}}""";

        final TemplateFit.Fit dynamic = TemplateFit.compare(AGREED, mapping(without.formatted("")), List.of());
        final TemplateFit.Fit off = TemplateFit.compare(AGREED, mapping(without.formatted("\"dynamic\": false, ")),
                List.of());
        final TemplateFit.Fit runtime = TemplateFit.compare(AGREED, mapping(without.formatted(
                "\"dynamic\": \"runtime\", ")), List.of());

        // Elasticsearch maps them as documents bring them: checked once the sample is indexed.
        assertThat(dynamic.dynamic()).containsExactly("event.duration", "message", "details");
        // Below an object of its own setting, that setting holds.
        assertThat(dynamic.refused()).containsExactly("user.id: their template doesn't map it, and dynamic is strict "
                                                      + "where it falls, so every document holding it is refused (the "
                                                      + "plan maps keyword)");
        assertThat(off.dynamic()).isEmpty();
        assertThat(off.refused()).hasSize(4).contains("event.duration: their template doesn't map it, and dynamic is "
                                                      + "false where it falls, so it is kept in _source only, never "
                                                      + "searchable (the plan maps long)");
        assertThat(runtime.refused()).hasSize(4).anyMatch(line -> line.contains("dynamic is runtime"));
    }

    @Test
    void withAComponentTemplateNotReadFieldsLeftOutAreNotCheckedRatherThanRefused() {
        final TemplateFit.Fit fit = TemplateFit.compare(AGREED, mapping("""
                {"dynamic": "strict", "properties": {"@timestamp": {"type": "date",
                 "format": "strict_date_optional_time"}, "message": {"type": "keyword"}}}"""),
                List.of("acme-fields (FORBIDDEN)"));

        assertThat(fit.unchecked()).containsExactly("user.name", "user.id", "event.code", "event.duration", "details");
        assertThat(fit.unread()).containsExactly("acme-fields (FORBIDDEN)");
        // A field the templates read map otherwise is still refused.
        assertThat(fit.refused()).containsExactly("message: their template maps it as keyword, the plan as text");
    }

    @Test
    void aFieldKeptButNotIndexedIsRefused() {
        final TemplateFit.Fit fit = TemplateFit.compare(AGREED, mapping("""
                {"properties": {"@timestamp": {"type": "date", "format": "strict_date_optional_time"},
                 "user": {"properties": {"name": {"type": "keyword", "index": "false"}, "id": {"type": "keyword"}}},
                 "event": {"properties": {"code": {"type": "keyword"}, "duration": {"type": "long"}}},
                 "message": {"type": "text"}, "details": {"type": "object", "enabled": false}}}"""), List.of());

        assertThat(fit.refused()).containsExactly(
                "user.name: their template maps it with index: false, so it is kept but never searchable (the plan "
                + "indexes it)",
                "details: their template maps 'details' with enabled: false, so nothing below it is indexed, only "
                + "kept in _source (the plan maps object)");
    }

    @Test
    void kinIsTheSameTypeOneOfItsFamilyOrAnother() {
        assertThat(TemplateFit.kin("keyword", "keyword")).isEqualTo(TemplateFit.Kin.SAME);
        assertThat(TemplateFit.kin("short", "long")).isEqualTo(TemplateFit.Kin.FAMILY);
        assertThat(TemplateFit.kin("ip", "keyword")).isEqualTo(TemplateFit.Kin.OTHER);
        assertThat(TemplateFit.kin("double", "long")).isEqualTo(TemplateFit.Kin.OTHER);
    }

    @SuppressWarnings("unchecked")
    private static TemplateMappings.Mapping mapping(final String json) {
        return TemplateMappings.readMapping((Map<String, Object>) ToolJson.loads(json));
    }
}
