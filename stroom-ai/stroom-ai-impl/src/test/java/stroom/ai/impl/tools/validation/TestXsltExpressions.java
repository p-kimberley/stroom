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

package stroom.ai.impl.tools.validation;

import stroom.ai.impl.tools.validation.XsltExpressions.Compiled;
import stroom.ai.impl.tools.validation.XsltExpressions.Definition;

import net.sf.saxon.s9api.XdmAtomicValue;
import net.sf.saxon.s9api.XdmNode;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/// The evaluator of an index plan's expressions, shared by the draft's checks and sample values.
class TestXsltExpressions {

    private static final Definition HEX = new Definition("hex", "value", "stroom:hex-to-dec(string($value))");

    @Test
    void hexToDecGivesALongsDecimalNumberAsStroomDoesAndNothingOtherwise() throws Exception {
        final Compiled compiled = XsltExpressions.compile(null, List.of(HEX));
        assertThat(compiled.ok()).as(String.valueOf(compiled.errors())).isTrue();

        assertThat(hex(compiled, "17a8")).containsExactly("6056");
        assertThat(hex(compiled, "17A8")).containsExactly("6056");
        assertThat(hex(compiled, "7fffffffffffffff")).containsExactly("9223372036854775807");
        assertThat(hex(compiled, "-8000000000000000")).containsExactly("-9223372036854775808");
        assertThat(hex(compiled, "+1a")).containsExactly("26");
        // Past a long, or no hexadecimal number at all: nothing, as Stroom's function gives.
        assertThat(hex(compiled, "ffffffffffffffff")).isEmpty();
        assertThat(hex(compiled, "0x17a8")).isEmpty();
        assertThat(hex(compiled, "0x")).isEmpty();
        assertThat(hex(compiled, "")).isEmpty();
    }

    @Test
    void functionsReadingOutsideTheEventAndStroomsOtherFunctionsAreRefused() {
        assertThat(XsltExpressions.refused("doc('file:///etc/passwd')")).isNotNull();
        assertThat(XsltExpressions.refused("document('x.xml')")).isNotNull();
        assertThat(XsltExpressions.refused("unparsed-text('/etc/hosts')")).isNotNull();
        assertThat(XsltExpressions.refused("environment-variable('HOME')")).isNotNull();
        assertThat(XsltExpressions.refused("stroom:lookup('users', .)")).contains("stroom:lookup()")
                .contains("stroom:hex-to-dec()");
        assertThat(XsltExpressions.refused("stroom:hex-to-dec(.)")).isNull();
        assertThat(XsltExpressions.refused("replace(., '^(\\d+)@.*$', '$1')")).isNull();
        assertThat(XsltExpressions.refused(null)).isNull();
    }

    @Test
    void anExpressionsOwnProblemsAreFoundBeforeAnyEventIsRead() {
        assertThat(problem("lower-case(.)")).isNull();
        assertThat(problem("if (matches(., '^\\d+@')) then replace(., '^(\\d+)@.*$', '$1') else ()")).isNull();
        assertThat(problem("distinct-values(.//User/Id)")).isNull();
        assertThat(problem("xs:integer(.) + 1")).isNull();
        // Not XPath.
        assertThat(problem("replace(., 'a'")).isNotNull();
        // An inline function needs a Saxon edition Stroom hasn't got.
        assertThat(problem("function($x) { $x }(.)")).isNotNull();
        // A pattern matching a zero-length string fails replace() on every value.
        assertThat(problem("replace(., 'a*', 'b')")).contains("FORX0003");
        assertThat(problem("tokenize(., 'x?')")).contains("FORX0003");
        // Refused functions are refused before compiling.
        assertThat(problem("doc('x.xml')")).isNotNull();
        // A failure that depends on the value is no problem of the expression's own.
        assertThat(problem("xs:integer(.)")).isNull();
    }

    @Test
    void aFailureOnAValueSaysItsCode() {
        final Compiled compiled = XsltExpressions.compile(null, List.of(new Definition("number", "value",
                "xs:integer($value)")));

        assertThatThrownBy(() -> compiled.evaluate("number", new XdmAtomicValue("abc")))
                .isInstanceOf(XsltExpressions.Failure.class)
                .satisfies(e -> assertThat(((XsltExpressions.Failure) e).code()).isEqualTo("FORG0001"));
    }

    @Test
    void aFunctionReadsTheEventsElementsInTheirNamespace() throws Exception {
        final XdmNode event = XsltExpressions.parse("<Events xmlns=\"event-logging:3\"><Event><EventDetail>"
                                                + "<TypeId>4624@Microsoft-Windows/Security@1</TypeId></EventDetail>"
                                                + "</Event></Events>");
        final Compiled compiled = XsltExpressions.compile("event-logging:3", List.of(new Definition("log", "event",
                "$event ! replace(Events/Event/EventDetail/TypeId, '^[^@]*@([^@]+)@.*$', '$1')")));

        assertThat(compiled.evaluate("log", event)).containsExactly("Microsoft-Windows/Security");
    }

    @Test
    void functionsThatDoNotCompileSayWhy() {
        final Compiled compiled = XsltExpressions.compile(null, List.of(new Definition("bad", "value",
                "$value ! (concat(.")));

        assertThat(compiled.ok()).isFalse();
        assertThat(compiled.errors()).isNotEmpty();
        assertThatThrownBy(() -> compiled.evaluate("bad", new XdmAtomicValue("x")))
                .isInstanceOf(XsltExpressions.Failure.class);
    }

    @Test
    void theFunctionElementEscapesItsBody() {
        assertThat(XsltExpressions.function(new Definition("f", "value", "$value ! (if (. < 'b') then '&' else "
                + "\"q\")"), "  "))
                .isEqualTo("  <xsl:function name=\"plan:f\" as=\"item()*\" visibility=\"public\">"
                           + "<xsl:param name=\"value\" as=\"item()\" />"
                           + "<xsl:sequence select=\"$value ! (if (. &lt; 'b') then '&amp;' else &quot;q&quot;)\" />"
                           + "</xsl:function>");
    }

    private static List<String> hex(final Compiled compiled, final String value) throws XsltExpressions.Failure {
        return compiled.evaluate(HEX.name(), new XdmAtomicValue(value));
    }

    private static String problem(final String expression) {
        return XsltExpressions.problem("value", "$value ! (" + expression + ")", expression);
    }
}
