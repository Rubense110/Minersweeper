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
