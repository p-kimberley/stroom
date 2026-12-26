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

import stroom.ai.api.ElasticIndexTemplates;
import stroom.ai.api.ElasticIndexTemplates.ComponentTemplate;
import stroom.ai.api.ElasticIndexTemplates.IndexTemplate;
import stroom.ai.api.ElasticIndexTemplates.IndexTemplates;
import stroom.ai.api.ElasticIndexTemplates.OverlappingTemplate;
import stroom.ai.api.ElasticIndexTemplates.ReadException;
import stroom.ai.api.ElasticIndexTemplates.Status;
import stroom.ai.impl.tools.JsonValues;
import stroom.ai.impl.tools.ToolRefusal;
import stroom.ai.impl.tools.documents.DocumentAccess;
import stroom.ai.impl.tools.documents.KeptMapping;
import stroom.ai.impl.tools.indexing.FieldPlan;
import stroom.ai.impl.tools.indexing.IndexDestinations;
import stroom.ai.impl.tools.indexing.IndexingHelpers;
import stroom.docref.DocRef;
import stroom.pipeline.shared.PipelineDoc;
import stroom.search.elastic.shared.ElasticClusterDoc;
import stroom.search.elastic.shared.ElasticIndexDoc;
import stroom.util.logging.LambdaLogger;
import stroom.util.logging.LambdaLoggerFactory;
import stroom.util.logging.LogUtil;
import stroom.util.shared.NullSafe;

import jakarta.inject.Inject;
import jakarta.inject.Provider;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/// Which index template applies, on the cluster, to the index an Elasticsearch indexing pipeline writes to: read by
/// Stroom through the Elastic Index docs naming that index on the pipeline's cluster, as the user, as a search reads
/// them; or, while no doc names it (one is usually made once the index holds documents), with the pipeline's Elastic
/// Cluster doc's connection, as the user. Before indexing starts, so a template not yet committed is found then
/// rather than by the dynamic mapping the index is made with (otherwise an approval "only once the template is
/// committed" can be accepted early, and documents indexed with a dynamic mapping the template can no longer change).
class ClusterTemplates {

    private static final LambdaLogger LOGGER = LambdaLoggerFactory.getLogger(ClusterTemplates.class);

    private final PipelineIndex pipelineIndex;
    private final DocumentAccess documentAccess;
    private final Provider<ElasticIndexTemplates> elasticIndexTemplatesProvider;
    // Reads the plan kept with a pipeline's indexing XSLT; none in tests that make it themselves.
    private Provider<IndexPlans> plansProvider;

    /// @param pipelineIndex                 Lists the Elastic Index docs.
    /// @param documentAccess                Reads each, checking View.
    /// @param elasticIndexTemplatesProvider Reads the templates that apply to an Elastic Index doc's index.
    @Inject
    ClusterTemplates(final PipelineIndex pipelineIndex,
                     final DocumentAccess documentAccess,
                     final Provider<ElasticIndexTemplates> elasticIndexTemplatesProvider) {
        this.pipelineIndex = pipelineIndex;
        this.documentAccess = documentAccess;
        this.elasticIndexTemplatesProvider = elasticIndexTemplatesProvider;
    }

    /// The plans kept with indexing pipelines' XSLTs, for the indices an index name with variables writes to (set by
    /// injection; none in tests that make it themselves, where such a name is read as its pattern).
    ///
    /// @param plans Reads them.
    @Inject
    void setPlans(final Provider<IndexPlans> plans) {
        this.plansProvider = plans;
    }

    /// Reads which index template applies to the pipeline's index on its cluster: for an index name with variables,
    /// to each index the plan kept with the pipeline's indexing XSLT tells it writes to ([IndexDestinations]), as a
    /// template applies to each index on its own (one per retention, say).
    ///
    /// @param destination  Where the pipeline writes ([IndexTemplateAgreements#elasticDestination]).
    /// @param pipelineUuid The pipeline, or null.
    /// @return As [#read(Map, FieldPlan)].
    OnCluster read(final Map<String, Object> destination, final String pipelineUuid) {
        return read(destination, keptPlan(pipelineUuid));
    }

    /// Reads which index template applies to the pipeline's index on its cluster, for an index name with variables
    /// to each index the plan tells it writes to, with the cluster's connection: where one template applies to them
    /// all, it; where several do, each named, with what applies to each in [OnCluster#each()]; where any has none, or
    /// isn't known, that. Without a plan for the name, or a cluster, the name is read as before (a name with
    /// variables as its pattern).
    ///
    /// @param destination Where the pipeline writes ([IndexTemplateAgreements#elasticDestination]).
    /// @param plan        The plan kept with the pipeline's indexing XSLT, or null.
    /// @return What was read: a template applies (with those that also match), none matches, or it isn't known
    /// (the pipeline names no index or cluster, or nothing could be read), with why.
    OnCluster read(final Map<String, Object> destination, final FieldPlan plan) {
        final String index = NullSafe.get(destination.get("index name"), String::valueOf);
        final String cluster = NullSafe.get(destination.get(IndexTemplateAgreements.CLUSTER_UUID), String::valueOf);
        if (plan == null || NullSafe.isBlankString(index) || NullSafe.isBlankString(cluster)) {
            return read(destination);
        }
        // The pipeline's own index name, with the plan's variables: the plan kept with a copied pipeline may still
        // name the version it was copied from.
        final IndexDestinations.Known known = IndexDestinations.of(index, plan.indexVariables());
        if (!known.variable() || known.names().isEmpty()) {
            return read(destination);
        }
        final Map<String, OnCluster> each = new LinkedHashMap<>();
        known.names().forEach(name -> each.put(name, readWithCluster(name, cluster)));
        return OnCluster.combined(each);
    }

    /// Reads which index template applies to the pipeline's index on its cluster, the index name as it is (one with
    /// variables matched as its pattern).
    ///
    /// @param destination Where the pipeline writes ([IndexTemplateAgreements#elasticDestination]).
    /// @return What was read: a template applies (with those that also match), none matches, or it isn't known
    /// (the pipeline names no index or cluster, or nothing could be read), with why.
    OnCluster read(final Map<String, Object> destination) {
        final String index = NullSafe.get(destination.get("index name"), String::valueOf);
        final String cluster = NullSafe.get(destination.get(IndexTemplateAgreements.CLUSTER_UUID), String::valueOf);
        if (NullSafe.isBlankString(index)) {
            return OnCluster.unknown("the pipeline has no indexName");
        }
        final List<ElasticIndexDoc> docs = docsFor(index, cluster);
        if (docs.isEmpty()) {
            return NullSafe.isBlankString(cluster)
                    ? OnCluster.unknown("no Elastic Index doc names '" + index + "' and the pipeline names no "
                                        + "cluster, so Stroom can't read the cluster's templates for it")
                    : readWithCluster(index, cluster);
        }
        final List<String> unknown = new ArrayList<>();
        boolean notFound = false;
        for (final ElasticIndexDoc doc : docs) {
            final IndexTemplate template;
            final IndexTemplates read;
            try {
                read = elasticIndexTemplatesProvider.get().read(doc.asDocRef());
                template = read == null
                        ? null
                        : read.indexTemplate();
            } catch (final ReadException e) {
                unknown.add(e.getMessage());
                continue;
            } catch (final RuntimeException e) {
                LOGGER.debug(() -> LogUtil.message("Templates of Elastic Index {} not read: {}", doc.getName(),
                        e.getMessage()));
                unknown.add(NullSafe.nonBlankStringElse(e.getMessage(), e.getClass().getSimpleName()));
                continue;
            }
            if (template == null) {
                unknown.add("no index template was read");
            } else if (template.status() == Status.OK && NullSafe.isNonBlankString(template.name())) {
                return new OnCluster(State.APPLIES, template.name(), template.overlapping().stream()
                        .map(OverlappingTemplate::name)
                        .toList(), doc.getName(), null, template.body(), read.componentTemplates());
            } else if (template.status() == Status.NOT_FOUND) {
                notFound = true;
            } else {
                unknown.add(NullSafe.nonBlankStringElse(template.message(), template.status().name()));
            }
        }
        if (notFound) {
            return new OnCluster(State.NONE, null, List.of(), docs.getFirst().getName(), null, null, List.of());
        }
        return OnCluster.unknown("Stroom couldn't read the cluster's index templates: " + String.join("; ",
                unknown.stream().distinct().toList()));
    }

    /// Refuses an Elasticsearch indexing run (create_processor_filter, reprocess_streams) while no index template
    /// matching the index is on the cluster, naming the one to commit. An approval saying "only once the template is
    /// committed" can be accepted before it is, leaving the documents indexed with a dynamic mapping the template can
    /// no longer change. Where the cluster's templates can't be
    /// read, nothing is refused: the approval still asks the user.
    ///
    /// @param pipeline    The indexing pipeline, its agreed template in its description.
    /// @param destination Where it writes ([IndexTemplateAgreements#elasticDestination]).
    /// @param tool        The tool to call again once the template is committed.
    /// @throws ToolRefusal when no template matching the index is on the cluster.
    void refuseWithoutTemplate(final PipelineDoc pipeline, final Map<String, Object> destination, final String tool) {
        final OnCluster onCluster = read(destination, pipeline.getUuid());
        if (onCluster.state() != State.NONE) {
            return;
        }
        final Map<String, Object> agreed = KeptMapping.readAgreedTemplate(pipeline.getDescription())
                .orElse(Map.of());
        final String devTools = NullSafe.string(NullSafe.get(agreed.get("dev_tools"), String::valueOf));
        final String toCommit = JsonValues.truthy(agreed.get("by_user"))
                ? "the user's own index template (they said it was committed)"
                : "the agreed index template '" + agreed.get("name") + "'" + (devTools.isEmpty()
                        ? ""
                        : " (" + devTools.lines().findFirst().orElse("") + ", the request propose_index_template "
                          + "or check_index_template showed for the cluster admin to copy)");
        throw new ToolRefusal("No index template matching Elasticsearch index '" + destination.get("index name")
                              + "'" + onCluster.uncoveredSaid() + " is on cluster " + destination.get("cluster")
                              + " (" + onCluster.readVia() + "): indexing now would make the index with a dynamic "
                              + "mapping that the template can't change later. The cluster admin commits "
                              + toCommit + " first; then " + tool + " again. Nothing was processed.");
    }

    // The templates applying to the index, read with the pipeline's cluster doc's connection: before any Elastic Index
    // doc names the index, as one is usually made once the index holds documents.
    private OnCluster readWithCluster(final String index, final String cluster) {
        final IndexTemplates read;
        try {
            read = elasticIndexTemplatesProvider.get().read(new DocRef(ElasticClusterDoc.TYPE, cluster), index);
        } catch (final ReadException e) {
            return OnCluster.unknown("Stroom couldn't read the cluster's index templates: " + e.getMessage());
        } catch (final RuntimeException e) {
            LOGGER.debug(() -> LogUtil.message("Templates for index {} on cluster {} not read: {}", index, cluster,
                    e.getMessage()));
            return OnCluster.unknown("Stroom couldn't read the cluster's index templates: "
                                     + NullSafe.nonBlankStringElse(e.getMessage(), e.getClass().getSimpleName()));
        }
        final IndexTemplate template = read == null
                ? null
                : read.indexTemplate();
        if (template == null) {
            return OnCluster.unknown("Stroom couldn't read the cluster's index templates: no index template was read");
        }
        if (template.status() == Status.OK && NullSafe.isNonBlankString(template.name())) {
            return new OnCluster(State.APPLIES, template.name(), template.overlapping().stream()
                    .map(OverlappingTemplate::name)
                    .toList(), null, null, template.body(), read.componentTemplates());
        }
        if (template.status() == Status.NOT_FOUND) {
            return new OnCluster(State.NONE, null, List.of(), null, null, null, List.of());
        }
        return OnCluster.unknown("Stroom couldn't read the cluster's index templates: "
                                 + NullSafe.nonBlankStringElse(template.message(), template.status().name()));
    }

    // The plan kept with the pipeline's indexing XSLT, or null.
    private FieldPlan keptPlan(final String pipelineUuid) {
        if (plansProvider == null || NullSafe.isBlankString(pipelineUuid)) {
            return null;
        }
        try {
            return plansProvider.get().kept(pipelineUuid).orElse(null);
        } catch (final RuntimeException e) {
            LOGGER.debug(() -> LogUtil.message("No plan read for pipeline {}: {}", pipelineUuid, e.getMessage()));
            return null;
        }
    }

    // The Elastic Index docs on the cluster that name the index the pipeline writes to.
    private List<ElasticIndexDoc> docsFor(final String index, final String cluster) {
        final List<ElasticIndexDoc> docs = new ArrayList<>();
        try {
            final List<DocRef> refs = pipelineIndex.list(ElasticIndexDoc.TYPE);
            for (final DocRef ref : refs.subList(0, Math.min(IndexDocs.MAX_ELASTIC_INDEXES,
                    refs.size()))) {
                final Optional<ElasticIndexDoc> doc = read(ref);
                if (doc.isPresent()
                    && NullSafe.isNonBlankString(doc.get().getIndexName())
                    && IndexingHelpers.writesToIndex(index, doc.get().getIndexName())
                    && (cluster == null
                        || doc.get().getClusterRef() == null
                        || cluster.equals(doc.get().getClusterRef().getUuid()))) {
                    docs.add(doc.get());
                }
            }
        } catch (final RuntimeException e) {
            LOGGER.debug(() -> LogUtil.message("Unable to list the Elastic Index docs: {}", e.getMessage()));
        }
        return docs;
    }

    private Optional<ElasticIndexDoc> read(final DocRef ref) {
        try {
            return documentAccess.read(ref, ElasticIndexDoc.class);
        } catch (final RuntimeException e) {
            // One doc gone or unreadable: the others are still read.
            LOGGER.debug(() -> LogUtil.message("Elastic Index doc {} not read: {}", ref.getUuid(), e.getMessage()));
            return Optional.empty();
        }
    }


    // --------------------------------------------------------------------------------


    /// What is known of the index templates on the cluster for the pipeline's index.
    enum State {
        /// An index template applies.
        APPLIES,
        /// No index template matches the index.
        NONE,
        /// Not known.
        UNKNOWN
    }


    // --------------------------------------------------------------------------------


    /// What was read of the cluster's index templates for a pipeline's index.
    ///
    /// @param state       What is known.
    /// @param applies     The template that applies, for [State#APPLIES], else null.
    /// @param overlapping The other templates that match but don't apply, highest priority first.
    /// @param readThrough The Elastic Index doc the templates were read through, or null where they were read with the
    ///                    cluster doc's connection, or not read.
    /// @param why         Why it isn't known, for [State#UNKNOWN], else null.
    /// @param body        The applying template as Elasticsearch returns it (JSON), for [State#APPLIES], else null.
    /// @param components  The component templates the applying template is composed of, in its order, each as read
    ///                    (or why not); empty for none.
    /// @param each        For an index name with variables, what was read for each index it writes to, by name;
    ///                    empty for one index.
    record OnCluster(State state,
                     String applies,
                     List<String> overlapping,
                     String readThrough,
                     String why,
                     String body,
                     List<ComponentTemplate> components,
                     Map<String, OnCluster> each) {

        /// Null components and each are none.
        OnCluster {
            components = components == null
                    ? List.of()
                    : List.copyOf(components);
            each = each == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(each));
        }

        /// What was read for one index.
        ///
        /// @param state       What is known.
        /// @param applies     The template that applies, or null.
        /// @param overlapping The other templates that match.
        /// @param readThrough The Elastic Index doc read through, or null.
        /// @param why         Why it isn't known, or null.
        /// @param body        The applying template, or null.
        /// @param components  Its component templates.
        OnCluster(final State state,
                  final String applies,
                  final List<String> overlapping,
                  final String readThrough,
                  final String why,
                  final String body,
                  final List<ComponentTemplate> components) {
            this(state, applies, overlapping, readThrough, why, body, components, Map.of());
        }

        static OnCluster unknown(final String why) {
            return new OnCluster(State.UNKNOWN, null, List.of(), null, why, null, List.of());
        }

        /// What was read for each index an index name with variables writes to, as one: any not known, not known
        /// (saying for which); else any with no template, none; else the one template applying to them all, or,
        /// where several apply, each named (`applies` lists them, with no body: each is in [#each()]).
        ///
        /// @param each What was read for each index, by name.
        /// @return It, as one.
        static OnCluster combined(final Map<String, OnCluster> each) {
            final List<String> unknown = new ArrayList<>();
            each.forEach((name, read) -> {
                if (read.state() == State.UNKNOWN) {
                    unknown.add("for '" + name + "', " + read.why());
                }
            });
            if (!unknown.isEmpty()) {
                return new OnCluster(State.UNKNOWN, null, List.of(), null, String.join("; ", unknown), null,
                        List.of(), each);
            }
            if (each.values().stream().anyMatch(read -> read.state() == State.NONE)) {
                return new OnCluster(State.NONE, null, List.of(), null, null, null, List.of(), each);
            }
            final List<String> applying = each.values().stream().map(OnCluster::applies).distinct().toList();
            final OnCluster first = each.values().iterator().next();
            if (applying.size() == 1) {
                return new OnCluster(State.APPLIES, first.applies(), first.overlapping(), first.readThrough(), null,
                        first.body(), first.components(), each);
            }
            return new OnCluster(State.APPLIES, String.join(", ", applying), List.of(), null, null, null,
                    List.of(), each);
        }

        /// @return True where several templates apply, each to some of the indices an index name with variables
        /// writes to ([#each()] says which).
        boolean several() {
            return !each.isEmpty() && state == State.APPLIES
                   && each.values().stream().map(OnCluster::applies).distinct().count() > 1;
        }

        /// @return The indices an index name with variables writes to that no template matches; empty for one
        /// index.
        List<String> uncovered() {
            return each.entrySet().stream()
                    .filter(entry -> entry.getValue().state() == State.NONE)
                    .map(Map.Entry::getKey)
                    .toList();
        }

        /// @return For a message after the index name: the indices it writes to that no template matches (e.g.
        /// ` (for 'w-std-v1', one of the indices it writes to)`); empty for one index.
        String uncoveredSaid() {
            final List<String> uncovered = uncovered();
            if (uncovered.isEmpty()) {
                return "";
            }
            return " (for " + String.join(", ", uncovered.stream().map(name -> "'" + name + "'").toList())
                   + (uncovered.size() == 1
                    ? ", one"
                    : ", some") + " of the indices it writes to, as its variables give them)";
        }

        /// @return How the templates were read, for a message: through an Elastic Index doc, or with the cluster's
        ///         connection.
        String readVia() {
            return readThrough == null
                    ? "read with the cluster's connection"
                    : "read through Elastic Index '" + readThrough + "'";
        }

        /// @param name A template's name.
        /// @return True if the template is on the cluster and matches the index, whether or not it applies.
        boolean matches(final String name) {
            if (several()) {
                return each.values().stream().allMatch(read -> read.matches(name));
            }
            return name != null && (name.equals(applies) || overlapping.contains(name));
        }
    }
}
