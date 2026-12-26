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
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
    /// @param param      The parameter the expression reads, e.g. `value`.
    /// @param select     The function's body, reading the parameter.
    /// @param expression The expression as the plan gives it, for the refusal check.
    /// @return What is wrong, or null for nothing.
    public static String problem(final String param, final String select, final String expression) {
        final String refused = refused(expression);
        if (refused != null) {
            return refused;
        }
        final String key = param + "\n" + select;
        final String known = CHECKED.get(key);
        if (known != null) {
            return known.isEmpty()
                    ? null
                    : known;
        }
        final Definition probe = new Definition("probe", param, select);
        final Compiled compiled = compile(null, List.of(probe));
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
        CHECKED.put(key, Objects.requireNonNullElse(found, ""));
        return found;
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
        final StringBuilder sheet = new StringBuilder("<xsl:stylesheet xmlns:xsl=\"http://www.w3.org/1999/XSL/Transform\""
                                                      + " xmlns:stroom=\"" + XsltSafety.STROOM + "\""
                                                      + declarations());
        if (defaultNamespace != null && !defaultNamespace.isEmpty()) {
            sheet.append(" xpath-default-namespace=\"").append(escaped(defaultNamespace))
                    .append('"');
        }
        sheet.append(" version=\"3.0\">\n");
        definitions.forEach(definition -> sheet.append(function(definition, "  ")).append('\n'));
        sheet.append("</xsl:stylesheet>");
        final Errors errors = new Errors();
        try {
            final XsltCompiler compiler = PROCESSOR.newXsltCompiler();
            compiler.setErrorListener(errors);
            final XsltExecutable executable = compiler.compile(new SAXSource(LockedSaxon.reader(),
                    new InputSource(new StringReader(sheet.toString()))));
            return new Compiled(executable, List.of());
        } catch (final SaxonApiException | RuntimeException e) {
            if (errors.found.isEmpty()) {
                errors.found.add(StroomXPath.explained(String.valueOf(e.getMessage()).strip()));
            }
            return new Compiled(null, List.copyOf(errors.found));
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

    /// Functions compiled, or the errors compiling them.
    public static final class Compiled {

        private final XsltExecutable executable;
        private final List<String> errors;
        private Xslt30Transformer transformer;

        private Compiled(final XsltExecutable executable, final List<String> errors) {
            this.executable = executable;
            this.errors = errors;
        }

        /// @return The errors compiling them, each its code and message; empty when they compiled.
        public List<String> errors() {
            return errors;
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

    // Collects Saxon's static errors, each its code and message.
    private static final class Errors implements ErrorListener {

        private final List<String> found = new ArrayList<>();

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
            if (!found.contains(message)) {
                found.add(message);
            }
        }
    }
}
