package com.minersweeper.javaservice.evaluation.preprocessing;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Random;
import org.deckfour.xes.classification.XEventNameClassifier;
import org.deckfour.xes.extension.std.XConceptExtension;
import org.deckfour.xes.factory.XFactory;
import org.deckfour.xes.factory.XFactoryRegistry;
import org.deckfour.xes.model.XEvent;
import org.deckfour.xes.model.XLog;
import org.deckfour.xes.model.XTrace;
import org.deckfour.xes.out.XesXmlSerializer;
import org.junit.Assert;
import org.junit.Test;
import org.processmining.logfiltering.algorithms.FilterBasedOnRelationMatrixK;
import org.processmining.logfiltering.parameters.MatrixFilterParameter;
import org.processmining.logfiltering.plugins.RepairLog;

public class LogFilteringParityTest {
    private static XLog randomLog(long seed, int traces, int alphabet, int minLen, int maxLen) {
        Random rng = new Random(seed);
        XFactory factory = XFactoryRegistry.instance().currentDefault();
        XConceptExtension xc = XConceptExtension.instance();
        XLog log = factory.createLog();
        log.getExtensions().add(xc);
        log.getClassifiers().add(new XEventNameClassifier());
        log.getAttributes().put("concept:name", factory.createAttributeLiteral("concept:name", "log-" + seed, xc));
        for (int t = 0; t < traces; t++) {
            XTrace trace = factory.createTrace();
            trace.getAttributes().put("concept:name", factory.createAttributeLiteral("concept:name", "case-" + t, xc));
            int len = minLen + rng.nextInt(maxLen - minLen + 1);
            for (int e = 0; e < len; e++) {
                XEvent event = factory.createEvent();
                String act = "Act_" + rng.nextInt(alphabet);
                event.getAttributes().put("concept:name", factory.createAttributeLiteral("concept:name", act, xc));
                event.getAttributes().put("extra", factory.createAttributeLiteral("extra", "v-" + t + "-" + e, null));
                trace.add(event);
            }
            log.add(trace);
        }
        return log;
    }

    private static String serialize(XLog log) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new XesXmlSerializer().serialize(log, out);
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    @Test
    public void matrixFilterMatchesDependencyBitForBitAcrossSeedsAndParameters() throws Exception {
        double[] probs = {0.0, 0.05, 0.12, 0.15, 0.25, 0.5};
        int[] ks = {1, 2, 3};
        for (int s = 0; s < 6; s++) {
            XLog source = randomLog(20261126L + s, 45, 5 + (s % 4), 1, 9);
            String beforeXml = serialize(source);
            for (int k : ks) {
                for (double prob : probs) {
                    MatrixFilterParameter params = new MatrixFilterParameter();
                    params.setSubsequenceLength(k);
                    params.setProbabilityOfRemoval(prob);
                    XLog expected = FilterBasedOnRelationMatrixK.apply(source, params);
                    XLog actual = MatrixFilter.apply(source, params);
                    Assert.assertEquals(
                        "MatrixFilter mismatch seed=" + s + " k=" + k + " p=" + prob,
                        serialize(expected),
                        serialize(actual)
                    );
                }
            }
            Assert.assertEquals("MatrixFilter mutated source log", beforeXml, serialize(source));
        }
    }

    @Test
    public void repairLogFilterMatchesDependencyBitForBitAcrossSeedsAndParameters() throws Exception {
        double[] probs = {0.0, 0.05, 0.12, 0.15, 0.22, 0.25, 0.4};
        int[] ks = {1, 2, 3};
        for (int s = 0; s < 6; s++) {
            XLog source = randomLog(30261126L + s, 45, 4 + (s % 3), 2, 9);
            String beforeXml = serialize(source);
            for (int k : ks) {
                for (double prob : probs) {
                    MatrixFilterParameter params = new MatrixFilterParameter();
                    params.setSubsequenceLength(k);
                    params.setProbabilityOfRemoval(prob);
                    XLog expected = null;
                    Throwable expectedErr = null;
                    try {
                        expected = RepairLog.run(null, source, params);
                    } catch (Throwable err) {
                        expectedErr = err;
                    }
                    XLog actual = null;
                    Throwable actualErr = null;
                    try {
                        actual = RepairLogFilter.apply(source, params);
                    } catch (Throwable err) {
                        actualErr = err;
                    }
                    if (expectedErr != null) {
                        Assert.assertNotNull("Expected error " + expectedErr + " for seed=" + s + " k=" + k + " p=" + prob, actualErr);
                        Assert.assertEquals(expectedErr.getClass(), actualErr.getClass());
                    } else {
                        Assert.assertNull("Unexpected error " + actualErr, actualErr);
                        Assert.assertEquals(
                            "RepairLogFilter mismatch seed=" + s + " k=" + k + " p=" + prob,
                            serialize(expected),
                            serialize(actual)
                        );
                    }
                }
            }
            Assert.assertEquals("RepairLogFilter mutated source log", beforeXml, serialize(source));
        }
    }
    @Test
    public void repairMatchesDependencyForSingleEventsAndShortFallbacks() throws Exception {
        MatrixFilterParameter params = new MatrixFilterParameter();
        params.setSubsequenceLength(2);
        XLog mixed = randomLog(13, 6, 4, 2, 4);
        XLog oneEvent = randomLog(14, 1, 4, 1, 1);
        mixed.add(oneEvent.get(0));
        XLog shortSecond = randomLog(15, 2, 4, 2, 2);
        shortSecond.set(1, oneEvent.get(0));
        for (XLog source : new XLog[]{mixed, oneEvent, shortSecond}) {
            Assert.assertEquals(outcome(() -> RepairLog.run(null, source, params)),
                outcome(() -> RepairLogFilter.apply(source, params)));
        }
    }

    @Test
    public void repairPreservesTemplatesForTailExpansionAndChainedEdits() throws Exception {
        String[] sequences = {
            "ACA", "CCB", "CB", "AABAC", "BC", "CBBCAB", "ACCB", "CCB", "CCCABB", "CBCB",
            "ACABA", "CAB", "CB", "ACAACC", "ACA", "CBB", "ACB", "CBC", "CCBB", "BC"
        };
        XFactory factory = XFactoryRegistry.instance().currentDefault();
        XConceptExtension concept = XConceptExtension.instance();
        XLog source = factory.createLog();
        for (String sequence : sequences) {
            XTrace trace = factory.createTrace();
            for (int i = 0; i < sequence.length(); i++) {
                XEvent event = factory.createEvent();
                concept.assignName(event, sequence.substring(i, i + 1));
                event.getAttributes().put("extra", factory.createAttributeDiscrete("extra", i, null));
                trace.add(event);
            }
            source.add(trace);
        }
        MatrixFilterParameter params = new MatrixFilterParameter();
        params.setSubsequenceLength(2);
        params.setProbabilityOfRemoval(0.22);
        String before = serialize(source);

        // This fixture expands the tail of AABAC and edits a newly created event in ACA.
        XLog actual = RepairLogFilter.apply(source, params);
        Assert.assertEquals(serialize(RepairLog.run(null, source, params)), serialize(actual));
        Assert.assertEquals("C", concept.extractName(actual.get(0).get(0)));
        Assert.assertEquals("0", actual.get(0).get(0).getAttributes().get("extra").toString());
        Assert.assertEquals(before, serialize(source));
    }

    @Test
    public void emptyTraceMatchesDependencyOutcome() throws Exception {
        XLog source = randomLog(16, 6, 4, 2, 4);
        source.add(XFactoryRegistry.instance().currentDefault().createTrace());
        MatrixFilterParameter params = new MatrixFilterParameter();
        params.setSubsequenceLength(2);
        Assert.assertEquals(outcome(() -> FilterBasedOnRelationMatrixK.apply(source, params)),
            outcome(() -> MatrixFilter.apply(source, params)));
        Assert.assertEquals(outcome(() -> RepairLog.run(null, source, params)),
            outcome(() -> RepairLogFilter.apply(source, params)));
    }

    private static String outcome(java.util.concurrent.Callable<XLog> filter) throws Exception {
        XLog result;
        try {
            result = filter.call();
        } catch (RuntimeException failure) {
            return failure.getClass().getName();
        }
        return serialize(result);
    }
}
