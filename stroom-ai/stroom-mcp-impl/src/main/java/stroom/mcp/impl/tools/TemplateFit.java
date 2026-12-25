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

import stroom.ai.impl.tools.ToolText;
import stroom.ai.impl.tools.indexing.TemplateMappings;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/// How an index template the user committed by hand, the one applying to the index on the cluster, maps the fields
/// the template agreed for the indexing pipeline maps explicitly: the same type, or one of the same family (noted),
/// fits; a type of another family, a field below one their template maps as a value, or a field their template
/// doesn't map where dynamic mapping is off, doesn't. A field their template doesn't map, under dynamic mapping, is
/// mapped by the cluster's dynamic rules as documents bring it: Elasticsearch can't say how before indexing, so it is
/// listed for verify_index to check once the sample is indexed. Where a component template couldn't be read, a field
/// their template doesn't map is listed as not checked rather than refused.
final class TemplateFit {

    // The types told apart only in how they index or store a value, not in what a search of them finds.
    private static final Map<String, String> FAMILIES = Map.ofEntries(
            Map.entry("keyword", "keyword"),
            Map.entry("constant_keyword", "keyword"),
            Map.entry("wildcard", "keyword"),
            Map.entry("text", "text"),
            Map.entry("match_only_text", "text"),
            Map.entry("long", "whole number"),
            Map.entry("integer", "whole number"),
            Map.entry("short", "whole number"),
            Map.entry("date", "date"),
            Map.entry("date_nanos", "date"));
    // The types holding fields below them.
    private static final Set<String> CONTAINERS = Set.of("object", "nested");
    private static final String OBJECT = "object";

    private TemplateFit() {
    }

    /// Compares the fields the agreed template maps explicitly with how the user's template maps them.
    ///
    /// @param agreed The agreed template's mapping, composed with its component templates.
    /// @param theirs The user's template's mapping, composed with the component templates read.
    /// @param unread The component templates of theirs that couldn't be read, each with why; empty for none.
    /// @return How each field fits.
    static Fit compare(final TemplateMappings.Mapping agreed,
                       final TemplateMappings.Mapping theirs,
                       final List<String> unread) {
        final List<String> refused = new ArrayList<>();
        final List<String> noted = new ArrayList<>();
        final List<String> dynamic = new ArrayList<>();
        final List<String> unchecked = new ArrayList<>();
        agreed.fields().forEach((field, spec) -> {
            final String planned = typeOf(spec);
            if (OBJECT.equals(planned) && hasChildren(agreed, field)) {
                // An object holding planned fields: its fields are compared, not it.
                return;
            }
            final String disabled = disabledAbove(theirs, field);
            if (disabled != null) {
                refused.add(field + ": their template maps '" + disabled + "' with enabled: false, so nothing below "
                            + "it is indexed, only kept in _source (the plan maps " + planned + ")");
                return;
            }
            final Map<String, Object> their = theirs.fields().get(field);
            if (their != null && isFalse(their.get("index")) && !isFalse(spec.get("index"))) {
                refused.add(field + ": their template maps it with index: false, so it is kept but never searchable "
                            + "(the plan indexes it)");
                return;
            }
            if (their != null) {
                compareType(field, spec, their, refused, noted);
                return;
            }
            final String above = valueAbove(theirs, field);
            if (above != null) {
                refused.add(field + ": their template maps '" + above + "' as "
                            + typeOf(theirs.fields().get(above)) + ", a value, so no field can be below it (the "
                            + "plan maps " + planned + ")");
                return;
            }
            if (!unread.isEmpty()) {
                unchecked.add(field);
                return;
            }
            final String setting = theirs.dynamicFor(field);
            switch (setting) {
                case "true" -> dynamic.add(field);
                case "strict" -> refused.add(field + ": their template doesn't map it, and dynamic is strict where "
                                             + "it falls, so every document holding it is refused (the plan maps "
                                             + planned + ")");
                default -> refused.add(field + ": their template doesn't map it, and dynamic is " + setting
                                       + " where it falls, so it is kept in _source only, never searchable (the "
                                       + "plan maps " + planned + ")");
            }
        });
        return new Fit(refused, noted, dynamic, unchecked, List.copyOf(unread));
    }

    // A field mapped by both: the same type fits; one of the same family fits, noted; another doesn't.
    private static void compareType(final String field,
                                    final Map<String, Object> spec,
                                    final Map<String, Object> their,
                                    final List<String> refused,
                                    final List<String> noted) {
        final String planned = typeOf(spec);
        final String theirType = typeOf(their);
        switch (kin(planned, theirType)) {
            case SAME -> {
                final Object format = spec.get("format");
                if (format != null && !Objects.equals(format, their.get("format"))) {
                    noted.add(field + ": the plan's date format is " + format + ", theirs "
                              + Objects.requireNonNullElse(their.get("format"), "Elasticsearch's default"));
                }
            }
            case FAMILY -> noted.add(familyNote(field, planned, theirType));
            case OTHER -> refused.add(field + ": their template maps it as " + theirType + ", the plan as "
                                      + planned);
        }
    }

    /// How a field's mapped type stands to the type the plan gives it.
    ///
    /// @param planned The plan's type, e.g. `keyword`.
    /// @param mapped  The type it is mapped as, e.g. `wildcard`.
    /// @return The same type, one of its family, or another.
    static Kin kin(final String planned, final String mapped) {
        if (planned.equals(mapped)) {
            return Kin.SAME;
        }
        final String family = FAMILIES.get(planned);
        return family != null && family.equals(FAMILIES.get(mapped))
                ? Kin.FAMILY
                : Kin.OTHER;
    }

    /// @param field   The field.
    /// @param planned The plan's type.
    /// @param mapped  The type of its family it is mapped as.
    /// @return A note saying so.
    static String familyNote(final String field, final String planned, final String mapped) {
        return field + ": mapped " + mapped + " where the plan maps " + planned + " (both " + FAMILIES.get(planned)
               + " types: searched the same way)";
    }

    /// @param type A mapped type.
    /// @return True for a type holding fields below it (object, nested).
    static boolean isContainer(final String type) {
        return CONTAINERS.contains(type);
    }

    // The nearest field above this one that their template maps as a value (not an object), or null.
    private static String valueAbove(final TemplateMappings.Mapping theirs, final String field) {
        final String[] parts = field.split("\\.", -1);
        for (int n = 1; n < parts.length; n++) {
            final String at = String.join(".", List.of(parts).subList(0, n));
            final Map<String, Object> spec = theirs.fields().get(at);
            if (spec != null && !CONTAINERS.contains(typeOf(spec))) {
                return at;
            }
        }
        return null;
    }

    // The nearest object above this field (or the field itself) their template maps with enabled: false, or null.
    private static String disabledAbove(final TemplateMappings.Mapping theirs, final String field) {
        final String[] parts = field.split("\\.", -1);
        for (int n = 1; n <= parts.length; n++) {
            final String at = String.join(".", List.of(parts).subList(0, n));
            final Map<String, Object> spec = theirs.fields().get(at);
            if (spec != null && isFalse(spec.get("enabled"))) {
                return at;
            }
        }
        return null;
    }

    // A mapping parameter set false, as given or as Elasticsearch returns it (text).
    private static boolean isFalse(final Object value) {
        return Boolean.FALSE.equals(value) || "false".equalsIgnoreCase(String.valueOf(value));
    }

    private static boolean hasChildren(final TemplateMappings.Mapping mapping, final String field) {
        final String prefix = field + ".";
        return mapping.fields().keySet().stream().anyMatch(name -> name.startsWith(prefix));
    }

    /// @param spec A field's mapping, or null.
    /// @return Its type, lower case: `object` where it gives none.
    static String typeOf(final Map<String, Object> spec) {
        final Object type = spec == null
                ? null
                : spec.get("type");
        return type == null
                ? OBJECT
                : ToolText.lower(ToolText.str(type));
    }


    // --------------------------------------------------------------------------------


    /// How a mapped type stands to the plan's.
    enum Kin {
        /// The same type.
        SAME,
        /// Another of the same family (e.g. wildcard for keyword): searched the same way.
        FAMILY,
        /// Another family: values are refused, dropped or searched otherwise.
        OTHER
    }


    // --------------------------------------------------------------------------------


    /// How the user's template maps the agreed template's fields.
    ///
    /// @param refused   Each field it maps so that documents lose it or are refused, with why.
    /// @param noted     Each field it maps with a type of the plan's type's family, or another date format.
    /// @param dynamic   The fields it leaves to the cluster's dynamic rules, checked once the sample is indexed.
    /// @param unchecked The fields it doesn't map where a component template couldn't be read.
    /// @param unread    The component templates that couldn't be read, each with why.
    record Fit(List<String> refused,
               List<String> noted,
               List<String> dynamic,
               List<String> unchecked,
               List<String> unread) {

        /// @return True if nothing is refused.
        boolean fits() {
            return refused.isEmpty();
        }
    }
}
