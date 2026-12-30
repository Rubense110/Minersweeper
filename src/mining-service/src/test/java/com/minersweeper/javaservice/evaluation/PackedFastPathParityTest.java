package com.minersweeper.javaservice.evaluation;

import com.minersweeper.javaservice.evaluation.conformance.LogReplayStatistics;
import com.minersweeper.javaservice.evaluation.discovery.DiscoveryArtifact;
import com.minersweeper.javaservice.evaluation.discovery.DiscoveryArtifactFactory;
import com.minersweeper.javaservice.evaluation.discovery.MinerDiscoverer;
import com.minersweeper.javaservice.evaluation.discovery.miners.AlphaMinerDiscoverer;
import com.minersweeper.javaservice.evaluation.discovery.miners.HeuristicsMinerDiscoverer;
import com.minersweeper.javaservice.evaluation.discovery.miners.InductiveMinerDiscoverer;
import com.minersweeper.javaservice.evaluation.discovery.miners.SplitMinerDiscoverer;
import com.minersweeper.javaservice.evaluation.io.LogLoader;
import com.minersweeper.javaservice.evaluation.io.PackedLogAccess;
import com.minersweeper.javaservice.evaluation.io.PackedLogSubsetView;
import com.minersweeper.javaservice.evaluation.preprocessing.PreprocessingPipeline;
import com.minersweeper.javaservice.evaluation.reproducibility.CanonicalNetOrder;
import com.minersweeper.javaservice.api.dto.PipelineRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.deckfour.xes.classification.XEventClass;
import org.deckfour.xes.classification.XEventNameClassifier;
import org.deckfour.xes.model.XLog;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import static org.junit.Assert.*;

/** Verifies exact parity across PackedLogAccess zero-wrapper fast paths and non-self-closing XES tags. */
public class PackedFastPathParityTest {
    @Rule public TemporaryFolder folder = new TemporaryFolder();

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
