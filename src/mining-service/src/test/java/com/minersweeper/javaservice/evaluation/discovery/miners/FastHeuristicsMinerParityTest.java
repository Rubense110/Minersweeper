package com.minersweeper.javaservice.evaluation.discovery.miners;

import com.minersweeper.javaservice.evaluation.ManagedCLIContext;
import com.minersweeper.javaservice.evaluation.io.LogLoader;
import com.minersweeper.javaservice.evaluation.io.PackedLogAccess;
import com.minersweeper.javaservice.evaluation.reproducibility.CanonicalNetOrder;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Random;
import org.deckfour.xes.classification.XEventClass;
import org.deckfour.xes.classification.XEventClasses;
import org.deckfour.xes.classification.XEventNameClassifier;
import org.deckfour.xes.factory.XFactory;
import org.deckfour.xes.factory.XFactoryRegistry;
import org.deckfour.xes.info.XLogInfoFactory;
import org.deckfour.xes.model.XEvent;
import org.deckfour.xes.model.XLog;
import org.deckfour.xes.model.XTrace;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;
import org.processmining.framework.plugin.PluginContext;
import org.processmining.models.graphbased.directed.petrinet.Petrinet;
import org.processmining.models.heuristics.HeuristicsNet;
import org.processmining.models.heuristics.impl.ActivitiesMappingStructures;
import org.processmining.models.heuristics.impl.HeuristicsNetImpl;
import org.processmining.models.heuristics.impl.HNSet;
import org.processmining.models.heuristics.impl.HNSubSet;
import org.processmining.models.semantics.petrinet.Marking;
import org.processmining.plugins.heuristicsnet.miner.heuristics.converter.HeuristicsNetToPetriNetConverter;
import org.processmining.plugins.heuristicsnet.miner.heuristics.miner.FlexibleHeuristicsMinerPlugin;
import org.processmining.plugins.heuristicsnet.miner.heuristics.miner.HeuristicsMiner;
import org.processmining.plugins.heuristicsnet.miner.heuristics.miner.fitness.ImprovedContinuousSemantics;
import org.processmining.plugins.heuristicsnet.miner.heuristics.miner.settings.HeuristicsMinerSettings;

public class FastHeuristicsMinerParityTest {
    private static boolean hasColt() {
        try {
            Class.forName("cern.colt.matrix.DoubleFactory2D");
            return true;
        } catch (Throwable missing) {
            return false;
        }
    }

    @Test
    public void preservesSeededReplayForOverlappingInputGroups() throws Exception {
        Assume.assumeTrue("Colt runtime jar required for replay", hasColt());
        XEventNameClassifier classifier = new XEventNameClassifier();
        for (int seed = 0; seed < 12; seed++) {
            XLog log = randomLog(seed, 80, 7, 25, true);
            VariantLogView view = VariantLogView.build(log, classifier);
            HeuristicsNet net = new HeuristicsNetImpl(new ActivitiesMappingStructures(view.eventClasses));
            int n = view.eventClasses.size();
            Random rng = new Random(seed);
            for (int a = 0; a < n; a++) {
                HNSet in = new HNSet(), out = new HNSet();
                for (int j = 0; j < n; j++) {
                    if (a != 0) in.add(choiceOf(j, rng.nextInt(n)));
                    if (a != n - 1) out.add(choiceOf(j, rng.nextInt(n)));
                }
                net.setInputSet(a, in);
                net.setOutputSet(a, out);
            }
            net.setStartActivities(choiceOf(0, 0));
            net.setEndActivities(choiceOf(n - 1, n - 1));
            new ImprovedContinuousSemantics(XLogInfoFactory.createLogInfo(log, classifier))
                .calculate(new HeuristicsNet[] {net});
            int[] firing = net.getActivitiesActualFiring().clone();
            double fitness = net.getFitness();
            // Colt is a runtime-only dependency.
            java.lang.reflect.Method arcs = HeuristicsNet.class.getMethod("getArcUsage");
            Object usage = arcs.invoke(net);
            java.lang.reflect.Method array = usage.getClass().getMethod("toArray");
            double[][] expected = (double[][]) array.invoke(usage);
            new FastImprovedContinuousSemantics(net, n).calculate(view);
            Assert.assertArrayEquals(firing, net.getActivitiesActualFiring());
            Assert.assertEquals("fitness seed " + seed, fitness, net.getFitness(), 0);
            double[][] actual = (double[][]) array.invoke(arcs.invoke(net));
            for (int i = 0; i < n; i++) Assert.assertArrayEquals("arc seed " + seed, expected[i], actual[i], 0);
        }
    }

    @Test
    public void rejectsClassicConversionAboveVertexLimitBeforeExpandingAlternatives() {
        Assume.assumeTrue("Colt runtime jar required for HeuristicsNetImpl", hasColt());
        XEventClasses classes = new XEventClasses(new XEventNameClassifier());
        for (int i = 0; i < 16; i++) classes.register("activity-" + i);
        classes.harmonizeIndices();
        HeuristicsNet net = new HeuristicsNetImpl(new ActivitiesMappingStructures(classes));
        for (int i = 0; i < 16; i++) {
            net.setInputSet(i, new HNSet());
            net.setOutputSet(i, new HNSet());
        }
        HNSet alternatives = new HNSet();
        for (int i = 2; i <= 14; i++) alternatives.add(choiceOf(1, i));
        net.setInputSet(0, alternatives);
        HeuristicsMinerDiscoverer.checkClassicConversionSize(net); // 2^13 + 48 vertices
        alternatives.add(choiceOf(1, 15));
        try {
            HeuristicsMinerDiscoverer.checkClassicConversionSize(net); // 2^14 + 48 vertices
            Assert.fail("Expected preflight conversion size limit");
        } catch (IllegalStateException limit) {
            Assert.assertTrue(limit.getMessage().startsWith("HEURISTICS_CONVERSION_SIZE_LIMIT"));
        }
    }

    private static HNSubSet choiceOf(int first, int second) {
        HNSubSet choice = new HNSubSet();
        choice.add(first);
        choice.add(second);
        return choice;
    }

    private static XLog randomLog(long seed, int traces, int alphabet, int maxLen, boolean withRepeatedVariants) {
        Random rnd = new Random(seed);
        XFactory factory = XFactoryRegistry.instance().currentDefault();
        XLog log = factory.createLog();
        log.getClassifiers().add(new XEventNameClassifier());
        String[] acts = new String[alphabet];
        for (int i = 0; i < alphabet; i++) {
            acts[i] = "Act_" + (char) ('A' + i);
        }
        int uniquePool = withRepeatedVariants ? Math.max(4, traces / 5) : traces;
        String[][] pool = new String[uniquePool][];
        for (int v = 0; v < uniquePool; v++) {
            int len = 1 + rnd.nextInt(maxLen);
            pool[v] = new String[len];
            for (int e = 0; e < len; e++) {
                // Inject occasional L1L and L2L loops
                if (e > 0 && rnd.nextInt(7) == 0) {
                    pool[v][e] = pool[v][e - 1];
                } else if (e > 1 && rnd.nextInt(7) == 0) {
                    pool[v][e] = pool[v][e - 2];
                } else {
                    pool[v][e] = acts[rnd.nextInt(alphabet)];
                }
            }
        }
        for (int t = 0; t < traces; t++) {
            String[] seq = pool[withRepeatedVariants ? rnd.nextInt(uniquePool) : t];
            XTrace trace = factory.createTrace();
            trace.getAttributes().put("concept:name", factory.createAttributeLiteral("concept:name", "case_" + t, null));
            for (String act : seq) {
                XEvent ev = factory.createEvent();
                ev.getAttributes().put("concept:name", factory.createAttributeLiteral("concept:name", act, null));
                trace.add(ev);
            }
            log.add(trace);
        }
        return log;
    }

    @Test
    public void matchesStandardAndFlexibleHeuristicsAcrossRandomLogsAndSettings() throws Exception {
        Assume.assumeTrue("Colt runtime jar required for HeuristicsMiner parity test", hasColt());
        try (ManagedCLIContext managed = new ManagedCLIContext()) {
            PluginContext ctx = managed.plugin();
            long[] seeds = new long[] { 101L, 202L, 303L, 404L, 505L, 606L };
            for (long seed : seeds) {
                XLog log = randomLog(seed, 80, 7, 10, true);
                Random paramRnd = new Random(seed ^ 0x9E3779B97F4A7C15L);
                for (int cfg = 0; cfg < 4; cfg++) {
                    HeuristicsMinerSettings settings = new HeuristicsMinerSettings();
                    settings.setClassifier(new XEventNameClassifier());
                    settings.setRelativeToBestThreshold(0.05 + paramRnd.nextDouble() * 0.3);
                    settings.setPositiveObservationThreshold(1 + paramRnd.nextInt(4));
                    settings.setDependencyThreshold(0.4 + paramRnd.nextDouble() * 0.55);
                    settings.setL1lThreshold(0.5 + paramRnd.nextDouble() * 0.45);
                    settings.setL2lThreshold(0.5 + paramRnd.nextDouble() * 0.45);
                    settings.setLongDistanceThreshold(0.5 + paramRnd.nextDouble() * 0.45);
                    settings.setDependencyDivisor(1 + paramRnd.nextInt(2));
                    settings.setAndThreshold(0.05 + paramRnd.nextDouble() * 0.3);
                    settings.setUseAllConnectedHeuristics(paramRnd.nextBoolean());
                    settings.setUseLongDistanceDependency(paramRnd.nextBoolean());
                    settings.setCheckBestAgainstL2L(paramRnd.nextBoolean());

                    for (boolean flexible : new boolean[] { false, true }) {
                        HeuristicsNet expectedHn = flexible
                            ? FlexibleHeuristicsMinerPlugin.run(ctx, log, settings)
                            : new HeuristicsMiner(ctx, log, settings).mine();
                        Object[] expectedConv = HeuristicsNetToPetriNetConverter.converter(ctx, expectedHn);
                        Petrinet expectedNet = (Petrinet) expectedConv[0];
                        Marking expectedInit = (Marking) expectedConv[1];
                        HeuristicsFinalMarkingPolicy.Result expectedFin =
                            new HeuristicsFinalMarkingPolicy().choose(expectedNet, expectedInit, log);
                        String expectedHash = new CanonicalNetOrder(expectedNet, expectedInit, expectedFin.finalMarkings).semanticHash();

                        HeuristicsNet actualMined = FastHeuristicsMiner.run(ctx, log, settings, flexible);
                        Object[] actualConv = HeuristicsNetToPetriNetConverter.converter(ctx, actualMined);
                        Petrinet actualNet = (Petrinet) actualConv[0];
                        Marking actualInit = (Marking) actualConv[1];
                        HeuristicsFinalMarkingPolicy.Result actualFin =
                            new HeuristicsFinalMarkingPolicy().choose(actualNet, actualInit, log);
                        String actualHash = new CanonicalNetOrder(actualNet, actualInit, actualFin.finalMarkings).semanticHash();

                        Assert.assertEquals(
                            "Mismatch for seed=" + seed + " cfg=" + cfg + " flexible=" + flexible,
                            expectedHash,
                            actualHash
                        );
                    }
                }
            }
        }
    }

    @Test
    public void handlesEmptyTracesAndSingleActivityLogs() throws Exception {
        Assume.assumeTrue("Colt runtime jar required for HeuristicsMiner parity test", hasColt());
        try (ManagedCLIContext managed = new ManagedCLIContext()) {
            PluginContext ctx = managed.plugin();
            XFactory factory = XFactoryRegistry.instance().currentDefault();
            XLog log = factory.createLog();
            log.getClassifiers().add(new XEventNameClassifier());
            // Empty trace + single-event traces
            log.add(factory.createTrace());
            for (int i = 0; i < 5; i++) {
                XTrace t = factory.createTrace();
                XEvent e = factory.createEvent();
                e.getAttributes().put("concept:name", factory.createAttributeLiteral("concept:name", "ONLY", null));
                t.add(e);
                log.add(t);
            }
            HeuristicsMinerSettings settings = new HeuristicsMinerSettings();
            settings.setClassifier(new XEventNameClassifier());
            for (boolean flexible : new boolean[] { false, true }) {
                HeuristicsNet expectedHn = flexible
                    ? FlexibleHeuristicsMinerPlugin.run(ctx, log, settings)
                    : new HeuristicsMiner(ctx, log, settings).mine();
                Object[] expectedConv = HeuristicsNetToPetriNetConverter.converter(ctx, expectedHn);
                Petrinet expectedNet = (Petrinet) expectedConv[0];
                Marking expectedInit = (Marking) expectedConv[1];
                HeuristicsFinalMarkingPolicy.Result expectedFin =
                    new HeuristicsFinalMarkingPolicy().choose(expectedNet, expectedInit, log);
                String expectedHash = new CanonicalNetOrder(
                    expectedNet, expectedInit, expectedFin.finalMarkings
                ).semanticHash();

                HeuristicsNet actualMined = FastHeuristicsMiner.run(ctx, log, settings, flexible);
                Object[] actualConv = HeuristicsNetToPetriNetConverter.converter(ctx, actualMined);
                Petrinet actualNet = (Petrinet) actualConv[0];
                Marking actualInit = (Marking) actualConv[1];
                HeuristicsFinalMarkingPolicy.Result actualFin =
                    new HeuristicsFinalMarkingPolicy().choose(actualNet, actualInit, log);
                String actualHash = new CanonicalNetOrder(
                    actualNet, actualInit, actualFin.finalMarkings
                ).semanticHash();
                Assert.assertEquals(expectedHash, actualHash);
            }
        }
    }

    @Test
    public void packedVariantLogViewMatchesUnpackedWithMissingAndEmptyActivityNames() throws Exception {
        String[] cases = new String[] {
            "<log><trace><event/><event><string key='concept:name' value='A'/></event><event/></trace>"
                + "<trace><event><string key='concept:name' value='B'/></event></trace></log>",
            "<log><trace><event/><event><string key='concept:name' value=''/></event><event/></trace>"
                + "<trace><event><string key='concept:name' value='A'/></event></trace></log>",
            "<log><trace><event><string key='concept:name' value=''/></event><event/>"
                + "<event><string key='concept:name' value=''/></event></trace>"
                + "<trace><event><string key='concept:name' value='A'/></event></trace></log>"
        };
        int[] expectedEmptySizes = new int[] { 2, 3, 3 };
        XEventNameClassifier classifier = new XEventNameClassifier();
        for (int i = 0; i < cases.length; i++) {
            File file = Files.createTempFile("packed-variant-" + i + "-", ".xes").toFile();
            try {
                Files.write(file.toPath(), cases[i].getBytes(StandardCharsets.UTF_8));
                XLog unpacked = new LogLoader(null, false).loadLog(file);
                XLog packed = new LogLoader(null, true).loadLog(file);
                Assert.assertFalse(unpacked instanceof PackedLogAccess);
                Assert.assertTrue(packed instanceof PackedLogAccess);

                VariantLogView expected = VariantLogView.build(unpacked, classifier);
                VariantLogView actual = VariantLogView.build(packed, classifier);

                Assert.assertEquals("totalEvents case " + i, expected.totalEvents, actual.totalEvents);
                Assert.assertArrayEquals("traceVariants case " + i, expected.traceVariants, actual.traceVariants);
                Assert.assertArrayEquals("variantCounts case " + i, expected.variantCounts, actual.variantCounts);
                Assert.assertEquals("variant count case " + i, expected.variantSequences.length, actual.variantSequences.length);
                for (int v = 0; v < expected.variantSequences.length; v++) {
                    Assert.assertArrayEquals("variant " + v + " case " + i,
                        expected.variantSequences[v], actual.variantSequences[v]);
                }
                Assert.assertEquals("class count case " + i, expected.eventClasses.size(), actual.eventClasses.size());
                for (XEventClass ec : expected.eventClasses.getClasses()) {
                    XEventClass actualEc = actual.eventClasses.getByIdentity(ec.getId());
                    Assert.assertNotNull(actualEc);
                    Assert.assertEquals("size for '" + ec.getId() + "' case " + i, ec.size(), actualEc.size());
                    Assert.assertEquals("index for '" + ec.getId() + "' case " + i, ec.getIndex(), actualEc.getIndex());
                }
                Assert.assertEquals("empty class size case " + i,
                    expectedEmptySizes[i], actual.eventClasses.getByIdentity("").size());
            } finally {
                file.delete();
            }
        }
    }

    @Test
    public void matchesHeuristicsMinerAbove64ActivitiesFallback() throws Exception {
        Assume.assumeTrue("Colt runtime jar required for HeuristicsMiner parity test", hasColt());
        XFactory factory = XFactoryRegistry.instance().currentDefault();
        XLog log = factory.createLog();
        log.getClassifiers().add(new XEventNameClassifier());
        // 66 distinct activities arranged in 11 disjoint chains of 6 activities (repeated 3x each)
        // so numEvents > Long.SIZE (64) exercises the ImprovedContinuousSemantics fallback cleanly.
        for (int chain = 0; chain < 11; chain++) {
            for (int rep = 0; rep < 3; rep++) {
                XTrace trace = factory.createTrace();
                trace.getAttributes().put("concept:name",
                    factory.createAttributeLiteral("concept:name", "c_" + chain + "_" + rep, null));
                for (int step = 0; step < 6; step++) {
                    XEvent ev = factory.createEvent();
                    String name = String.format("Act_%02d", chain * 6 + step);
                    ev.getAttributes().put("concept:name", factory.createAttributeLiteral("concept:name", name, null));
                    trace.add(ev);
                }
                log.add(trace);
            }
        }

        try (ManagedCLIContext managed = new ManagedCLIContext()) {
            PluginContext ctx = managed.plugin();
            HeuristicsMinerSettings settings = new HeuristicsMinerSettings();
            settings.setClassifier(new XEventNameClassifier());
            for (boolean flexible : new boolean[] { false, true }) {
                HeuristicsNet expectedHn = flexible
                    ? FlexibleHeuristicsMinerPlugin.run(ctx, log, settings)
                    : new HeuristicsMiner(ctx, log, settings).mine();
                HeuristicsNet actualHn = FastHeuristicsMiner.run(ctx, log, settings, flexible);

                Assert.assertEquals("fitness flexible=" + flexible, expectedHn.getFitness(), actualHn.getFitness(), 0.0);
                Assert.assertArrayEquals("firing flexible=" + flexible,
                    expectedHn.getActivitiesActualFiring(), actualHn.getActivitiesActualFiring());

                Object[] expectedConv = HeuristicsNetToPetriNetConverter.converter(ctx, expectedHn);
                Petrinet expectedNet = (Petrinet) expectedConv[0];
                Marking expectedInit = (Marking) expectedConv[1];
                HeuristicsFinalMarkingPolicy.Result expectedFin =
                    new HeuristicsFinalMarkingPolicy().choose(expectedNet, expectedInit, log);
                String expectedHash = new CanonicalNetOrder(
                    expectedNet, expectedInit, expectedFin.finalMarkings
                ).semanticHash();

                Object[] actualConv = HeuristicsNetToPetriNetConverter.converter(ctx, actualHn);
                Petrinet actualNet = (Petrinet) actualConv[0];
                Marking actualInit = (Marking) actualConv[1];
                HeuristicsFinalMarkingPolicy.Result actualFin =
                    new HeuristicsFinalMarkingPolicy().choose(actualNet, actualInit, log);
                String actualHash = new CanonicalNetOrder(
                    actualNet, actualInit, actualFin.finalMarkings
                ).semanticHash();
                Assert.assertEquals("semantic hash flexible=" + flexible, expectedHash, actualHash);
            }
        }
    }

    @Test
    public void preservesSeededReplayWhenOverlappingAndOrGroupsCollapseToCountZero() throws Exception {
        Assume.assumeTrue("Colt runtime jar required for replay", hasColt());
        XFactory factory = XFactoryRegistry.instance().currentDefault();
        XLog log = factory.createLog();
        XEventNameClassifier classifier = new XEventNameClassifier();
        log.getClassifiers().add(classifier);
        String[][] sequences = new String[][] {
            {"A", "B", "C", "D"},
            {"A", "B", "C", "D"},
            {"A", "B", "D"},
            {"B", "C", "D"}
        };
        for (int t = 0; t < sequences.length; t++) {
            XTrace trace = factory.createTrace();
            trace.getAttributes().put("concept:name", factory.createAttributeLiteral("concept:name", "t" + t, null));
            for (String act : sequences[t]) {
                XEvent ev = factory.createEvent();
                ev.getAttributes().put("concept:name", factory.createAttributeLiteral("concept:name", act, null));
                trace.add(ev);
            }
            log.add(trace);
        }

        VariantLogView view = VariantLogView.build(log, classifier);
        HeuristicsNet net = new HeuristicsNetImpl(new ActivitiesMappingStructures(view.eventClasses));
        int n = view.eventClasses.size();
        Assert.assertEquals(4, n);
        // Indices after harmonizeIndices: 0=A, 1=B, 2=C, 3=D.
        // A, B, C each output to D; D has overlapping AND-of-OR input groups {{0,1}, {0,2}, {1,2}}.
        // Choosing any member of {0,1} excludes all of {0,1,2}, leaving {1,2} (or {0,2}) with live == 0 -> count == 0.
        HNSet outToD = new HNSet();
        HNSubSet dOnly = new HNSubSet();
        dOnly.add(3);
        outToD.add(dOnly);
        for (int a = 0; a < 3; a++) {
            net.setInputSet(a, new HNSet());
            net.setOutputSet(a, outToD);
        }
        HNSet dInputs = new HNSet();
        dInputs.add(choiceOf(0, 1));
        dInputs.add(choiceOf(0, 2));
        dInputs.add(choiceOf(1, 2));
        net.setInputSet(3, dInputs);
        net.setOutputSet(3, new HNSet());
        net.setStartActivities(choiceOf(0, 0));
        net.setEndActivities(choiceOf(3, 3));

        new ImprovedContinuousSemantics(XLogInfoFactory.createLogInfo(log, classifier))
            .calculate(new HeuristicsNet[] {net});
        int[] expectedFiring = net.getActivitiesActualFiring().clone();
        double expectedFitness = net.getFitness();
        java.lang.reflect.Method arcs = HeuristicsNet.class.getMethod("getArcUsage");
        Object usage = arcs.invoke(net);
        java.lang.reflect.Method array = usage.getClass().getMethod("toArray");
        double[][] expectedArcs = (double[][]) array.invoke(usage);

        new FastImprovedContinuousSemantics(net, n).calculate(view);
        Assert.assertArrayEquals(expectedFiring, net.getActivitiesActualFiring());
        Assert.assertEquals(expectedFitness, net.getFitness(), 0.0);
        double[][] actualArcs = (double[][]) array.invoke(arcs.invoke(net));
        for (int i = 0; i < n; i++) {
            Assert.assertArrayEquals("arc row " + i, expectedArcs[i], actualArcs[i], 0.0);
        }
    }
}
