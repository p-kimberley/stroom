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
import stroom.ai.impl.tools.validation.XsltExpressions.Declared;
import stroom.ai.impl.tools.validation.XsltExpressions.Definition;

import net.sf.saxon.s9api.XdmAtomicValue;
import net.sf.saxon.s9api.XdmNode;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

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

    @Test
    void aPlansOwnFunctionIsWrittenWithItsParametersAndType() {
        assertThat(XsltExpressions.function(new Declared("part", List.of("t", "n"), "xs:string?",
                "tokenize($t, '@')[$n] ! (if (. < 'b') then . else ())"), "  "))
                .isEqualTo("  <xsl:function name=\"plan:part\" as=\"xs:string?\" visibility=\"public\">"
                           + "<xsl:param name=\"t\" as=\"item()*\" /><xsl:param name=\"n\" as=\"item()*\" />"
                           + "<xsl:sequence select=\"tokenize($t, '@')[$n] ! (if (. &lt; 'b') then . else ())\" />"
                           + "</xsl:function>");
        assertThat(XsltExpressions.function(new Declared("one", null, null, "1"), ""))
                .contains("as=\"item()*\"").doesNotContain("xsl:param");
    }

    @Test
    void theCallsOfAPlansFunctionsAreFoundOutsideStringLiterals() {
        assertThat(XsltExpressions.calls("plan:part(., 1) || plan:log( . ) || plan:part(., 2)"))
                .containsExactly("part", "log");
        assertThat(XsltExpressions.calls("concat('plan:part(', \"plan:log(\")")).isEmpty();
        assertThat(XsltExpressions.calls("myplan:part(.)")).isEmpty();
        assertThat(XsltExpressions.calls("plan:value-event.code(.)")).containsExactly("value-event.code");
        assertThat(XsltExpressions.calls(null)).isEmpty();
    }

    @Test
    void generatedAndOwnFunctionsCompileTogetherAndCallEachOther() throws Exception {
        final Compiled compiled = XsltExpressions.compile(null, List.of(new Definition("value", "value",
                "plan:part($value, 2)")), List.of(new Declared("part", List.of("t", "n"), "xs:string?",
                "tokenize(string($t), '@')[$n]")));

        assertThat(compiled.ok()).as(String.valueOf(compiled.errors())).isTrue();
        assertThat(compiled.evaluate("value", new XdmAtomicValue("4624@Security@1"))).containsExactly("Security");
        assertThat(compiled.evaluate("value", new XdmAtomicValue("heartbeat"))).isEmpty();
        // An own function's result type is checked as it runs.
        final Compiled typed = XsltExpressions.compile(null, List.of(new Definition("value", "value",
                "plan:two($value)")), List.of(new Declared("two", List.of("v"), "xs:string", "($v, $v)")));
        assertThatThrownBy(() -> typed.evaluate("value", new XdmAtomicValue("x")))
                .isInstanceOf(XsltExpressions.Failure.class);
    }

    @Test
    void eachOwnFunctionsProblemsAreSaidByItsName() {
        final Map<String, String> problems = XsltExpressions.functionProblems(List.of(
                new Declared("good", List.of("a"), null, "upper-case($a)"),
                new Declared("bad", List.of("a"), null, "concat($a, "),
                new Declared("undeclared", List.of("a"), null, "string($b)")));

        assertThat(problems).containsOnlyKeys("bad", "undeclared");
        assertThat(problems.get("undeclared")).contains("XPST0008").contains("Variable b");
        assertThat(XsltExpressions.functionProblems(List.of(new Declared("leak", List.of(), null,
                "doc('x.xml')")))).containsOnlyKeys("leak");
        assertThat(XsltExpressions.functionProblems(List.of())).isEmpty();
    }

    @Test
    void anExpressionCallingAPlansFunctionIsCompiledBesideThem() {
        final List<Declared> declared = List.of(new Declared("part", List.of("t", "n"), null,
                "tokenize(string($t), '@')[$n]"));

        // On its own, only refusal is checked: the function isn't there to compile against.
        assertThat(problem("plan:part(., 1)")).isNull();
        assertThat(problem("plan:part(doc('x'), 1)")).isNotNull();
        assertThat(XsltExpressions.problem("value", "$value ! (plan:part(., 1))", "plan:part(., 1)", declared))
                .isNull();
        assertThat(XsltExpressions.problem("value", "$value ! (plan:part(.))", "plan:part(.)", declared))
                .contains("XPST0017");
        assertThat(XsltExpressions.problem("value", "$value ! (plan:nope(.))", "plan:nope(.)", declared))
                .contains("XPST0017");
    }

    private static List<String> hex(final Compiled compiled, final String value) throws XsltExpressions.Failure {
        return compiled.evaluate(HEX.name(), new XdmAtomicValue(value));
    }

    private static String problem(final String expression) {
        return XsltExpressions.problem("value", "$value ! (" + expression + ")", expression);
    }
}
