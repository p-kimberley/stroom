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

import net.sf.saxon.s9api.ExtensionFunction;
import net.sf.saxon.s9api.ItemType;
import net.sf.saxon.s9api.OccurrenceIndicator;
import net.sf.saxon.s9api.Processor;
import net.sf.saxon.s9api.QName;
import net.sf.saxon.s9api.SaxonApiException;
import net.sf.saxon.s9api.SequenceType;
import net.sf.saxon.s9api.XPathCompiler;
import net.sf.saxon.s9api.XdmAtomicValue;
import net.sf.saxon.s9api.XdmEmptySequence;
import net.sf.saxon.s9api.XdmItem;
import net.sf.saxon.s9api.XdmNode;
import net.sf.saxon.s9api.XdmValue;
import net.sf.saxon.s9api.Xslt30Transformer;
import net.sf.saxon.s9api.XsltCompiler;
import net.sf.saxon.s9api.XsltExecutable;
import net.sf.saxon.trans.XPathException;
import org.xml.sax.InputSource;

import java.io.StringReader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.xml.transform.ErrorListener;
import javax.xml.transform.TransformerException;
import javax.xml.transform.sax.SAXSource;

/// XPath expressions of an index plan (a field's value, an index name variable's) evaluated as the plan's indexing
/// XSLT evaluates them: each is the body of a function of its own ([Definition]), written into the indexing XSLT as
/// it is compiled here ([#function(Definition, String)]), so what the tools count from the sample and what Stroom
/// writes come from the same text.
///
/// The functions are compiled into one stylesheet with Saxon-HE, on a processor locked down as [LockedSaxon]'s is,
/// with Stroom's `stroom:hex-to-dec` added (Stroom's own semantics: a hexadecimal text as its 64-bit decimal number,
/// none where it isn't one), and each is called with [Xslt30Transformer#callFunction]. Saxon-HE has no inline or
/// higher-order functions. An expression calling a function that reads the environment or a resource
/// ([XsltSafety#refused(String, Map)]), or one of Stroom's functions other than those evaluated here, is refused
/// ([#refused(String)]).
///
/// A plan may define functions of its own ([Declared]), which its expressions call as `plan:<name>(...)`: they are
/// compiled into the same stylesheet, before the generated ones, and written into the indexing XSLT the same way.
public final class XsltExpressions {

    /// The prefix the functions are named with, in the indexing XSLT too.
    public static final String PREFIX = "plan";
    /// The namespace of the functions.
    public static final String NAMESPACE = "urn:stroom:index-plan";
    /// The XML Schema namespace, bound to `xs` for expressions casting (`xs:integer(...)`).
    public static final String XS = "http://www.w3.org/2001/XMLSchema";
    /// Stroom's functions an expression may call: evaluated here as Stroom evaluates them.
    public static final List<String> STROOM_FUNCTIONS = List.of("hex-to-dec");
    /// What an expression may not be, as the tools' descriptions say it.
    public static final String NO_HIGHER_ORDER = "no inline or higher-order functions";

    private static final Pattern STROOM_CALL = Pattern.compile("(?<![\\w.-])stroom:([\\w.-]+)\\s*\\(",
            Pattern.UNICODE_CHARACTER_CLASS);
    private static final Pattern PLAN_CALL = Pattern.compile("(?<![\\w.:-])" + PREFIX + ":([\\w.-]+)\\s*\\(",
            Pattern.UNICODE_CHARACTER_CLASS);
    // An XPath string literal (a doubled quote inside one reads as two literals side by side, which is as good).
    private static final Pattern LITERAL = Pattern.compile("'[^']*'|\"[^\"]*\"");
    // The line the first function of a compiled stylesheet is on: the stylesheet element is the first.
    private static final int FIRST_FUNCTION_LINE = 2;
    private static final Map<String, String> PREFIXES = Map.of("stroom", XsltSafety.STROOM, "xs", XS,
            PREFIX, NAMESPACE);
    // The error code of a regular expression that matches a zero-length string, which replace() and tokenize()
    // refuse when they run.
    private static final String EMPTY_MATCH = "FORX0003";
    // How many expressions' static checks are remembered.
    private static final int REMEMBERED = 500;
    private static final Processor PROCESSOR = withStroomFunctions(LockedSaxon.newLocked());
    private static final Map<String, String> CHECKED = Collections.synchronizedMap(new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(final Map.Entry<String, String> eldest) {
            return size() > REMEMBERED;
        }
    });
    private static final Map<String, Map<String, String>> FUNCTIONS_CHECKED = Collections.synchronizedMap(
            new LinkedHashMap<>() {
                @Override
                protected boolean removeEldestEntry(final Map.Entry<String, Map<String, String>> eldest) {
                    return size() > REMEMBERED;
                }
            });

    private XsltExpressions() {
        // Static only.
    }

    /// A function's xsl:function element, as the indexing XSLT holds it and [#compile] compiles it.
    ///
    /// @param definition The function.
    /// @param indent     The element's indent.
    /// @return Its text (one element, its parameter and its body).
    public static String function(final Definition definition, final String indent) {
        return indent + "<xsl:function name=\"" + PREFIX + ":" + definition.name()
               + "\" as=\"item()*\" visibility=\"public\">"
               + "<xsl:param name=\"" + definition.param() + "\" as=\"item()\" />"
               + "<xsl:sequence select=\"" + escaped(definition.select()) + "\" />"
               + "</xsl:function>";
    }

    /// A plan's own function's xsl:function element, as the indexing XSLT holds it and [#compile] compiles it: each
    /// parameter any sequence (`item()*`), the result its `as` (any sequence by default).
    ///
    /// @param declared The function.
    /// @param indent   The element's indent.
    /// @return Its text (one element, on one line: its parameters and its body).
    public static String function(final Declared declared, final String indent) {
        final StringBuilder out = new StringBuilder(indent).append("<xsl:function name=\"").append(PREFIX).append(':')
                .append(declared.name()).append("\" as=\"").append(escaped(declared.asOrAny()))
                .append("\" visibility=\"public\">");
        declared.params().forEach(param -> out.append("<xsl:param name=\"").append(escaped(param))
                .append("\" as=\"item()*\" />"));
        return out.append("<xsl:sequence select=\"").append(escaped(declared.select())).append("\" />")
                .append("</xsl:function>").toString();
    }

    /// @param expression An XPath expression, e.g. a field's value expression.
    /// @return The local names of the plan's functions it calls (`plan:<name>(`), outside its string literals, in
    /// the order first called; none for null.
    public static Set<String> calls(final String expression) {
        final Set<String> out = new LinkedHashSet<>();
        if (expression != null) {
            final Matcher matcher = PLAN_CALL.matcher(LITERAL.matcher(expression).replaceAll("''"));
            while (matcher.find()) {
                out.add(matcher.group(1));
            }
        }
        return out;
    }

    /// The namespace declarations the functions' stylesheet needs beyond XSLT's own: the functions' prefix and
    /// `xs`; `stroom` is declared by the indexing XSLT already.
    ///
    /// @return The declarations, each with a leading space.
    public static String declarations() {
        return " xmlns:" + PREFIX + "=\"" + NAMESPACE + "\" xmlns:xs=\"" + XS + "\"";
    }

    /// @param expression An expression an index plan gives.
    /// @return Why the tools won't evaluate or write it, or null if they will: a function reading the environment
    /// or a resource, or one of Stroom's functions other than [#STROOM_FUNCTIONS].
    public static String refused(final String expression) {
        if (expression == null) {
            return null;
        }
        final String outside = XsltSafety.refused(expression, PREFIXES);
        if (outside != null) {
            return outside;
        }
        final Matcher matcher = STROOM_CALL.matcher(expression);
        while (matcher.find()) {
            if (!STROOM_FUNCTIONS.contains(matcher.group(1))) {
                return "it calls stroom:" + matcher.group(1) + "(): an index plan's expressions may call only "
                       + String.join(", ", STROOM_FUNCTIONS.stream().map(name -> "stroom:" + name + "()").toList())
                       + " of Stroom's functions, which the tools evaluate as Stroom does";
            }
        }
        return null;
    }

    /// An expression's own problems, found before any event is read: it is refused ([#refused(String)]), doesn't
    /// compile (as the body of a function of one parameter, `param`, holding the value it reads), or holds a
    /// regular expression that matches a zero-length string (refused by replace() and tokenize() whenever they
    /// run, so for every event). Remembered for the next ask.
    ///
    /// An expression calling a plan's own function ([#calls(String)]) is only checked for refusal here: it compiles
    /// only beside the plan's functions, which [#problem(String, String, String, List)] is given.
    ///
    /// @param param      The parameter the expression reads, e.g. `value`.
    /// @param select     The function's body, reading the parameter.
    /// @param expression The expression as the plan gives it, for the refusal check.
    /// @return What is wrong, or null for nothing.
    public static String problem(final String param, final String select, final String expression) {
        if (!calls(expression).isEmpty()) {
            return refused(expression);
        }
        return problem(param, select, expression, List.of());
    }

    /// As [#problem(String, String, String)], the expression compiled beside the plan's own functions it may call
    /// (which compile on their own: [#functionProblems(List)]).
    ///
    /// @param param      The parameter the expression reads, e.g. `value`.
    /// @param select     The function's body, reading the parameter.
    /// @param expression The expression as the plan gives it, for the refusal check.
    /// @param declared   The plan's own functions.
    /// @return What is wrong, or null for nothing.
    public static String problem(final String param,
                                 final String select,
                                 final String expression,
                                 final List<Declared> declared) {
        final String refused = refused(expression);
        if (refused != null) {
            return refused;
        }
        final StringBuilder key = new StringBuilder(param + "\n" + select);
        declared.forEach(own -> key.append('\n').append(function(own, "")));
        final String known = CHECKED.get(key.toString());
        if (known != null) {
            return known.isEmpty()
                    ? null
                    : known;
        }
        final Definition probe = new Definition("probe", param, select);
        final Compiled compiled = compile(null, List.of(probe), declared);
        String found = compiled.ok()
                ? null
                : String.join("; ", compiled.errors());
        if (found == null) {
            try {
                // An element of no meaning the expression reads: a regular expression that matches a zero-length
                // string fails at once, whatever the value; any other failure here depends on the value.
                compiled.evaluate(probe.name(), parse("<probe>probe</probe>"));
            } catch (final Failure e) {
                if (EMPTY_MATCH.equals(e.code())) {
                    found = e.getMessage();
                }
            } catch (final SaxonApiException e) {
                // The probe element is well-formed.
                throw new IllegalStateException(e.getMessage(), e);
            }
        }
        CHECKED.put(key.toString(), Objects.requireNonNullElse(found, ""));
        return found;
    }

    /// A plan's own functions' problems, found before any event is read: each refused ([#refused(String)]) or not
    /// compiling (beside the others, which it may call), said by the function's name.
    ///
    /// @param declared The plan's own functions, each named once.
    /// @return Each function's problems by its name (in the order given, a function without any left out); errors
    /// that can't be put to one function are under "". Remembered for the next ask.
    public static Map<String, String> functionProblems(final List<Declared> declared) {
        final StringBuilder key = new StringBuilder();
        declared.forEach(own -> key.append(function(own, "")).append('\n'));
        return FUNCTIONS_CHECKED.computeIfAbsent(key.toString(),
                k -> Collections.unmodifiableMap(uncachedProblems(declared)));
    }

    private static Map<String, String> uncachedProblems(final List<Declared> declared) {
        final Map<String, String> out = new LinkedHashMap<>();
        for (final Declared own : declared) {
            final String refused = refused(own.select());
            if (refused != null) {
                out.put(own.name(), refused);
            }
        }
        if (!out.isEmpty() || declared.isEmpty()) {
            return out;
        }
        final Compiled compiled = compile(null, List.of(), declared);
        compiled.errorsByFunction().forEach((name, errors) -> out.put(name, String.join("; ", errors)));
        return out;
    }

    /// An Events record parsed for the functions to read: the functions compare element names by the processor's
    /// own names, so what they read is parsed by it too.
    ///
    /// @param xml An XML document's text, e.g. an Events record.
    /// @return It as a Saxon document, read without any external entity or DTD.
    /// @throws SaxonApiException if it is not well-formed.
    public static XdmNode parse(final String xml) throws SaxonApiException {
        return PROCESSOR.newDocumentBuilder().build(new SAXSource(LockedSaxon.reader(),
                new InputSource(new StringReader(xml))));
    }

    /// @param defaultNamespace The namespace unprefixed element names are in, or null or "" for none.
    /// @return An XPath compiler of the functions' processor, for paths selecting what the functions read in a
    /// document [#parse] gave.
    public static XPathCompiler xpath(final String defaultNamespace) {
        final XPathCompiler compiler = PROCESSOR.newXPathCompiler();
        if (defaultNamespace != null && !defaultNamespace.isEmpty()) {
            compiler.declareNamespace("", defaultNamespace);
        }
        return compiler;
    }

    /// Compiles functions into one stylesheet.
    ///
    /// @param defaultNamespace The namespace unprefixed element names are in (the Events'), or null for none.
    /// @param definitions      The functions, each named once.
    /// @return The compiled functions, or the errors compiling them.
    public static Compiled compile(final String defaultNamespace, final List<Definition> definitions) {
        return compile(defaultNamespace, definitions, List.of());
    }

    /// Compiles functions into one stylesheet, a plan's own first.
    ///
    /// @param defaultNamespace The namespace unprefixed element names are in (the Events'), or null for none.
    /// @param definitions      The generated functions, each named once.
    /// @param declared         The plan's own functions, each named once, none named as a generated one.
    /// @return The compiled functions, or the errors compiling them.
    public static Compiled compile(final String defaultNamespace,
                                   final List<Definition> definitions,
                                   final List<Declared> declared) {
        final StringBuilder sheet = new StringBuilder("<xsl:stylesheet xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\""
                                                      + " xmlns:stroom=\"" + XsltSafety.STROOM + "\""
                                                      + declarations());
        if (defaultNamespace != null && !defaultNamespace.isEmpty()) {
            sheet.append(" xpath-default-namespace=\"").append(escaped(defaultNamespace))
                    .append('"');
        }
        sheet.append(" version=\"3.0\">\n");
        // One function a line, so an error's line names its function.
        final List<String> byLine = new ArrayList<>();
        declared.forEach(own -> {
            sheet.append(function(own, "  ")).append('\n');
            byLine.add(own.name());
        });
        definitions.forEach(definition -> {
            sheet.append(function(definition, "  ")).append('\n');
            byLine.add(definition.name());
        });
        sheet.append("</xsl:stylesheet>");
        final Errors errors = new Errors(byLine);
        try {
            final XsltCompiler compiler = PROCESSOR.newXsltCompiler();
            compiler.setErrorListener(errors);
            final XsltExecutable executable = compiler.compile(new SAXSource(LockedSaxon.reader(),
                    new InputSource(new StringReader(sheet.toString()))));
            return new Compiled(executable, List.of(), Map.of());
        } catch (final SaxonApiException | RuntimeException e) {
            if (errors.found.isEmpty()) {
                errors.add("", StroomXPath.explained(String.valueOf(e.getMessage()).strip()));
            }
            return new Compiled(null, List.copyOf(errors.found), errors.byFunction);
        }
    }

    // Text as an attribute's value: escaped, white space other than a space kept as it is (not normalised).
    private static String escaped(final String text) {
        final StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            final char ch = text.charAt(i);
            switch (ch) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\n' -> out.append("&#10;");
                case '\r' -> out.append("&#13;");
                case '\t' -> out.append("&#9;");
                default -> out.append(ch);
            }
        }
        return out.toString();
    }

    // Stroom's functions the expressions may call, added to the processor.
    private static Processor withStroomFunctions(final Processor processor) {
        processor.registerExtensionFunction(new HexToDec());
        return processor;
    }


    // --------------------------------------------------------------------------------


    /// One expression as a function: its body reads its one parameter.
    ///
    /// @param name   Its local name (an NCName), e.g. `value-event.id`.
    /// @param param  Its parameter's name, e.g. `value` or `event`.
    /// @param select Its body, an XPath expression reading the parameter, e.g. `$value ! (lower-case(.))`.
    public record Definition(String name, String param, String select) {

    }

    /// A function a plan defines itself, which its expressions call as `plan:<name>(...)`.
    ///
    /// @param name   Its local name (an NCName), e.g. `code`.
    /// @param params Its parameters' names, each read in the body as `$<name>`, any sequence.
    /// @param as     Its result's sequence type, e.g. `xs:string?`, or null for any sequence.
    /// @param select Its body, an XPath expression reading the parameters.
    public record Declared(String name, List<String> params, String as, String select) {

        /// Fills in the defaults for nulls.
        public Declared {
            params = List.copyOf(Objects.requireNonNullElse(params, List.of()));
        }

        /// @return Its result's sequence type, `item()*` where none is given.
        public String asOrAny() {
            return as == null || as.isBlank()
                    ? "item()*"
                    : as;
        }
    }

    /// Functions compiled, or the errors compiling them.
    public static final class Compiled {

        private final XsltExecutable executable;
        private final List<String> errors;
        private final Map<String, List<String>> errorsByFunction;
        private Xslt30Transformer transformer;

        private Compiled(final XsltExecutable executable,
                         final List<String> errors,
                         final Map<String, List<String>> errorsByFunction) {
            this.executable = executable;
            this.errors = errors;
            this.errorsByFunction = errorsByFunction;
        }

        /// @return The errors compiling them, each its code and message; empty when they compiled.
        public List<String> errors() {
            return errors;
        }

        /// @return The errors compiling them by the function each is in (its local name; "" where Saxon doesn't
        /// say), in the order found; empty when they compiled.
        public Map<String, List<String>> errorsByFunction() {
            return errorsByFunction;
        }

        /// @return True if they compiled.
        public boolean ok() {
            return executable != null;
        }

        /// Calls a function. Not for use on more than one thread at once.
        ///
        /// @param name  The function's local name.
        /// @param value The value it reads (a node of an Event, or the Event).
        /// @return Each item it gives, as text.
        /// @throws Failure if it fails (or didn't compile).
        public List<String> evaluate(final String name, final XdmItem value) throws Failure {
            if (executable == null) {
                throw new Failure(null, String.join("; ", errors));
            }
            if (transformer == null) {
                transformer = executable.load30();
                // A failure is thrown to the caller, which says it: Saxon's own listener would also print it.
                transformer.setErrorListener(new Silent());
            }
            try {
                final XdmValue result = transformer.callFunction(new QName(NAMESPACE, name), new XdmValue[]{value});
                final List<String> out = new ArrayList<>();
                for (final XdmItem item : result) {
                    out.add(item.getStringValue());
                }
                return out;
            } catch (final SaxonApiException | RuntimeException e) {
                throw new Failure(codeOf(e), StroomXPath.explained(String.valueOf(e.getMessage()).strip()));
            }
        }

        private static String codeOf(final Exception e) {
            for (Throwable cause = e; cause != null; cause = cause.getCause()) {
                if (cause instanceof final XPathException xPathException
                    && xPathException.getErrorCodeLocalPart() != null) {
                    return xPathException.getErrorCodeLocalPart();
                }
                if (cause instanceof final SaxonApiException saxon && saxon.getErrorCode() != null) {
                    return saxon.getErrorCode().getLocalName();
                }
            }
            return null;
        }
    }

    /// An expression failing as it is evaluated.
    public static final class Failure extends Exception {

        private final String code;

        /// @param code    The XPath error code, e.g. `FORX0003`, or null.
        /// @param message What failed.
        public Failure(final String code, final String message) {
            super(code == null || message.startsWith(code)
                    ? message
                    : code + " " + message);
            this.code = code;
        }

        /// @return The XPath error code, or null.
        public String code() {
            return code;
        }
    }

    // Stroom's stroom:hex-to-dec: its one argument (a string) read as a hexadecimal number with Java's
    // Long.parseLong(text, 16), as Stroom's HexToDec does: a sign allowed, no 0x, a 64-bit range; none where it
    // can't be read (Stroom warns of it).
    private static final class HexToDec implements ExtensionFunction {

        @Override
        public QName getName() {
            return new QName(XsltSafety.STROOM, "hex-to-dec");
        }

        @Override
        public SequenceType getResultType() {
            return SequenceType.makeSequenceType(ItemType.STRING, OccurrenceIndicator.ZERO_OR_ONE);
        }

        @Override
        public SequenceType[] getArgumentTypes() {
            return new SequenceType[]{SequenceType.makeSequenceType(ItemType.STRING, OccurrenceIndicator.ONE)};
        }

        @Override
        public XdmValue call(final XdmValue[] arguments) {
            try {
                return new XdmAtomicValue(Long.toString(Long.parseLong(arguments[0].itemAt(0).getStringValue(),
                        16)));
            } catch (final NumberFormatException e) {
                return XdmEmptySequence.getInstance();
            }
        }
    }

    // Says nothing: a dynamic error is thrown to the caller, which says it.
    private static final class Silent implements ErrorListener {

        @Override
        public void warning(final TransformerException exception) {
            // Thrown to the caller where it matters.
        }

        @Override
        public void error(final TransformerException exception) {
            // Thrown to the caller.
        }

        @Override
        public void fatalError(final TransformerException exception) {
            // Thrown to the caller.
        }
    }

    // Collects Saxon's static errors, each its code and message.
    private static final class Errors implements ErrorListener {

        private final List<String> found = new ArrayList<>();
        private final Map<String, List<String>> byFunction = new LinkedHashMap<>();
        private final List<String> byLine;

        private Errors(final List<String> byLine) {
            this.byLine = byLine;
        }

        @Override
        public void warning(final TransformerException exception) {
            // Warnings are not errors.
        }

        @Override
        public void error(final TransformerException exception) {
            add(exception);
        }

        @Override
        public void fatalError(final TransformerException exception) {
            add(exception);
        }

        private void add(final TransformerException exception) {
            final String code = exception instanceof final XPathException xPathException
                                && xPathException.getErrorCodeLocalPart() != null
                    ? xPathException.getErrorCodeLocalPart() + " "
                    : "";
            final String message = StroomXPath.explained((code + exception.getMessage()).strip());
            add(functionAt(exception), message);
        }

        private void add(final String function, final String message) {
            if (!found.contains(message)) {
                found.add(message);
                byFunction.computeIfAbsent(function, name -> new ArrayList<>()).add(message);
            }
        }

        // The function on the line the error is on, or "" where it isn't said.
        private String functionAt(final TransformerException exception) {
            final int line = exception.getLocator() == null
                    ? -1
                    : exception.getLocator().getLineNumber();
            final int at = line - FIRST_FUNCTION_LINE;
            return at >= 0 && at < byLine.size()
                    ? byLine.get(at)
                    : "";
        }
    }
}
