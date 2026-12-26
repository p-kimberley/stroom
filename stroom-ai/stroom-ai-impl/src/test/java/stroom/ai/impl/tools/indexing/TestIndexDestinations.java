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

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class TestIndexDestinations {

    @Test
    void testNameWithoutVariablesIsItself() {
        final IndexDestinations.Known known = IndexDestinations.of("windows-events-v1", List.of());

        assertThat(known.names()).containsExactly("windows-events-v1");
        assertThat(known.complete()).isTrue();
        assertThat(known.variable()).isFalse();
        assertThat(known.pattern()).isEqualTo("windows-events-v1");
    }

    @Test
    void testConstantCasesAndOtherwiseAreEveryName() {
        final IndexVariable suffix = new IndexVariable("_suffix", List.of(
                new IndexVariable.Case("EventDetail/TypeId = '4104'", "'-RS'"),
                new IndexVariable.Case("contains(EventDetail/TypeId, 'Sysmon')", "\"-sys mon\"")), null, "-std");

        final IndexDestinations.Known known = IndexDestinations.of("w{_suffix}-v1", List.of(suffix));

        // Written as the indexing XSLT writes them: lower-cased, a space made '-'.
        assertThat(known.names()).containsExactly("w-rs-v1", "w-sys-mon-v1", "w-std-v1");
        assertThat(known.complete()).isTrue();
        assertThat(known.variable()).isTrue();
        assertThat(known.pattern()).isEqualTo("w*-v1");
    }

    @Test
    void testOtherwiseLeftOutWhereNoEventComesToIt() {
        final IndexVariable suffix = new IndexVariable("_suffix", List.of(
                new IndexVariable.Case("EventDetail/TypeId = '4104'", "'rs'")), "'std'", "other");

        assertThat(IndexDestinations.of("w-{_suffix}", List.of(suffix)).names()).containsExactly("w-rs", "w-std");
    }

    @Test
    void testEmptyLiteralGoesToOtherwise() {
        final IndexVariable suffix = new IndexVariable("_suffix", List.of(), "''", "std");

        assertThat(IndexDestinations.of("w-{_suffix}", List.of(suffix)).names()).containsExactly("w-std");
    }

    @Test
    void testValueReadFromTheEventIsIncomplete() {
        final IndexVariable environment = new IndexVariable("_env", List.of(
                new IndexVariable.Case("EventDetail/TypeId = '1'", "'it''s'")), "EventSource/System/Environment",
                "unknown");

        final IndexDestinations.Known known = IndexDestinations.of("w-{_env}", List.of(environment));

        assertThat(known.names()).containsExactly("w-it's", "w-unknown");
        assertThat(known.complete()).isFalse();
        assertThat(known.said()).isEqualTo("'w-it's', 'w-unknown', any other index 'w-*' covers (a variable's value "
                                           + "is read from the event)");
    }

    @Test
    void testSeveralVariablesCombine() {
        final IndexVariable suffix = new IndexVariable("_suffix", List.of(
                new IndexVariable.Case("true()", "'rs'")), null, "std");
        final IndexVariable year = new IndexVariable("_year", List.of(), "'2026'", "none");

        assertThat(IndexDestinations.of("w-{_suffix}-{_year}", List.of(suffix, year)).names())
                .containsExactly("w-rs-2026", "w-std-2026");
    }

    @Test
    void testUndefinedVariableIsIncomplete() {
        final IndexDestinations.Known known = IndexDestinations.of("w-{_suffix}", List.of());

        assertThat(known.names()).isEmpty();
        assertThat(known.complete()).isFalse();
    }

    @Test
    void testPastTheMostIsIncomplete() {
        final List<IndexVariable.Case> cases = new ArrayList<>();
        for (int n = 0; n < IndexDestinations.MOST + 5; n++) {
            cases.add(new IndexVariable.Case("true()", "'v" + n + "'"));
        }
        final IndexVariable many = new IndexVariable("_v", cases, null, "none");

        final IndexDestinations.Known known = IndexDestinations.of("w-{_v}", List.of(many));

        assertThat(known.names()).hasSize(IndexDestinations.MOST);
        assertThat(known.complete()).isFalse();
    }

    @Test
    void testLiteral() {
        assertThat(IndexDestinations.literal(" 'A/B' ")).contains("a-b");
        assertThat(IndexDestinations.literal("concat('a', 'b')")).isEmpty();
        assertThat(IndexDestinations.literal("'a' || 'b'")).isEmpty();
        assertThat(IndexDestinations.literal(null)).isEmpty();
    }
}
