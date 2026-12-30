package com.minersweeper.javaservice.evaluation;

import com.minersweeper.javaservice.api.dto.PipelineRequest;
import com.minersweeper.javaservice.evaluation.conformance.LogReplayStatistics;
import com.minersweeper.javaservice.evaluation.discovery.DiscoveryArtifact;
import com.minersweeper.javaservice.evaluation.discovery.DiscoveryArtifactFactory;
import com.minersweeper.javaservice.evaluation.discovery.MinerDiscoverer;
import com.minersweeper.javaservice.evaluation.discovery.miners.AlphaMinerDiscoverer;
import com.minersweeper.javaservice.evaluation.discovery.miners.HeuristicsMinerDiscoverer;
import com.minersweeper.javaservice.evaluation.discovery.miners.InductiveMinerDiscoverer;
import com.minersweeper.javaservice.evaluation.discovery.miners.SplitMinerDiscoverer;
import com.minersweeper.javaservice.evaluation.discovery.miners.FastIMLogParityTest;
import com.minersweeper.javaservice.evaluation.io.LogLoader;
import com.minersweeper.javaservice.evaluation.io.PackedDerivedLogView;
import com.minersweeper.javaservice.evaluation.io.PackedLogAccess;
import com.minersweeper.javaservice.evaluation.io.PackedLogSubsetView;
import com.minersweeper.javaservice.evaluation.preprocessing.PreprocessingPipeline;
import com.minersweeper.javaservice.evaluation.reproducibility.CanonicalNetOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.deckfour.xes.classification.XEventAndClassifier;
import org.deckfour.xes.classification.XEventClassifier;
import org.deckfour.xes.classification.XEventLifeTransClassifier;
import org.deckfour.xes.classification.XEventResourceClassifier;
import org.deckfour.xes.classification.XEventClass;
import org.deckfour.xes.extension.std.XLifecycleExtension;
import org.deckfour.xes.classification.XEventNameClassifier;
import org.deckfour.xes.extension.std.XLifecycleExtension.StandardModel;
import org.deckfour.xes.model.XAttribute;
import org.deckfour.xes.model.XAttributeMap;
import org.deckfour.xes.model.XLog;
import org.deckfour.xes.model.XTrace;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/** Verifies exact parity across PackedLogAccess zero-wrapper fast paths and non-self-closing XES tags. */
public class PackedFastPathParityTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

    @Test public void differentialSepsis() throws Exception {
        differentialFile("Sepsis Cases - Event Log.xes");
    }

    @Test public void differentialBpi2012() throws Exception {
        differentialFile("BPI_Challenge_2012.xes");
    }

    private void differentialFile(String name) throws Exception {
        Path path = java.nio.file.Paths.get("/event_logs", name);
        org.junit.Assume.assumeTrue(Files.isRegularFile(path));
        differential(path, filterRequest("repair_log_filter"), filterRequest("projection_filter"));
    }

    @Test public void differentialSyntheticEditsAndChainedProjection() throws Exception {
        StringBuilder xml = new StringBuilder("<log><string key='title' value='edits'/>");
        for (String sequence : Arrays.asList("ABC", "ABC", "ABC", "ABC", "ABC", "ABC", "ABC",
                "ABC", "ABC", "ABC", "AC", "AXC", "ABXC")) {
            xml.append("<trace>");
            for (int i = 0; i < sequence.length(); i++) {
                xml.append("<event><string key='concept:name' value='").append(sequence.charAt(i))
                    .append("'/><int key='position' value='").append(i)
                    .append("'/><string key='lifecycle:transition' value='")
                    .append(i == 1 ? " START " : "complete").append("'/></event>");
            }
            xml.append("</trace>");
        }
        Path path = Files.write(folder.newFile("edits.xes").toPath(),
            xml.append("</log>").toString().getBytes(StandardCharsets.UTF_8));
        PipelineRequest repair = filterRequest("repair_log_filter");
        PipelineRequest projection = filterRequest("projection_filter");
        PipelineRequest both = filterRequest("repair_log_filter");
        both.pipeline.preprocessings = Arrays.asList(repair.pipeline.preprocessing, projection.pipeline.preprocessing);
        differential(path, repair, projection, both);
        XLog packed = new LogLoader(path.getParent(), true).loadLog(path.toFile());
        XLog edited = new PreprocessingPipeline(0).applyForDiscovery(null, packed, repair).log();
        assertEquals(3, edited.get(10).size());
        assertEquals("B", edited.get(10).get(1).getAttributes().get("concept:name").toString());
        assertEquals(edited.get(10).get(1).getID(), edited.get(10).get(1).getID());
        XLog copy = (XLog) edited.clone();
        copy.get(10).get(1).getAttributes().clear();
        assertTrue(edited.get(10).get(1).hasAttributes());
        int[] visited = {0};
        edited.accept(new org.deckfour.xes.model.XVisitor() {
            @Override public void visitEventPre(org.deckfour.xes.model.XEvent event, XTrace trace) { visited[0]++; }
        });
        assertEquals(edited.stream().mapToInt(XTrace::size).sum(), visited[0]);
    }

    @Test public void nonLiteralTransitionsAndClassifierClones() throws Exception {
        String xml = "<log><trace>"
            + "<event><string key='concept:name' value='A'/><int key='lifecycle:transition' value='12'/></event>"
            + "<event><string key='concept:name' value='B'/><boolean key='lifecycle:transition' value='true'/></event>"
            + "<event><string key='concept:name' value='C'/></event></trace></log>";
        Path path = Files.write(folder.newFile("typed.xes").toPath(), xml.getBytes(StandardCharsets.UTF_8));
        XLog raw = new LogLoader(path.getParent(), false).loadLog(path.toFile());
        XLog packed = new LogLoader(path.getParent(), true).loadLog(path.toFile());
        PipelineRequest all = filterRequest("projection_filter");
        all.pipeline.preprocessing.parameters.put("keep_threshold_p", 100);
        XLog derived = new PreprocessingPipeline(0).applyForDiscovery(null, packed, all).log();
        assertTrue(derived instanceof PackedDerivedLogView);
        XEventLifeTransClassifier lifecycle = new XEventLifeTransClassifier();
        for (XLog log : Arrays.asList(packed, derived)) {
            PackedLogAccess access = (PackedLogAccess) log;
            assertEquals(3, access.eventCount(0));
            for (int e = 0; e < 3; e++) {
                assertEquals(XLifecycleExtension.instance().extractTransition(raw.get(0).get(e)),
                    XLifecycleExtension.instance().extractTransition(log.get(0).get(e)));
                assertEquals(-1, access.eventLifecycleOrdinal(0, e));
                int id = access.eventLifecycleNameId(0, e);
                String identity = lifecycle.getClassIdentity(raw.get(0).get(e));
                assertEquals(identity, lifecycle.getClassIdentity(log.get(0).get(e)));
                assertEquals(identity, id < 0 ? "" : access.lifecycleName(id));
            }
            FastIMLogParityTest.assertLifecycleSummary(log);
            log.getClassifiers().addAll(Arrays.asList(lifecycle, new XEventResourceClassifier(),
                new XEventNameClassifier(), new XEventAndClassifier(new XEventNameClassifier(),
                    new XEventAndClassifier(lifecycle, new XEventResourceClassifier()))));
            XLog copy = (XLog) log.clone();
            for (int i = 0; i < log.getClassifiers().size(); i++) {
                XEventClassifier original = log.getClassifiers().get(i), clone = copy.getClassifiers().get(i);
                String name = original.name();
                assertEquals(original.getClass(), clone.getClass());
                assertEquals(name, clone.name());
                assertArrayEquals(original.getDefiningAttributeKeys(), clone.getDefiningAttributeKeys());
                assertNotSame(original.getDefiningAttributeKeys(), clone.getDefiningAttributeKeys());
                clone.setName("changed");
                assertEquals(name, original.name());
            }
        }
    }

    @Test public void differentialMissingKeysAndRawTransitions() throws Exception {
        String xml = "<log><trace/><trace><event/><event><string key='lifecycle:transition' value='START'/></event>"
            + "<event><string key='concept:name' value='A'/></event>"
            + "<event><string key='concept:name' value='A'/><string key='lifecycle:transition' value='start'/></event>"
            + "<event><string key='concept:name' value='A'/><string key='lifecycle:transition' value='START'/></event>"
            + "<event><string key='concept:name' value='A'/><string key='lifecycle:transition' value='START'/></event>"
            + "</trace></log>";
        Path path = Files.write(folder.newFile("missing.xes").toPath(), xml.getBytes(StandardCharsets.UTF_8));
        PipelineRequest all = filterRequest("projection_filter");
        all.pipeline.preprocessing.parameters.put("keep_threshold_p", 100);
        differential(path, filterRequest("projection_filter"), all);
    }

    // OpenXES lazy attribute maps use identity equality.
    private static void assertAttributes(XAttributeMap expected, XAttributeMap actual) {
        assertEquals(expected.size(), actual.size());
        for (XAttribute original : expected.values()) {
            XAttribute value = actual.get(original.getKey());
            assertNotNull(original.getKey(), value);
            assertEquals(original.getClass(), value.getClass());
            assertEquals(original.getExtension(), value.getExtension());
            assertEquals(original.toString(), value.toString());
            assertEquals(original.hasAttributes(), value.hasAttributes());
            if (original.hasAttributes()) assertAttributes(original.getAttributes(), value.getAttributes());
        }
    }

    private static void differential(Path path, PipelineRequest... requests) throws Exception {
        XLog packed = new LogLoader(path.getParent(), true).loadLog(path.toFile());
        XLog raw = new LogLoader(path.getParent(), false).loadLog(path.toFile());
        PreprocessingPipeline pipeline = new PreprocessingPipeline(32L << 20);
        for (PipelineRequest request : requests) {
            XLog expected = new PreprocessingPipeline(0).applyForDiscovery(null, raw, request).log();
            PreprocessingPipeline.Access first = pipeline.applyForDiscovery(null, packed, request);
            assertEquals("miss", first.cacheStatus());
            assertTrue(first.log() instanceof PackedDerivedLogView);
            first.log().getAttributes().clear();
            first.log().getClassifiers().clear();
            PreprocessingPipeline.Access second = pipeline.applyForDiscovery(null, packed, request);
            assertEquals("hit", second.cacheStatus());
            XLog actual = second.log();
            assertNotSame(first.log(), actual);
            assertTrue(actual instanceof PackedDerivedLogView);
            assertAttributes(expected.getAttributes(), actual.getAttributes());
            assertEquals(expected.getClassifiers(), actual.getClassifiers());
            assertEquals(expected.getExtensions(), actual.getExtensions());
            assertEquals(expected.getGlobalEventAttributes(), actual.getGlobalEventAttributes());
            assertEquals(expected.getGlobalTraceAttributes(), actual.getGlobalTraceAttributes());
            PackedLogAccess access = (PackedLogAccess) actual;
            assertEquals(expected.size(), access.traceCount());
            for (int t = 0; t < expected.size(); t++) {
                XTrace original = expected.get(t), result = actual.get(t);
                assertAttributes(original.getAttributes(), result.getAttributes());
                assertEquals(original.size(), access.eventCount(t));
                assertEquals(original.size(), result.size());
                for (int e = 0; e < original.size(); e++) {
                    XAttributeMap attrs = original.get(e).getAttributes();
                    assertAttributes(attrs, result.get(e).getAttributes());
                    int a = access.eventActivityId(t, e), l = access.eventLifecycleNameId(t, e);
                    assertEquals(Objects.toString(attrs.get("concept:name"), null), a < 0 ? null : access.activityName(a));
                    String lifecycle = Objects.toString(attrs.get("lifecycle:transition"), null);
                    assertEquals(lifecycle, l < 0 ? null : access.lifecycleName(l));
                    String transition = XLifecycleExtension.instance().extractTransition(original.get(e));
                    assertEquals(transition == null ? -1 : StandardModel.decode(transition).ordinal(),
                        access.eventLifecycleOrdinal(t, e));
                }
            }
        }
    }
    private static PipelineRequest filterRequest(String key) {
        PipelineRequest request = new PipelineRequest();
        request.pipeline = new PipelineRequest.PipelineConfig();
        request.pipeline.preprocessing = new PipelineRequest.PreprocessingConfig();
        request.pipeline.preprocessing.key = key;
        request.pipeline.preprocessing.parameters = new LinkedHashMap<>();
        return request;
    }

    @Test public void benchmarkPackedBpi2012() throws Exception {
        Path path = java.nio.file.Paths.get("/event_logs/BPI_Challenge_2012.xes");
        org.junit.Assume.assumeTrue(Files.exists(path));
        LogLoader loader = new LogLoader(path.getParent(), true);
        loader.loadLog(path.toFile());
        for (int i = 0; i < 4; i++) {
            long start = System.nanoTime();
            XLog packed = loader.loadLog(path.toFile());
            System.out.printf("warm open %.2f ms%n", (System.nanoTime() - start) / 1e6);
            for (String key : Arrays.asList("repair_log_filter", "projection_filter")) {
                PreprocessingPipeline pipeline = new PreprocessingPipeline(32L << 20);
                PipelineRequest request = filterRequest(key);
                for (int j = 0; j < 2; j++) {
                    start = System.nanoTime();
                    PreprocessingPipeline.Access result = pipeline.applyForDiscovery(null, packed, request);
                    System.out.printf("%s %s %.2f ms %d traces%n", key, result.cacheStatus(),
                        (System.nanoTime() - start) / 1e6, result.log().size());
                    assertEquals(j == 0 ? "miss" : "hit", result.cacheStatus());
                    if (j == 1) System.out.printf("%s selection %d bytes%n", key,
                        ((PackedDerivedLogView) result.log()).estimatedBytes());
                }
            }
        }
    }

    private static final String BPI17_STYLE_XES =
        "<?xml version=\"1.0\" ?><log xes.version=\"1849.2016\" xes.features=\"nested-attributes\">"
        + "<extension name=\"Concept\" prefix=\"concept\" uri=\"http://www.xes-standard.org/concept.xesext\"></extension>"
        + "<extension name=\"Lifecycle\" prefix=\"lifecycle\" uri=\"http://www.xes-standard.org/lifecycle.xesext\"></extension>"
        + "<global scope=\"trace\"><string key=\"concept:name\" value=\"DEFAULT\"></string></global>"
        + "<global scope=\"event\"><string key=\"concept:name\" value=\"DEFAULT\"></string></global>"
        + "<classifier name=\"Activity\" keys=\"concept:name\"></classifier>"
        + "<trace><string key=\"concept:name\" value=\"t1\"></string>"
        + "<event><string key=\"concept:name\" value=\"A\"></string><string key=\"lifecycle:transition\" value=\"start\"></string></event>"
        + "<event><string key=\"concept:name\" value=\"A\"></string><string key=\"lifecycle:transition\" value=\" complete \"></string></event>"
        + "<event><string key=\"concept:name\" value=\"B\"></string><string key=\"lifecycle:transition\" value=\"schedule\"></string></event>"
        + "<event><string key=\"concept:name\" value=\"C\"></string></event>"
        + "</trace>"
        + "<trace><string key=\"concept:name\" value=\"t2\"></string>"
        + "<event><string key=\"concept:name\" value=\"A\"></string><string key=\"lifecycle:transition\" value=\"complete\"></string></event>"
        + "<event><string key=\"concept:name\" value=\"C\"></string><string key=\"lifecycle:transition\" value=\"complete\"></string></event>"
        + "</trace>"
        + "<trace><string key=\"concept:name\" value=\"t3\"></string>"
        + "<event><string key=\"concept:name\" value=\"A\"></string><string key=\"lifecycle:transition\" value=\"complete\"></string></event>"
        + "<event><string key=\"concept:name\" value=\"C\"></string><string key=\"lifecycle:transition\" value=\"complete\"></string></event>"
        + "</trace></log>";

    @Test
    public void packedFastPathsMatchRawOpenXesOnNonSelfClosingTags() throws Exception {
        Path file = Files.write(folder.newFile("bpi17-style.xes").toPath(), BPI17_STYLE_XES.getBytes(StandardCharsets.UTF_8));
        LogLoader rawLoader = new LogLoader(folder.getRoot().toPath(), false);
        LogLoader packedLoader = new LogLoader(folder.getRoot().toPath(), true);
        XLog raw = rawLoader.loadLog(file.toFile());
        XLog packed = packedLoader.loadLog(file.toFile());
        assertTrue("Expected PackedLogAccess implementation", packed instanceof PackedLogAccess);
        assertEquals(raw.size(), packed.size());
        assertEquals(raw.getExtensions().size(), packed.getExtensions().size());
        assertEquals(raw.getClassifiers().size(), packed.getClassifiers().size());

        // 1. LogReplayStatistics parity
        XEventNameClassifier classifier = new XEventNameClassifier();
        LogReplayStatistics rawStats = LogReplayStatistics.forLog(raw, classifier);
        LogReplayStatistics packedStats = LogReplayStatistics.forLog(packed, classifier);
        assertEquals(rawStats.variants(), packedStats.variants());
        assertEquals(rawStats.prefixNodeCount(), packedStats.prefixNodeCount());
        assertEquals(classSummary(rawStats.eventClasses()), classSummary(packedStats.eventClasses()));

        // 2. PreprocessingPipeline (variant_filter, matrix_filter, repair_log_filter) parity
        PreprocessingPipeline pipeline = new PreprocessingPipeline();
        try (ManagedCLIContext ctx = new ManagedCLIContext()) {
            for (String key : Arrays.asList("variant_filter", "matrix_filter", "repair_log_filter")) {
                PipelineRequest req = new PipelineRequest();
                req.experiment_id = "packed-parity-" + key;
                req.pipeline = new PipelineRequest.PipelineConfig();
                PipelineRequest.PreprocessingConfig prep = new PipelineRequest.PreprocessingConfig();
                prep.key = key;
                Map<String, Object> params = new LinkedHashMap<>();
                if ("variant_filter".equals(key)) params.put("keep_threshold_vf", 70);
                else if ("matrix_filter".equals(key)) {
                    params.put("subsequence_length_mf", 2);
                    params.put("probability_of_removal_mf", 0.15);
                } else {
                    params.put("subsequence_length_rl", 2);
                    params.put("probability_of_removal_rl", 0.15);
                }
                prep.parameters = params;
                req.pipeline.preprocessing = prep;

                XLog rawOut = pipeline.apply(ctx.plugin(), raw, req);
                XLog packedOut = pipeline.apply(ctx.plugin(), packed, req);
                assertEquals(key + " trace count", rawOut.size(), packedOut.size());
                assertEquals(key + " traces", traceSignatures(rawOut), traceSignatures(packedOut));
            }

            // 3. Full miner discovery parity (Inductive IMf/IMflc, Heuristics HM/FHM when Colt is present, Alpha Classic/Plus/Robust, Split)
            boolean hasColt;
            try {
                Class.forName("cern.colt.matrix.DoubleFactory2D");
                hasColt = true;
            } catch (ClassNotFoundException missing) {
                hasColt = false;
            }
            DiscoveryArtifactFactory factory = new DiscoveryArtifactFactory();
            List<Object[]> cases = new ArrayList<>();
            cases.add(new Object[] { new InductiveMinerDiscoverer(factory, null), "Inductive Miner - infrequent (IMf)" });
            cases.add(new Object[] { new InductiveMinerDiscoverer(factory, null), "Inductive Miner - infrequent & life cycle (IMflc)" });
            if (hasColt) {
                cases.add(new Object[] { new HeuristicsMinerDiscoverer(factory), "Heuristics Miner" });
                cases.add(new Object[] { new HeuristicsMinerDiscoverer(factory), "Flexible Heuristics Miner" });
            }
            cases.add(new Object[] { new AlphaMinerDiscoverer(factory), "Alpha" });
            cases.add(new Object[] { new AlphaMinerDiscoverer(factory), "Alpha+" });
            cases.add(new Object[] { new AlphaMinerDiscoverer(factory), "AlphaR" });
            cases.add(new Object[] { new SplitMinerDiscoverer(factory), "Split Miner" });
            for (Object[] c : cases) {
                MinerDiscoverer miner = (MinerDiscoverer) c[0];
                String variant = (String) c[1];
                PipelineRequest req = new PipelineRequest();
                req.experiment_id = "packed-disc-" + variant;
                req.pipeline = new PipelineRequest.PipelineConfig();
                req.pipeline.miner = new PipelineRequest.MinerConfig();
                req.pipeline.miner.key = miner.key();
                req.pipeline.miner.variant = variant;
                req.pipeline.miner.parameters = Collections.emptyMap();
                DiscoveryArtifact rArt = miner.discover(ctx.plugin(), raw, req);
                DiscoveryArtifact pArt = miner.discover(ctx.plugin(), packed, req);
                String rHash = new CanonicalNetOrder(rArt.getNet(), rArt.getInitialMarking(), rArt.getFinalMarkings()).semanticHash();
                String pHash = new CanonicalNetOrder(pArt.getNet(), pArt.getInitialMarking(), pArt.getFinalMarkings()).semanticHash();
                assertEquals("Miner parity for " + variant, rHash, pHash);
            }
        }
    }

    @Test
    public void variantAndMatrixFiltersReturnPackedLogSubsetViewWithFullDiscoveryAndReplayParity() throws Exception {
        Path file = Files.write(folder.newFile("subset-parity.xes").toPath(), BPI17_STYLE_XES.getBytes(StandardCharsets.UTF_8));
        XLog raw = new LogLoader(folder.getRoot().toPath(), false).loadLog(file.toFile());
        XLog packed = new LogLoader(folder.getRoot().toPath(), true).loadLog(file.toFile());
        assertTrue(packed instanceof PackedLogAccess);

        PreprocessingPipeline pipeline = new PreprocessingPipeline(16L * 1024 * 1024);
        try (ManagedCLIContext ctx = new ManagedCLIContext()) {
            PipelineRequest vfReq = new PipelineRequest();
            vfReq.experiment_id = "subset-vf";
            vfReq.pipeline = new PipelineRequest.PipelineConfig();
            vfReq.pipeline.preprocessing = new PipelineRequest.PreprocessingConfig();
            vfReq.pipeline.preprocessing.key = "variant_filter";
            vfReq.pipeline.preprocessing.parameters = Collections.<String, Object>singletonMap("keep_threshold_vf", 70);

            XLog rawVf = pipeline.applyForDiscovery(ctx.plugin(), raw, vfReq).log();
            PreprocessingPipeline.Access packedVfMiss = pipeline.applyForDiscovery(ctx.plugin(), packed, vfReq);
            PreprocessingPipeline.Access packedVfHit = pipeline.applyForDiscovery(ctx.plugin(), packed, vfReq);
            assertEquals("miss", packedVfMiss.cacheStatus());
            assertEquals("hit", packedVfHit.cacheStatus());
            assertTrue("variant_filter should return PackedLogSubsetView on miss", packedVfMiss.log() instanceof PackedLogSubsetView);
            assertTrue("variant_filter should return PackedLogSubsetView on hit", packedVfHit.log() instanceof PackedLogSubsetView);
            XLog packedVf = packedVfHit.log();
            assertEquals(rawVf.size(), packedVf.size());
            assertEquals(traceSignatures(rawVf), traceSignatures(packedVf));

            // Matrix filter also preserves PackedLogSubsetView
            PipelineRequest mfReq = new PipelineRequest();
            mfReq.experiment_id = "subset-mf";
            mfReq.pipeline = new PipelineRequest.PipelineConfig();
            mfReq.pipeline.preprocessing = new PipelineRequest.PreprocessingConfig();
            mfReq.pipeline.preprocessing.key = "matrix_filter";
            Map<String, Object> mfParams = new LinkedHashMap<>();
            mfParams.put("subsequence_length_mf", 2);
            mfParams.put("probability_of_removal_mf", 0.15);
            mfReq.pipeline.preprocessing.parameters = mfParams;
            XLog rawMf = pipeline.applyForDiscovery(ctx.plugin(), raw, mfReq).log();
            XLog packedMf = pipeline.applyForDiscovery(ctx.plugin(), packed, mfReq).log();
            assertTrue("matrix_filter should return PackedLogSubsetView", packedMf instanceof PackedLogSubsetView);
            assertEquals(traceSignatures(rawMf), traceSignatures(packedMf));

            // LogReplayStatistics parity on PackedLogSubsetView
            XEventNameClassifier classifier = new XEventNameClassifier();
            LogReplayStatistics rawStats = LogReplayStatistics.forLog(rawVf, classifier);
            LogReplayStatistics packedStats = LogReplayStatistics.forLog(packedVf, classifier);
            assertEquals(rawStats.variants(), packedStats.variants());
            assertEquals(rawStats.prefixNodeCount(), packedStats.prefixNodeCount());
            assertEquals(classSummary(rawStats.eventClasses()), classSummary(packedStats.eventClasses()));

            // Discovery parity on PackedLogSubsetView across all miners
            boolean hasColt;
            try {
                Class.forName("cern.colt.matrix.DoubleFactory2D");
                hasColt = true;
            } catch (ClassNotFoundException missing) {
                hasColt = false;
            }
            DiscoveryArtifactFactory factory = new DiscoveryArtifactFactory();
            List<Object[]> cases = new ArrayList<>();
            cases.add(new Object[] { new InductiveMinerDiscoverer(factory, null), "Inductive Miner - infrequent (IMf)" });
            cases.add(new Object[] { new InductiveMinerDiscoverer(factory, null), "Inductive Miner - infrequent & life cycle (IMflc)" });
            if (hasColt) {
                cases.add(new Object[] { new HeuristicsMinerDiscoverer(factory), "Heuristics Miner" });
                cases.add(new Object[] { new HeuristicsMinerDiscoverer(factory), "Flexible Heuristics Miner" });
            }
            cases.add(new Object[] { new AlphaMinerDiscoverer(factory), "Alpha" });
            cases.add(new Object[] { new AlphaMinerDiscoverer(factory), "Alpha+" });
            cases.add(new Object[] { new AlphaMinerDiscoverer(factory), "AlphaR" });
            cases.add(new Object[] { new SplitMinerDiscoverer(factory), "Split Miner" });
            for (Object[] c : cases) {
                MinerDiscoverer miner = (MinerDiscoverer) c[0];
                String variant = (String) c[1];
                PipelineRequest req = new PipelineRequest();
                req.experiment_id = "subset-disc-" + variant;
                req.pipeline = new PipelineRequest.PipelineConfig();
                req.pipeline.miner = new PipelineRequest.MinerConfig();
                req.pipeline.miner.key = miner.key();
                req.pipeline.miner.variant = variant;
                req.pipeline.miner.parameters = Collections.emptyMap();
                DiscoveryArtifact rArt = miner.discover(ctx.plugin(), rawVf, req);
                DiscoveryArtifact pArt = miner.discover(ctx.plugin(), packedVf, req);
                String rHash = new CanonicalNetOrder(rArt.getNet(), rArt.getInitialMarking(), rArt.getFinalMarkings()).semanticHash();
                String pHash = new CanonicalNetOrder(pArt.getNet(), pArt.getInitialMarking(), pArt.getFinalMarkings()).semanticHash();
                assertEquals("Subset discovery parity for " + variant, rHash, pHash);
            }
        }
    }

    private static List<String> classSummary(org.deckfour.xes.classification.XEventClasses classes) {
        List<String> out = new ArrayList<>();
        for (XEventClass c : classes.getClasses()) {
            out.add(c.getIndex() + ":" + c.getId() + ":" + c.size());
        }
        return out;
    }

    private static List<List<String>> traceSignatures(XLog log) {
        List<List<String>> result = new ArrayList<>();
        for (org.deckfour.xes.model.XTrace trace : log) {
            List<String> events = new ArrayList<>();
            for (org.deckfour.xes.model.XEvent event : trace) {
                Object name = event.getAttributes().get("concept:name");
                Object lc = event.getAttributes().get("lifecycle:transition");
                events.add((name == null ? "" : name.toString()) + "|" + (lc == null ? "" : lc.toString()));
            }
            result.add(events);
        }
        return result;
    }
}
