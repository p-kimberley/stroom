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

package stroom.mcp.impl.e2e;

import stroom.meta.shared.Meta;
import stroom.processor.api.ProcessorFilterService;

import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/// A new version of a promoted translation pipeline, promoted and handed over, walked through the REAL tools on a
/// real Stroom as eval case 61's agent did: the first version promoted with its filter left disabled (as a setup
/// build is), a later build copying it to V1.1 (copy_pipeline), processing the feed's existing stream through the
/// build's test feed and reprocessing it, then promoting (the build's test output and test filters tidied up, a
/// production filter made on V1.1, disabled). The user enables the filters the promotion handed over, in the order
/// it lists them, Stroom's jobs run, and the feed's existing raw stream then has Events made by V1.1 in production.
class TestE2ePromotedNewVersionProcessing extends AbstractE2eTest {

    private static final String STAMP = Long.toString(System.currentTimeMillis(), 36);
    private static final String DEST = "System/E2E Promoted/NewVersion" + STAMP;

    @Inject
    private ProcessorFilterService processorFilterService;

    @Test
    void theHandedOverFilterOfANewVersionTranslatesTheStreamsItsBuildProcessed() {
        final Onboarded source = onboard(new Case("nv" + STAMP, "Event Data (Text)", CSV_SAMPLE, CSV_SPLITTER,
                CSV_XSLT));
        final long raw = source.raw();
        promote(source.build(), Map.of("Feed", DEST, "Pipeline", DEST, "XSLT", DEST, "TextConverter", DEST,
                "Documentation", DEST));
        // The first version's production filter is left disabled, as the eval setup leaves it (filter 4 in case 61).
        dump("raw stream's children after the first promotion", childrenOf(raw));

        // A later build: V1.1, a copy of the promoted pipeline, its sample processed through the build's test feed
        // and reprocessed, as the agent did (filters 5 and 6 in case 61).
        final String build = "nv-later-" + STAMP;
        final Map<String, Object> copied = agreed("copy_pipeline", args("build", build, "source_uuid",
                source.pipelineUuid(), "new_name", source.pipelineName()));
        dump("copy_pipeline", copied);
        final String version = uuidOf(copied);
        final String versionXslt = list(copied, "copied_documents").stream()
                .filter(document -> "XSLT".equals(document.get("type")))
                .map(document -> (String) document.get("uuid"))
                .findFirst()
                .orElseThrow();
        readBackCopy(build, source.feed(), versionXslt, version, List.of(raw));
        final Map<String, Object> stepped = stepSample(version, List.of(raw));
        assertThat(stepped).as("stepped clean: %s", stepped.get("groups")).containsEntry("verdict", "clean");
        final Map<String, Object> processed = process(version, List.of(raw));
        dump("processed in the build", processed);
        assertThat(processed).as("processed in the build: %s", processed.get("streams"))
                .containsEntry("gate", "pass");
        agreed("reprocess_streams", args("pipeline_uuid", version, "stream_ids", List.of(raw)));
        processAll();
        dump("raw stream's children after the build's processing", childrenOf(raw));

        // Promoted with its tidy-up: the build's test output and test filters gone, a production filter made on
        // V1.1, disabled.
        final Map<String, Object> promoted = json("promote_build", args("build", build, "destinations", Map.of()));
        dump("promote_build " + build, promoted);
        assertThat(promoted).as("promoted: %s", promoted).containsKey("promoted");
        dump("raw stream's children after promotion", childrenOf(raw));

        // The user enables each filter the promotion handed over, in the order it lists them, and Stroom's jobs run.
        final List<Integer> enabled = new ArrayList<>();
        final List<Map<String, Object>> handedOver = new ArrayList<>(list(promoted, "processing_filters"));
        handedOver.addAll(list(promoted, "follow_on_filters"));
        for (final Map<String, Object> filter : handedOver) {
            final int filterId = (int) number(filter.get("filter_id"));
            enabled.add(filterId);
            asUser(admin, () -> processorFilterService.setEnabled(filterId, true));
        }
        dump("filters enabled", enabled);
        assertThat(enabled).as("the promotion handed over a filter to enable").isNotEmpty();
        processAll();
        processAll();

        // The existing raw stream translated in production by V1.1.
        final List<Meta> children = childrenOf(raw);
        dump("raw stream's children once production ran", children.stream()
                .map(meta -> meta.getId() + " " + meta.getTypeName() + " " + meta.getFeedName() + " pipeline="
                             + meta.getPipelineUuid() + " filter=" + meta.getProcessorFilterId())
                .toList());
        assertThat(children)
                .as("raw stream %s has an Events stream made by V1.1 (%s) once its handed-over filters %s ran",
                        raw, version, enabled)
                .anySatisfy(meta -> {
                    assertThat(meta.getTypeName()).isEqualTo("Events");
                    assertThat(meta.getPipelineUuid()).isEqualTo(version);
                    assertThat(meta.getFeedName()).isEqualTo(source.feed());
                });
    }

    // promote_build: one call, the layout shown right above the approval form, promoted once the user agrees in it.
    private void promote(final String build, final Map<String, Object> destinations) {
        // A new feed promoted with the build keeps its uploaded streams (tidy_up=false): they stand in for the data it
        // received, which the later build reads.
        final Map<String, Object> promoted = json("promote_build", args("build", build, "destinations",
                destinations, "tidy_up", !destinations.containsKey("Feed")));
        dump("promote_build " + build, promoted);
        assertThat(promoted).as("promoted: %s", promoted).containsKey("promoted");
    }
}
