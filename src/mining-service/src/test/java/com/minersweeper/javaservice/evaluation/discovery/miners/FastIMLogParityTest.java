package com.minersweeper.javaservice.evaluation.discovery.miners;

import com.minersweeper.javaservice.evaluation.io.LogLoader;
import com.minersweeper.javaservice.evaluation.io.PackedLogAccess;
import com.minersweeper.javaservice.evaluation.reproducibility.CanonicalNetOrder;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.deckfour.xes.classification.XEventClassifier;
import org.deckfour.xes.classification.XEventNameClassifier;
import org.deckfour.xes.extension.std.XConceptExtension;
import org.deckfour.xes.extension.std.XLifecycleExtension;
import org.deckfour.xes.factory.XFactory;
import org.deckfour.xes.factory.XFactoryRegistry;
import org.deckfour.xes.model.XEvent;
import org.deckfour.xes.model.XLog;
import org.deckfour.xes.model.XTrace;
import org.junit.Assert;
import org.junit.Test;
import org.processmining.acceptingpetrinet.models.AcceptingPetriNet;
import org.processmining.framework.packages.PackageManager.Canceller;
import org.processmining.plugins.InductiveMiner.mining.logs.LifeCycleClassifier;
import org.processmining.plugins.InductiveMiner.mining.logs.XLifeCycleClassifier;
import org.processmining.plugins.inductiveminer2.helperclasses.IntDfg;
import org.processmining.plugins.inductiveminer2.helperclasses.graphs.IntGraph;
import org.processmining.plugins.inductiveminer2.loginfo.IMLog2IMLogInfoLifeCycle;
import org.processmining.plugins.inductiveminer2.loginfo.IMLog2IMLogInfoPartialTraces;
import org.processmining.plugins.inductiveminer2.loginfo.IMLogInfo;
import org.processmining.plugins.inductiveminer2.logs.IMLog;
import org.processmining.plugins.inductiveminer2.logs.IMEventIterator;
import org.processmining.plugins.inductiveminer2.logs.IMTrace;
import org.processmining.plugins.inductiveminer2.logs.IMLogImpl;
import org.processmining.plugins.inductiveminer2.logs.IMLogImplPartialTraces;
import org.processmining.plugins.inductiveminer2.mining.MiningParametersAbstract;
import org.processmining.plugins.inductiveminer2.plugins.InductiveMinerPlugin;
import org.processmining.plugins.inductiveminer2.variants.MiningParametersIM;
import org.processmining.plugins.inductiveminer2.variants.MiningParametersIMInfrequent;
import org.processmining.plugins.inductiveminer2.variants.MiningParametersIMInfrequentLifeCycle;
import org.processmining.plugins.inductiveminer2.variants.MiningParametersIMInfrequentPartialTraces;
import org.processmining.plugins.inductiveminer2.variants.MiningParametersIMInfrequentPartialTracesAli;
import org.processmining.plugins.inductiveminer2.variants.MiningParametersIMLifeCycle;
import org.processmining.plugins.inductiveminer2.variants.MiningParametersIMPartialTraces;

public class FastIMLogParityTest {
    private static final Canceller NEVER_CANCELLED = new Canceller() {
        @Override public boolean isCancelled() { return false; }
    };

    static XLog randomLog(long seed, int traces, int alphabet, boolean partialFlags, boolean startComplete) {
        Random rng = new Random(seed);
        XFactory factory = XFactoryRegistry.instance().currentDefault();
        XConceptExtension xc = XConceptExtension.instance();
        XLifecycleExtension xl = XLifecycleExtension.instance();
        XLog log = factory.createLog();
        log.getClassifiers().add(new XEventNameClassifier());
        for (int t = 0; t < traces; t++) {
            XTrace trace = factory.createTrace();
            xc.assignName(trace, "c" + t);
            if (partialFlags) {
                trace.getAttributes().put("startReliable", factory.createAttributeBoolean("startReliable", rng.nextBoolean(), null));
                trace.getAttributes().put("endReliable", factory.createAttributeBoolean("endReliable", rng.nextBoolean(), null));
            }
            int len = 1 + rng.nextInt(12);
            for (int e = 0; e < len; e++) {
                String act = "A" + rng.nextInt(alphabet);
                if (startComplete && rng.nextInt(3) == 0) {
                    XEvent st = factory.createEvent();
                    xc.assignName(st, act);
                    xl.assignTransition(st, "start");
                    trace.add(st);
                }
                XEvent co = factory.createEvent();
                xc.assignName(co, act);
                xl.assignTransition(co, "complete");
                trace.add(co);
            }
            log.add(trace);
        }
        return log;
    }

    static String semanticHash(AcceptingPetriNet apn) {
        return new CanonicalNetOrder(
            apn.getNet(), apn.getInitialMarking(), new ArrayList<>(apn.getFinalMarkings())
        ).semanticHash();
    }

    @Test
    public void mismatchedLogTypeFallsBackToUpstreamSummary() {
        XEventClassifier classifier = new XEventNameClassifier();
        FastIMLog log = new FastIMLog(randomLog(21, 3, 2, false, false), classifier, new LifeCycleClassifier());
        boolean[] called = {false};

        FastIMLogInfo.withFallback(value -> {
            Assert.assertSame(log, value);
            called[0] = true;
            return null;
        }, true).createLogInfo(log);

        Assert.assertTrue(called[0]);
    }

    @Test
    public void emptyPartialTracesFollowUpstreamReliabilityRules() {
        XFactory factory = XFactoryRegistry.instance().currentDefault();
        XEventClassifier classifier = new XEventNameClassifier();
        XLifeCycleClassifier lifecycle = new LifeCycleClassifier();
        IMLog2IMLogInfoPartialTraces reference = new IMLog2IMLogInfoPartialTraces();
        for (boolean start : new boolean[]{false, true}) {
            for (boolean end : new boolean[]{false, true}) {
                XLog source = factory.createLog();
                XTrace trace = factory.createTrace();
                trace.getAttributes().put("startReliable", factory.createAttributeBoolean("startReliable", start, null));
                trace.getAttributes().put("endReliable", factory.createAttributeBoolean("endReliable", end, null));
                source.add(trace);
                IMLogInfo expected = reference.createLogInfo(new IMLogImplPartialTraces(source, classifier, lifecycle));
                IMLogInfo actual = FastIMLogInfo.withFallback(reference, true)
                    .createLogInfo(new FastIMLogPartialTraces(source, classifier, lifecycle));
                Assert.assertEquals(expected.getNumberOfTraces(), actual.getNumberOfTraces());
                Assert.assertEquals(expected.getNumberOfEvents(), actual.getNumberOfEvents());
                Assert.assertEquals(expected.getDfg().getNumberOfEmptyTraces(), actual.getDfg().getNumberOfEmptyTraces());
            }
        }
    }

    @Test
    public void splitRemoveEventCloneAndRemoveTraceMatchUpstream() {
        XLog source = randomLog(22, 3, 3, false, false);
        while (source.get(0).size() < 3) source.get(0).add(source.get(0).get(0));
        XEventClassifier classifier = new XEventNameClassifier();
        XLifeCycleClassifier lifecycle = new LifeCycleClassifier();
        IMLog reference = new IMLogImpl(source, classifier, lifecycle);
        IMLog candidate = new FastIMLog(source, classifier, lifecycle);
        int referencePrefix = reference.splitTrace(0, 2);
        int candidatePrefix = candidate.splitTrace(0, 2);
        reference.removeEvent(referencePrefix, 1);
        candidate.removeEvent(candidatePrefix, 1);
        Assert.assertEquals(traces(reference), traces(candidate));

        IMLog referenceCopy = reference.clone();
        IMLog candidateCopy = candidate.clone();
        referenceCopy.removeTrace(referencePrefix);
        candidateCopy.removeTrace(candidatePrefix);
        Assert.assertEquals(traces(referenceCopy), traces(candidateCopy));
        Assert.assertEquals(traces(reference), traces(candidate));
    }

    @Test
    public void sparseClonePreservesLiveTraceIdsAndCopyOnWrite() {
        XLog source = randomLog(23, 9, 4, false, false);
        while (source.get(8).size() < 5) source.get(8).add(source.get(8).get(0));
        FastIMLog parent = new FastIMLog(source, new XEventNameClassifier(), new LifeCycleClassifier());
        int removedPrefix = parent.splitTrace(0, 1);
        int livePrefix = parent.splitTrace(8, 2);
        parent.removeTrace(removedPrefix);
        for (int i = 0; i < 8; i++) parent.removeTrace(i);

        FastIMLog clone = parent.clone();
        Assert.assertEquals(traces(parent), traces(clone));
        Assert.assertEquals(livePrefix, clone.iterator().next().getTraceIndex());
        clone.removeTrace(removedPrefix);
        List<List<Integer>> original = traces(parent);
        clone.removeEvent(8, 1);
        clone.removeTrace(livePrefix);
        Assert.assertEquals(1, clone.size());
        Assert.assertEquals(removedPrefix - 2, clone.splitTrace(8, 1));
        Assert.assertEquals(original, traces(parent));
    }

    @Test
    public void directLifecycleSummaryMatchesOverlappingAndUnmatchedEvents() {
        XFactory factory = XFactoryRegistry.instance().currentDefault();
        Random random = new Random(7914L);
        String[] transitions = {"start", "complete", "suspend"};
        for (int trial = 0; trial < 25; trial++) {
            XLog source = factory.createLog();
            for (int t = 0; t < 12; t++) {
                XTrace trace = factory.createTrace();
                int length = random.nextInt(50);
                for (int i = 0; i < length; i++) {
                    XEvent event = factory.createEvent();
                    XConceptExtension.instance().assignName(event, "A" + random.nextInt(7));
                    String transition = (t & 1) == 0 ? "complete" : transitions[random.nextInt(transitions.length)];
                    XLifecycleExtension.instance().assignTransition(event, transition);
                    trace.add(event);
                }
                source.add(trace);
            }
            assertLifecycleSummary(source);
        }
    }

    static XLog lifecycleCases() {
        XFactory factory = XFactoryRegistry.instance().currentDefault();
        XLog log = factory.createLog();
        for (String sequence : new String[]{"", "A:start", "A:complete", "B:schedule",
                "A:start A:start A:complete A:complete",
                "A:start B:start A:complete B:complete",
                "A:schedule A:start A:suspend B:withdraw A:resume A:complete B:complete",
                "A:start B:start C:start B:complete C:complete A:complete C:start C:complete",
                "C:complete A:start B:ate_abort C:complete B:complete A:complete"}) {
            XTrace trace = factory.createTrace();
            for (String token : sequence.split(" ")) {
                if (token.isEmpty()) continue;
                XEvent event = factory.createEvent();
                XConceptExtension.instance().assignName(event, token.substring(0, 1));
                XLifecycleExtension.instance().assignTransition(event, token.substring(2));
                trace.add(event);
            }
            log.add(trace);
        }
        return log;
    }

    public static void assertLifecycleSummary(XLog source) {
        XEventClassifier classifier = new XEventNameClassifier();
        XLifeCycleClassifier lifecycle = new LifeCycleClassifier();
        IMLog2IMLogInfoLifeCycle reference = new IMLog2IMLogInfoLifeCycle();
        IMLog baseline = new IMLogImpl(source, classifier, lifecycle);
        IMLog fast = new FastIMLog(source, classifier, lifecycle);
        java.util.Iterator<IMTrace> traces = fast.iterator();
        for (IMTrace trace : baseline) {
            IMEventIterator left = trace.iterator(), right = traces.next().iterator();
            while (left.hasNext()) {
                left.nextFast();
                right.nextFast();
                Assert.assertEquals(left.getLifeCycleTransition(), right.getLifeCycleTransition());
            }
            Assert.assertFalse(right.hasNext());
        }
        IMLogInfo expected = reference.createLogInfo(baseline);
        IMLogInfo actual = FastIMLogInfo.withLifecycleFallback(reference).createLogInfo(fast);
        Assert.assertEquals(expected.getNumberOfTraces(), actual.getNumberOfTraces());
        Assert.assertEquals(expected.getNumberOfEvents(), actual.getNumberOfEvents());
        Assert.assertEquals(expected.getNumberOfActivityInstances(), actual.getNumberOfActivityInstances());
        IntDfg a = expected.getDfg(), b = actual.getDfg();
        Assert.assertEquals(a.getNumberOfEmptyTraces(), b.getNumberOfEmptyTraces());
        Assert.assertEquals(a.getActivities(), b.getActivities());
        Assert.assertEquals(a.getStartActivities(), b.getStartActivities());
        Assert.assertEquals(a.getEndActivities(), b.getEndActivities());
        assertSameGraph(a.getDirectlyFollowsGraph(), b.getDirectlyFollowsGraph());
        assertSameGraph(a.getConcurrencyGraph(), b.getConcurrencyGraph());
    }

    private static void assertSameGraph(IntGraph expected, IntGraph actual) {
        Assert.assertArrayEquals(expected.getNodes(), actual.getNodes());
        java.util.Iterator<Long> edges = actual.getEdges().iterator();
        for (long edge : expected.getEdges()) {
            Assert.assertTrue(edges.hasNext());
            long other = edges.next();
            Assert.assertEquals(expected.getEdgeSource(edge), actual.getEdgeSource(other));
            Assert.assertEquals(expected.getEdgeTarget(edge), actual.getEdgeTarget(other));
        }
        Assert.assertFalse(edges.hasNext());
        for (int from : expected.getNodes()) {
            for (int to : expected.getNodes()) {
                Assert.assertEquals(expected.containsEdge(from, to), actual.containsEdge(from, to));
                Assert.assertEquals(expected.getEdgeWeight(from, to), actual.getEdgeWeight(from, to));
            }
        }
    }

    private static List<List<Integer>> traces(IMLog log) {
        List<List<Integer>> traces = new ArrayList<>();
        for (IMTrace trace : log) {
            List<Integer> activities = new ArrayList<>();
            for (int i = 0; i < trace.size(); i++) activities.add(trace.getActivityIndex(i));
            traces.add(activities);
        }
        return traces;
    }

    @Test
    public void packedFastIMLogAndPartialTracesMatchUnpackedWithMissingEmptyAndReliability() throws Exception {
        String xml = "<log>"
            + "<trace>"
            + "  <boolean key='startReliable' value='false'/>"
            + "  <boolean key='endReliable' value='true'/>"
            + "  <event/>"
            + "  <event><string key='concept:name' value=''/><string key='lifecycle:transition' value='start'/></event>"
            + "  <event><string key='concept:name' value=''/><string key='lifecycle:transition' value='complete'/></event>"
            + "  <event><string key='concept:name' value='A'/><string key='lifecycle:transition' value='complete'/></event>"
            + "  <event><string key='concept:name' value='B'/><string key='lifecycle:transition' value='schedule'/></event>"
            + "</trace>"
            + "<trace>"
            + "  <boolean key='startReliable' value='true'/>"
            + "  <boolean key='endReliable' value='false'/>"
            + "  <event><string key='concept:name' value=''/></event>"
            + "  <event/>"
            + "  <event><string key='concept:name' value='A'/><string key='lifecycle:transition' value='start'/></event>"
            + "  <event><string key='concept:name' value='A'/><string key='lifecycle:transition' value='complete'/></event>"
            + "</trace>"
            + "<trace/>"
            + "<trace>"
            + "  <boolean key='startReliable' value='false'/>"
            + "  <boolean key='endReliable' value='false'/>"
            + "  <event><string key='concept:name' value='B'/><string key='lifecycle:transition' value='unknown'/></event>"
            + "  <event/>"
            + "</trace>"
            + "</log>";
        File file = Files.createTempFile("packed-imlog-", ".xes").toFile();
        try {
            Files.write(file.toPath(), xml.getBytes(StandardCharsets.UTF_8));
            XLog unpacked = new LogLoader(null, false).loadLog(file);
            XLog packed = new LogLoader(null, true).loadLog(file);
            Assert.assertFalse(unpacked instanceof PackedLogAccess);
            Assert.assertTrue(packed instanceof PackedLogAccess);

            XEventClassifier classifier = new XEventNameClassifier();
            XLifeCycleClassifier lc = new LifeCycleClassifier();

            // Regular FastIMLog parity
            IMLog refIm = new IMLogImpl(unpacked, classifier, lc);
            FastIMLog fastUnpacked = new FastIMLog(unpacked, classifier, lc);
            FastIMLog fastPacked = new FastIMLog(packed, classifier, lc);
            Assert.assertArrayEquals(refIm.getActivities(), fastPacked.getActivities());
            Assert.assertArrayEquals(fastUnpacked.getActivities(), fastPacked.getActivities());
            Assert.assertEquals(traces(refIm), traces(fastPacked));
            Assert.assertEquals(fastUnpacked.toString(), fastPacked.toString());

            // PartialTraces packed fast path parity (including startReliable / endReliable)
            IMLogImplPartialTraces refPt = new IMLogImplPartialTraces(unpacked, classifier, lc);
            FastIMLogPartialTraces fastPtUnpacked = new FastIMLogPartialTraces(unpacked, classifier, lc);
            FastIMLogPartialTraces fastPtPacked = new FastIMLogPartialTraces(packed, classifier, lc);
            Assert.assertArrayEquals(refPt.getActivities(), fastPtPacked.getActivities());
            Assert.assertEquals(refPt.size(), fastPtPacked.size());
            Assert.assertEquals(traces(refPt), traces(fastPtPacked));
            Assert.assertEquals(fastPtUnpacked.toString(), fastPtPacked.toString());
            for (int t = 0; t < refPt.size(); t++) {
                Assert.assertEquals("startReliable trace " + t, refPt.isStartReliable(t), fastPtPacked.isStartReliable(t));
                Assert.assertEquals("endReliable trace " + t, refPt.isEndReliable(t), fastPtPacked.isEndReliable(t));
            }

            // End-to-end partial-trace mining parity on packed vs unpacked
            MiningParametersAbstract params = (MiningParametersAbstract) InductiveMinerDiscoverer.createInductiveParams("IMpt");
            params.setClassifier(classifier);
            params.setUseMultithreading(false);
            AcceptingPetriNet netUnpacked = InductiveMinerPlugin.minePetriNet(fastPtUnpacked, params, NEVER_CANCELLED);
            AcceptingPetriNet netPacked = InductiveMinerPlugin.minePetriNet(fastPtPacked, params, NEVER_CANCELLED);
            Assert.assertEquals(semanticHash(netUnpacked), semanticHash(netPacked));
        } finally {
            file.delete();
        }
    }

    @Test
    public void allSevenInductiveMinerVariantsMatchReferenceIMLogExactly() throws Exception {
        XEventClassifier classifier = new XEventNameClassifier();
        XLifeCycleClassifier lc = new LifeCycleClassifier();

        MiningParametersAbstract[] variants = new MiningParametersAbstract[] {
            new MiningParametersIM(),
            new MiningParametersIMInfrequent(),
            new MiningParametersIMLifeCycle(),
            new MiningParametersIMInfrequentLifeCycle(),
            new MiningParametersIMPartialTraces(),
            new MiningParametersIMInfrequentPartialTraces(),
            new MiningParametersIMInfrequentPartialTracesAli(),
        };
        String[] labels = {"IM", "IMf", "IMlc", "IMflc", "IMpt", "IMfpt", "IMfpta"};
        boolean[] isPartial = {false, false, false, false, true, true, true};

        for (int s = 0; s < 5; s++) {
            XLog log = randomLog(777000L + s, 80, 5 + (s % 4), (s % 2) == 1, (s % 2) == 0);
            for (int v = 0; v < variants.length; v++) {
                MiningParametersAbstract params = variants[v];
                params.setClassifier(classifier);
                params.setNoiseThreshold(0.2f);
                params.setDebug(false);
                params.setUseMultithreading(false);

                IMLog refLog = isPartial[v]
                    ? new IMLogImplPartialTraces(log, classifier, lc)
                    : new IMLogImpl(log, classifier, lc);
                IMLog fastLog = isPartial[v]
                    ? new FastIMLogPartialTraces(log, classifier, lc)
                    : new FastIMLog(log, classifier, lc);

                AcceptingPetriNet expected = InductiveMinerPlugin.minePetriNet(refLog, params, NEVER_CANCELLED);
                MiningParametersAbstract fastParams = (MiningParametersAbstract) InductiveMinerDiscoverer.createInductiveParams(labels[v]);
                fastParams.setClassifier(classifier);
                fastParams.setNoiseThreshold(0.2f);
                fastParams.setDebug(false);
                fastParams.setUseMultithreading(false);
                AcceptingPetriNet actual = InductiveMinerPlugin.minePetriNet(fastLog, fastParams, NEVER_CANCELLED);

                Assert.assertEquals(
                    "Mismatch for variant=" + params.getClass().getSimpleName() + " seed=" + s,
                    semanticHash(expected),
                    semanticHash(actual)
                );
            }
        }
    }
}
