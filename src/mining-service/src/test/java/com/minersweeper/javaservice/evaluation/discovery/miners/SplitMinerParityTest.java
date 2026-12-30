package com.minersweeper.javaservice.evaluation.discovery.miners;

import com.minersweeper.javaservice.evaluation.ManagedCLIContext;
import com.minersweeper.javaservice.evaluation.discovery.DiscoveryArtifact;
import com.minersweeper.javaservice.evaluation.discovery.DiscoveryArtifactFactory;
import com.minersweeper.javaservice.evaluation.reproducibility.CanonicalNetOrder;
import com.minersweeper.javaservice.evaluation.reproducibility.SplitMinerProvenance;
import com.raffaeleconforti.conversion.bpmn.BPMNToPetriNetConverter;
import java.util.ArrayList;
import org.deckfour.xes.classification.XEventNameClassifier;
import org.deckfour.xes.model.XLog;
import org.junit.Assert;
import org.junit.Test;
import org.processmining.models.graphbased.directed.bpmn.BPMNDiagram;
import processmining.log.LogParser;
import processmining.log.SimpleLog;
import processmining.splitminer.SplitMiner;

public class SplitMinerParityTest {
    @Test
    public void preservesParserFieldsAndIterationOrder() {
        for (XLog log : new XLog[] {AlphaMinerParityTest.log(), AlphaMinerParityTest.log("", "Z", "", "Z"),
                AlphaMinerParityTest.log("ZXBA", "AAA", "ZXBA", "ABCDEGFHIJKLMN", "Δ:B", "ABABA")}) {
            SimpleLog expected = new LogParser().getSimpleLog(log, new XEventNameClassifier(), 1);
            SimpleLog actual = FastSimpleLogBuilder.build(log);
            Assert.assertSame(log, actual.getXLog());
            Assert.assertEquals(expected.getEvents(), actual.getEvents());
            Assert.assertEquals(expected.getReverseMap(), actual.getReverseMap());
            Assert.assertEquals(new ArrayList<>(expected.getTraces().entrySet()), new ArrayList<>(actual.getTraces().entrySet()));
            Assert.assertArrayEquals(expected.getExclusiveness(), actual.getExclusiveness());
            Assert.assertEquals(expected.getStartcode(), actual.getStartcode());
            Assert.assertEquals(expected.getEndcode(), actual.getEndcode());
            Assert.assertEquals(expected.size(), actual.size());
            Assert.assertEquals(expected.getTotalEvents(), actual.getTotalEvents());
            Assert.assertEquals(expected.getShortestTrace(), actual.getShortestTrace());
            Assert.assertEquals(expected.getLongestTrace(), actual.getLongestTrace());
        }
    }

    @Test
    public void preservesRouteAndAcceptingNet() throws Exception {
        SplitMinerProvenance.verify();
        XLog log = AlphaMinerParityTest.log("ZABAC", "ZBAC", "ZABC", "ZABAC", "ZBBC", "ZABC");
        try (ManagedCLIContext context = new ManagedCLIContext()) {
            for (double eta : new double[] {0.1, 0.5, 0.9}) {
                SplitMiner reference = new SplitMiner(), fast = new SplitMiner();
                BPMNDiagram before = reference.mineBPMNModel(log, new XEventNameClassifier(), eta, 0.5);
                BPMNDiagram after = fast.mineBPMNModel(FastSimpleLogBuilder.build(log), eta, 0.5);
                Assert.assertEquals(reference.getDiscoveryRoute(), fast.getDiscoveryRoute());
                Assert.assertEquals(hash(context, before), hash(context, after));
            }
        }
    }

    private static String hash(ManagedCLIContext context, BPMNDiagram diagram) throws Exception {
        DiscoveryArtifact result = new DiscoveryArtifactFactory().fromResultArray(context.plugin(),
            BPMNToPetriNetConverter.convert(diagram));
        return new CanonicalNetOrder(result.getNet(), result.getInitialMarking(), result.getFinalMarkings()).semanticHash();
    }
}
