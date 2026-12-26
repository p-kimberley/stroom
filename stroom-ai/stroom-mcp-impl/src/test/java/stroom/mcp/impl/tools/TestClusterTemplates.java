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
import stroom.ai.api.ElasticIndexTemplates.IndexTemplate;
import stroom.ai.api.ElasticIndexTemplates.IndexTemplates;
import stroom.ai.api.ElasticIndexTemplates.Status;
import stroom.ai.impl.tools.ToolRefusal;
import stroom.ai.impl.tools.documents.DocumentAccess;
import stroom.ai.impl.tools.indexing.FieldPlan;
import stroom.ai.impl.tools.indexing.IndexVariable;
import stroom.ai.impl.tools.indexing.PlannedField;
import stroom.docref.DocRef;
import stroom.pipeline.shared.PipelineDoc;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;

/// Which index template applies to the indices an index name with variables writes to: read for each index the plan
/// says it writes to, with the cluster's connection.
class TestClusterTemplates {

    private static final String CLUSTER = "cluster-uuid";
    private static final FieldPlan PLAN = FieldPlan.of("elasticsearch", "w{_suffix}-v1", "@timestamp", List.of(
                    PlannedField.of("StreamId", "id", "@StreamId")))
            .withIndexVariables(List.of(new IndexVariable("_suffix", List.of(new IndexVariable.Case(
                    "EventDetail/TypeId = '4104'", "'-rs'")), null, "-std")));

    // The template applying to each index name read, by name; one not given has none.
    private final Map<String, String> applying = new LinkedHashMap<>();
    private final List<String> read = new ArrayList<>();
    private final ClusterTemplates clusterTemplates = clusterTemplates();

    @Test
    void oneTemplateApplyingToEveryIndexIsTheOneThatApplies() {
        applying.put("w-rs-v1", "w-all");
        applying.put("w-std-v1", "w-all");

        final ClusterTemplates.OnCluster onCluster = clusterTemplates.read(destination(), PLAN);

        assertThat(read).containsExactly("w-rs-v1", "w-std-v1");
        assertThat(onCluster.state()).isEqualTo(ClusterTemplates.State.APPLIES);
        assertThat(onCluster.applies()).isEqualTo("w-all");
        assertThat(onCluster.body()).isEqualTo(body("w-all"));
        assertThat(onCluster.several()).isFalse();
        assertThat(onCluster.matches("w-all")).isTrue();
        assertThat(onCluster.each()).containsOnlyKeys("w-rs-v1", "w-std-v1");
    }

    @Test
    void aTemplateForEachRetentionIsEachNamed() {
        // One template per retention, as a site with an ILM policy per retention commits them.
        applying.put("w-rs-v1", "w-short");
        applying.put("w-std-v1", "w-long");

        final ClusterTemplates.OnCluster onCluster = clusterTemplates.read(destination(), PLAN);

        assertThat(onCluster.state()).isEqualTo(ClusterTemplates.State.APPLIES);
        assertThat(onCluster.applies()).isEqualTo("w-short, w-long");
        assertThat(onCluster.body()).isNull();
        assertThat(onCluster.several()).isTrue();
        assertThat(onCluster.matches("w-short")).isFalse();
        assertThat(onCluster.each().get("w-std-v1").body()).isEqualTo(body("w-long"));
    }

    @Test
    void anIndexWithNoTemplateIsNamed() {
        applying.put("w-rs-v1", "w-short");

        final ClusterTemplates.OnCluster onCluster = clusterTemplates.read(destination(), PLAN);

        assertThat(onCluster.state()).isEqualTo(ClusterTemplates.State.NONE);
        assertThat(onCluster.uncovered()).containsExactly("w-std-v1");
        assertThat(onCluster.uncoveredSaid()).isEqualTo(" (for 'w-std-v1', one of the indices it writes to, as its "
                                                        + "variables give them)");
    }

    @Test
    void indexingIsRefusedWhileAnIndexTheVariablesGiveHasNoTemplate() {
        // A template for the short retention alone: the other index would be made with a dynamic mapping.
        applying.put("w-rs-v1", "w-short");
        final IndexPlans plans = Mockito.mock(IndexPlans.class);
        Mockito.when(plans.kept("pipeline-uuid")).thenReturn(Optional.of(PLAN));
        clusterTemplates.setPlans(() -> plans);
        final PipelineDoc pipeline = PipelineDoc.builder().uuid("pipeline-uuid").name("W-Indexing").build();

        assertThatThrownBy(() -> clusterTemplates.refuseWithoutTemplate(pipeline, destination(),
                "create_processor_filter"))
                .isInstanceOf(ToolRefusal.class)
                .hasMessageStartingWith("No index template matching Elasticsearch index 'w{_suffix}-v1' (for "
                                        + "'w-std-v1', one of the indices it writes to, as its variables give them) "
                                        + "is on cluster ES_DEV");
        applying.put("w-std-v1", "w-long");
        clusterTemplates.refuseWithoutTemplate(pipeline, destination(), "create_processor_filter");
    }

    @Test
    void thePipelinesOwnIndexNameIsReadWhereTheKeptPlanNamesAnEarlierVersion() {
        applying.put("w-rs-v2", "w2");
        applying.put("w-std-v2", "w2");
        final Map<String, Object> copied = destination();
        copied.put("index name", "w{_suffix}-v2");

        assertThat(clusterTemplates.read(copied, PLAN).applies()).isEqualTo("w2");
        assertThat(read).containsExactly("w-rs-v2", "w-std-v2");
    }

    @Test
    void anIndexNotReadIsNotKnown() {
        applying.put("w-rs-v1", "w-short");
        applying.put("w-std-v1", null);

        final ClusterTemplates.OnCluster onCluster = clusterTemplates.read(destination(), PLAN);

        assertThat(onCluster.state()).isEqualTo(ClusterTemplates.State.UNKNOWN);
        assertThat(onCluster.why()).isEqualTo("for 'w-std-v1', Stroom couldn't read the cluster's index templates: "
                                              + "refused");
    }

    @Test
    void aNameWithoutVariablesOrWithoutAPlanIsReadAsItIs() {
        applying.put("w-v1", "w");
        final Map<String, Object> plain = destination();
        plain.put("index name", "w-v1");

        assertThat(clusterTemplates.read(plain, PLAN.withIndexName("w-v1").withIndexVariables(List.of())).applies())
                .isEqualTo("w");
        assertThat(read).containsExactly("w-v1");
        applying.put("w{_suffix}-v1", "as-it-is");
        assertThat(clusterTemplates.read(destination(), (FieldPlan) null).applies()).isEqualTo("as-it-is");
    }

    private static Map<String, Object> destination() {
        final Map<String, Object> destination = new LinkedHashMap<>();
        destination.put("index name", "w{_suffix}-v1");
        destination.put("cluster", "ES_DEV");
        destination.put(IndexTemplateAgreements.CLUSTER_UUID, CLUSTER);
        return destination;
    }

    private static String body(final String name) {
        return "{\"index_patterns\": [\"" + name + "*\"]}";
    }

    private ClusterTemplates clusterTemplates() {
        final PipelineIndex pipelineIndex = Mockito.mock(PipelineIndex.class);
        Mockito.when(pipelineIndex.list(any())).thenReturn(List.<DocRef>of());
        final ElasticIndexTemplates reader = new ElasticIndexTemplates() {
            @Override
            public IndexTemplates read(final DocRef index) {
                throw new IllegalStateException("no Elastic Index doc names the index");
            }

            @Override
            public IndexTemplates read(final DocRef cluster, final String indexName) {
                read.add(indexName);
                if (applying.containsKey(indexName) && applying.get(indexName) == null) {
                    return new IndexTemplates(indexName, null, null, new IndexTemplate(Status.FORBIDDEN, null, null,
                            List.of(), "refused"), List.of());
                }
                final String name = applying.get(indexName);
                return new IndexTemplates(indexName, null, null, name == null
                        ? new IndexTemplate(Status.NOT_FOUND, null, null, List.of(), "none")
                        : new IndexTemplate(Status.OK, name, body(name), List.of(), null), List.of());
            }
        };
        return new ClusterTemplates(pipelineIndex, Mockito.mock(DocumentAccess.class), () -> reader);
    }
}
