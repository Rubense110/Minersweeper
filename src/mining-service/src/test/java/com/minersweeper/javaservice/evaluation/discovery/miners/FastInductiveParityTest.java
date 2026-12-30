package com.minersweeper.javaservice.evaluation.discovery.miners;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import com.minersweeper.javaservice.evaluation.io.LogLoader;
import gnu.trove.set.TIntSet;
import gnu.trove.set.hash.TIntHashSet;
import java.io.File;
import java.util.Arrays;
import java.util.List;
import java.lang.management.ManagementFactory;
import org.deckfour.xes.classification.XEventNameClassifier;
import org.deckfour.xes.model.XLog;
import org.junit.Assert;
import org.junit.Assume;
import org.junit.Test;
import org.processmining.acceptingpetrinet.models.AcceptingPetriNet;
import org.processmining.framework.packages.PackageManager.Canceller;
import org.processmining.plugins.InductiveMiner.mining.logs.LifeCycleClassifier;
import org.processmining.plugins.inductiveminer2.framework.fallthroughs.FallThroughTauLoop;
import org.processmining.plugins.inductiveminer2.framework.fallthroughs.FallThroughTauLoopStrict;
import org.processmining.plugins.inductiveminer2.helperclasses.IntDfg;
import org.processmining.plugins.inductiveminer2.logs.IMLog;
import org.processmining.plugins.inductiveminer2.logs.IMTraceIterator;
import org.processmining.plugins.inductiveminer2.mining.MinerState;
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

public class FastInductiveParityTest {
    private static final String[] LABELS = {"IM", "IMf", "IMlc", "IMflc", "IMpt", "IMfpt", "IMfpta"};
    private static final String INCIDENTS = "BPI_Challenge_2013_incidents.xes";
    private static final String BPI12 = "BPI_Challenge_2012.xes";
    private static final Canceller NEVER = () -> false;

    private static MiningParametersAbstract reference(int v) {
        switch (v) {
            case 0: return new MiningParametersIM();
            case 1: return new MiningParametersIMInfrequent();
            case 2: return new MiningParametersIMLifeCycle();
            case 3: return new MiningParametersIMInfrequentLifeCycle();
            case 4: return new MiningParametersIMPartialTraces();
            case 5: return new MiningParametersIMInfrequentPartialTraces();
            case 6: return new MiningParametersIMInfrequentPartialTracesAli();
            default: throw new AssertionError(v);
        }
    }

    private static AcceptingPetriNet mine(XLog source, int v, float noise, boolean fast, Canceller cancel)
            throws Exception {
        XEventNameClassifier classifier = new XEventNameClassifier();
        LifeCycleClassifier lifecycle = new LifeCycleClassifier();
        MiningParametersAbstract params = fast
                ? (MiningParametersAbstract) InductiveMinerDiscoverer.createInductiveParams(LABELS[v])
                : reference(v);
        params.setClassifier(classifier);
        params.setNoiseThreshold(noise);
        params.setUseMultithreading(false);
        IMLog input;
        if (v >= 4) {
            input = fast ? new FastIMLogPartialTraces(source, classifier, lifecycle)
                    : new IMLogImplPartialTraces(source, classifier, lifecycle);
        } else {
            input = fast ? new FastIMLog(source, classifier, lifecycle)
                    : new IMLogImpl(source, classifier, lifecycle);
        }
        return InductiveMinerPlugin.minePetriNet(input, params, cancel);
    }

    private static void compareLifecycle(XLog source) throws Exception {
        FastIMLogParityTest.assertLifecycleSummary(source);
        for (int v = 2; v <= 3; v++) {
            AcceptingPetriNet expected = mine(source, v, .2f, false, NEVER);
            AcceptingPetriNet actual = mine(source, v, .2f, true, NEVER);
            Assert.assertEquals(LABELS[v], FastIMLogParityTest.semanticHash(expected),
                    FastIMLogParityTest.semanticHash(actual));
        }
    }

    @Test public void mixedLifecycle() throws Exception {
        compareLifecycle(FastIMLogParityTest.lifecycleCases());
    }

    @Test public void fullLifecycleLogs() throws Exception {
        for (String name : new String[]{"Sepsis Cases - Event Log.xes", INCIDENTS, BPI12}) {
            compareLifecycle(load(name));
        }
    }

    @Test public void lifecycleBenchmark() throws Exception {
        Assume.assumeTrue(Boolean.getBoolean("im.benchmark"));
        XLog source = load(BPI12);
        com.sun.management.ThreadMXBean bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long thread = Thread.currentThread().getId();
        for (int round = -2; round < 5; round++) {
            for (int v = 2; v <= 3; v++) {
                long bytes = bean.getThreadAllocatedBytes(thread);
                long start = System.nanoTime();
                AcceptingPetriNet net = mine(source, v, .2f, true, NEVER);
                long elapsed = System.nanoTime() - start;
                long allocated = bean.getThreadAllocatedBytes(thread) - bytes;
                Assert.assertNotNull(net);
                System.out.printf("%s round %d %.1f ms %.3f MiB%n", LABELS[v], round,
                        elapsed / 1e6, allocated / 1048576d);
            }
        }
    }

    private static void compare(String name, XLog source) throws Exception {
        for (int v = 0; v < LABELS.length; v++) {
            AcceptingPetriNet expected = null;
            for (float noise : new float[]{0f, .2f, .5f, .8f}) {
                String id = name + " " + LABELS[v] + " " + noise;
                // ProM forces the effective threshold to zero for noise-free variants.
                if (expected == null || reference(v).hasNoise()) expected = mine(source, v, noise, false, NEVER);
                AcceptingPetriNet actual = mine(source, v, noise, true, NEVER);
                Assert.assertEquals(id, FastIMLogParityTest.semanticHash(expected), FastIMLogParityTest.semanticHash(actual));
                Assert.assertEquals(id, expected.getNet().getEdges().size(), actual.getNet().getEdges().size());
                Assert.assertEquals(id, expected.getNet().getPlaces().size(), actual.getNet().getPlaces().size());
                Assert.assertEquals(id, expected.getNet().getTransitions().size(), actual.getNet().getTransitions().size());
                if (Boolean.getBoolean("im.full")) System.out.println("Matched " + id);
            }
        }
    }

    private static void sameTraces(IMLogImplPartialTraces expected, IMLogImplPartialTraces actual) {
        Assert.assertEquals(expected.size(), actual.size());
        IMTraceIterator a = expected.iterator();
        IMTraceIterator b = actual.iterator();
        while (a.hasNext()) {
            Assert.assertTrue(b.hasNext());
            a.nextFast();
            b.nextFast();
            Assert.assertEquals(expected.isStartReliable(a.getTraceIndex()), actual.isStartReliable(b.getTraceIndex()));
            Assert.assertEquals(expected.isEndReliable(a.getTraceIndex()), actual.isEndReliable(b.getTraceIndex()));
            while (a.itEventHasNext()) {
                Assert.assertTrue(b.itEventHasNext());
                a.itEventNext();
                b.itEventNext();
                Assert.assertEquals(a.itEventGetActivityIndex(), b.itEventGetActivityIndex());
                Assert.assertEquals(a.itEventGetLifeCycleTransition(), b.itEventGetLifeCycleTransition());
            }
            Assert.assertFalse(b.itEventHasNext());
        }
        Assert.assertFalse(b.hasNext());
    }

    @Test public void splittersAndTauLoopsPreserveOrderAndReliability() {
        XLog source = FastIMLogParityTest.randomLog(919, 60, 5, true, true);
        source.get(0).clear();
        source.get(1).remove(source.get(1).size() - 1);
        XEventNameClassifier classifier = new XEventNameClassifier();
        LifeCycleClassifier lifecycle = new LifeCycleClassifier();
        IMLogImplPartialTraces ref = new IMLogImplPartialTraces(source, classifier, lifecycle);
        FastIMLogPartialTraces fast = new FastIMLogPartialTraces(source, classifier, lifecycle);
        MiningParametersAbstract params = reference(4);
        params.setUseMultithreading(false);
        MinerState state = new MinerState(params, NEVER);
        List<TIntSet> groups = Arrays.asList(new TIntHashSet(new int[]{0, 3}),
                new TIntHashSet(new int[]{2}), new TIntHashSet(new int[]{1, 4}));
        try {
            IntDfg dfg = params.getLog2LogInfo().createLogInfo(ref).getDfg();
            for (boolean strict : new boolean[]{true, false}) {
                IMLogImplPartialTraces expected = ref.clone();
                FastIMLogPartialTraces actual = (FastIMLogPartialTraces) fast.clone();
                if (strict) FallThroughTauLoopStrict.filterLog(expected, dfg);
                else FallThroughTauLoop.filterTraces(expected, dfg);
                FastFallThroughTauLoop.filter(actual.core(), dfg, strict);
                sameTraces(expected, actual);
                for (FastIMLogSplitter.Mode mode : FastIMLogSplitter.Mode.values()) {
                    IMLog[] parts;
                    switch (mode) {
                        case SEQUENCE: parts = params.splitLogSequence(expected, null, groups, state); break;
                        case CONCURRENT: parts = params.splitLogConcurrent(expected, null, groups, state); break;
                        case XOR: parts = params.splitLogXor(expected, null, groups, state); break;
                        case LOOP: parts = params.splitLogLoop(expected, null, groups, state); break;
                        default: throw new AssertionError(mode);
                    }
                    IMLog[] outputs = FastIMLogSplitter.split(actual, groups, state, mode, true);
                    for (int p = 0; p < groups.size(); p++) {
                        sameTraces((IMLogImplPartialTraces) parts[p], (IMLogImplPartialTraces) outputs[p]);
                    }
                    sameTraces(expected, actual);
                }
            }
        } finally {
            state.shutdownThreadPools();
        }
    }

    @Test public void synthetic() throws Exception {
        XLog log = FastIMLogParityTest.randomLog(197, 40, 4, true, true);
        log.get(0).clear();
        compare("empty and partial", log);
        compare("repeated", FastIMLogParityTest.randomLog(19, 20, 2, false, false));
    }

    @Test public void fastIMParametersDelegateMethodsAndFallbacksMatchOriginal() {
        XLog source = FastIMLogParityTest.randomLog(512, 12, 4, true, false);
        XEventNameClassifier classifier = new XEventNameClassifier();
        LifeCycleClassifier lifecycle = new LifeCycleClassifier();
        MiningParametersIM original = new MiningParametersIM();
        FastIMParameters fast = new FastIMParameters(original);
        fast.setClassifier(classifier);
        fast.setNoiseThreshold(0.25f);
        fast.setDebug(true);
        Assert.assertTrue(fast.isDebug());
        Assert.assertTrue(original.isDebug());
        fast.setDebug(false);
        fast.setUseMultithreading(false);
        Assert.assertFalse(fast.isUseMultithreading());
        Assert.assertFalse(original.isUseMultithreading());
        Assert.assertEquals(original.toString(), fast.toString());
        Assert.assertEquals(original.getSatProbabilities(), fast.getSatProbabilities());
        Assert.assertEquals(original.getLifeCycleClassifier(), fast.getLifeCycleClassifier());

        IMLog fromOrig = original.getIMLog(source);
        IMLog fromFast = fast.getIMLog(source);
        Assert.assertEquals(fromOrig.size(), fromFast.size());
        Assert.assertArrayEquals(fromOrig.getActivities(), fromFast.getActivities());

        List<TIntSet> groups = Arrays.asList(new TIntHashSet(new int[]{0, 1}), new TIntHashSet(new int[]{2, 3}));
        MinerState state = new MinerState(fast, NEVER);
        try {
            IMLogImpl plain = new IMLogImpl(source, classifier, lifecycle);
            org.processmining.plugins.inductiveminer2.loginfo.IMLogInfo info =
                original.getLog2LogInfo().createLogInfo(plain);
            // Delegate splitters
            IMLog[] interleaved = fast.splitLogInterleaved(plain.clone(), info, groups, state);
            Assert.assertEquals(2, interleaved.length);
            IMLog[] orSplit = fast.splitLogOr(plain.clone(), info, groups, state);
            Assert.assertEquals(2, orSplit.length);
            // Fallback branches for non-FastIMLog inputs
            Assert.assertEquals(2, fast.splitLogSequence(plain.clone(), info, groups, state).length);
            Assert.assertEquals(2, fast.splitLogConcurrent(plain.clone(), info, groups, state).length);
            Assert.assertEquals(2, fast.splitLogXor(plain.clone(), info, groups, state).length);
            Assert.assertEquals(2, fast.splitLogLoop(plain.clone(), info, groups, state).length);

            // Partial-trace FastIMParameters fallback for non-FastIMLog partial input and mismatched FastIMLog input
            FastIMParameters fastPartial = new FastIMParameters(new MiningParametersIMPartialTraces());
            fastPartial.setClassifier(classifier);
            fastPartial.setUseMultithreading(false);
            IMLogImplPartialTraces plainPartial = new IMLogImplPartialTraces(source, classifier, lifecycle);
            Assert.assertEquals(2, fastPartial.splitLogSequence(plainPartial.clone(), info, groups, state).length);
            Assert.assertEquals(2, fastPartial.splitLogLoop(plainPartial.clone(), info, groups, state).length);
            FastIMLog nonPartialFast = new FastIMLog(source, classifier, lifecycle);
            try {
                fastPartial.splitLogSequence(nonPartialFast.clone(), info, groups, state);
                Assert.fail("expected upstream partial-trace assertion");
            } catch (AssertionError expected) {
                // Upstream MiningParametersIMPartialTraces asserts IMLogImplPartialTraces
            }
            try {
                fastPartial.splitLogLoop(nonPartialFast.clone(), info, groups, state);
                Assert.fail("expected upstream partial-trace assertion");
            } catch (AssertionError expected) {
                // Upstream MiningParametersIMPartialTraces asserts IMLogImplPartialTraces
            }
        } finally {
            state.shutdownThreadPools();
        }
    }

    @Test public void xorSplitHandlesUnassignedActivitiesWithoutError() {
        org.deckfour.xes.factory.XFactory factory = org.deckfour.xes.factory.XFactoryRegistry.instance().currentDefault();
        org.deckfour.xes.extension.std.XConceptExtension xc = org.deckfour.xes.extension.std.XConceptExtension.instance();
        XLog source = factory.createLog();
        String[][] traces = new String[][] {
            {"A2", "A0"},
            {"A2", "A1", "A2"},
            {"A2", "A2"}
        };
        for (String[] seq : traces) {
            org.deckfour.xes.model.XTrace tr = factory.createTrace();
            for (String act : seq) {
                org.deckfour.xes.model.XEvent ev = factory.createEvent();
                xc.assignName(ev, act);
                tr.add(ev);
            }
            source.add(tr);
        }
        XEventNameClassifier classifier = new XEventNameClassifier();
        LifeCycleClassifier lifecycle = new LifeCycleClassifier();
        FastIMLog fast = new FastIMLog(source, classifier, lifecycle);
        // Find indices for A0 and A1, leaving A2 unassigned (group[idx(A2)] == parts.size()).
        int idxA0 = -1, idxA1 = -1;
        for (int i = 0; i < fast.getNumberOfActivities(); i++) {
            if ("A0".equals(fast.getActivity(i))) idxA0 = i;
            if ("A1".equals(fast.getActivity(i))) idxA1 = i;
        }
        Assert.assertTrue(idxA0 >= 0 && idxA1 >= 0);
        List<TIntSet> parts = Arrays.asList(new TIntHashSet(new int[]{idxA0}), new TIntHashSet(new int[]{idxA1}));
        MiningParametersAbstract params = reference(0);
        params.setUseMultithreading(false);
        MinerState state = new MinerState(params, NEVER);
        try {
            IMLog[] split = FastIMLogSplitter.split(fast, parts, state, FastIMLogSplitter.Mode.XOR, false);
            Assert.assertEquals(2, split.length);
            // Part 0 receives trace 0 ([A0]) and trace 2 ([] since all events were unassigned).
            Assert.assertEquals(2, split[0].size());
            // Part 1 receives trace 1 ([A1]) and trace 2 ([]).
            Assert.assertEquals(2, split[1].size());
        } finally {
            state.shutdownThreadPools();
        }
    }

    @Test public void cancellation() throws Exception {
        XLog log = FastIMLogParityTest.randomLog(234, 15, 3, true, true);
        for (int v = 0; v < LABELS.length; v++) {
            Assert.assertNull(mine(log, v, .2f, false, () -> true));
            Assert.assertNull(mine(log, v, .2f, true, () -> true));
        }
    }

    @Test(expected = ExecutionChecks.WorkLimitExceeded.class)
    public void workLimit() throws Exception {
        try (ExecutionChecks.Work ignored = ExecutionChecks.withinWork(0)) {
            mine(FastIMLogParityTest.randomLog(11, 20, 5, false, false), 0, .2f, true, NEVER);
        }
    }

    private static XLog load(String name) throws Exception {
        File file = new File(System.getProperty("im.logs", "/event_logs"), name);
        Assume.assumeTrue(file.toString(), file.isFile());
        return new LogLoader(null).loadLog(file);
    }

    @Test public void sepsis() throws Exception {
        String name = "Sepsis Cases - Event Log.xes";
        compare(name, load(name));
    }

    // The original IMLogImpl copies the entire trace table on each removal. Keep the
    // standard suite inside Surefire's 300 s timeout, with full BPI runs available separately.
    private static void compareBpi(String name) throws Exception {
        XLog log = load(name);
        if (!Boolean.getBoolean("im.full") && log.size() > 500) {
            org.deckfour.xes.factory.XFactoryNaiveImpl factory = new org.deckfour.xes.factory.XFactoryNaiveImpl();
            XLog sample = factory.createLog(log.getAttributes());
            for (int i = 0; i < 500; i++) sample.add(log.get(i));
            log = sample;
        }
        compare(name, log);
    }

    @Test public void incidents() throws Exception { compareBpi(INCIDENTS); }
    @Test public void bpi2012() throws Exception { compareBpi(BPI12); }

    @Test public void benchmark() throws Exception {
        Assume.assumeTrue(Boolean.getBoolean("im.benchmark"));
        com.sun.management.ThreadMXBean bean = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
        long thread = Thread.currentThread().getId();
        for (String name : new String[]{INCIDENTS, BPI12}) {
            XLog source = load(name);
            for (int round = -1; round < 3; round++) {
                long bytes = bean.getThreadAllocatedBytes(thread);
                long start = System.nanoTime();
                for (int v = 0; v < LABELS.length; v++) Assert.assertNotNull(mine(source, v, .2f, true, NEVER));
                long elapsed = System.nanoTime() - start;
                long allocated = bean.getThreadAllocatedBytes(thread) - bytes;
                System.out.printf("IM bench %s round %d %.1f ms %.2f MiB%n", name, round,
                        elapsed / 1e6, allocated / 1048576d);
            }
        }
    }
}
