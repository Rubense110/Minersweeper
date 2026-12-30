package com.minersweeper.javaservice.evaluation.discovery.miners;

import com.minersweeper.javaservice.evaluation.ManagedCLIContext;
import com.minersweeper.javaservice.evaluation.reproducibility.CanonicalNetOrder;
import java.util.ArrayList;
import java.util.Collections;
import org.deckfour.xes.classification.XEventNameClassifier;
import org.deckfour.xes.extension.std.XConceptExtension;
import org.deckfour.xes.factory.XFactoryNaiveImpl;
import org.deckfour.xes.model.XEvent;
import org.deckfour.xes.model.XLog;
import org.deckfour.xes.model.XTrace;
import org.junit.Assert;
import org.junit.Test;
import org.processmining.acceptingpetrinet.models.AcceptingPetriNet;
import org.processmining.alphaminer.algorithms.AlphaClassicMinerImpl;
import org.processmining.alphaminer.algorithms.AlphaMiner;
import org.processmining.alphaminer.algorithms.AlphaMinerFactory;
import org.processmining.alphaminer.algorithms.AlphaRobustMinerImpl;
import org.processmining.alphaminer.parameters.AlphaMinerParameters;
import org.processmining.alphaminer.parameters.AlphaRobustMinerParameters;
import org.processmining.alphaminer.parameters.AlphaVersion;
import org.processmining.framework.util.Pair;
import org.processmining.models.graphbased.directed.petrinet.Petrinet;
import org.processmining.models.graphbased.directed.petrinet.elements.Place;
import org.processmining.models.semantics.petrinet.Marking;

public class AlphaMinerParityTest {
    static XLog log(String... traces) {
        XFactoryNaiveImpl factory = new XFactoryNaiveImpl();
        XLog log = factory.createLog();
        for (String sequence : traces) {
            XTrace trace = factory.createTrace();
            for (char label : sequence.toCharArray()) {
                XEvent event = factory.createEvent();
                XConceptExtension.instance().assignName(event, String.valueOf(label));
                trace.add(event);
            }
            log.add(trace);
        }
        return log;
    }

    private static String hash(AlphaMiner<?, ?, ?> miner, AlphaVersion version) {
        if (version == AlphaVersion.PLUS) {
            Pair<Petrinet, Marking> result = miner.run();
            Marking end = new Marking();
            for (Place place : result.getFirst().getPlaces()) if ("End".equals(place.getLabel())) end.add(place);
            Assert.assertEquals(1, end.size());
            return new CanonicalNetOrder(result.getFirst(), result.getSecond(), Collections.singletonList(end)).semanticHash();
        }
        AcceptingPetriNet result = version == AlphaVersion.ROBUST
            ? ((AlphaRobustMinerImpl<?, ?, ?>) miner).runAccPN()
            : ((AlphaClassicMinerImpl<?, ?, ?>) miner).runAccPN();
        return new CanonicalNetOrder(result.getNet(), result.getInitialMarking(),
            new ArrayList<>(result.getFinalMarkings())).semanticHash();
    }

    @Test
    public void preservesAcceptingNetsWithLoopsAndRepeatedVariants() throws Exception {
        try (ManagedCLIContext context = new ManagedCLIContext()) {
            for (XLog log : new XLog[] {log("", "Z", "CAABAC", "CABAC", "CAABAC", "AA", "CBA", "AB"),
                    log("ABCD", "ACBD", "ABCD", "ACBD", "AZD", "ABCD", "ABCD")}) {
                for (AlphaVersion version : new AlphaVersion[] {AlphaVersion.CLASSIC, AlphaVersion.PLUS, AlphaVersion.ROBUST}) {
                    AlphaMinerParameters p = new AlphaMinerParameters(version);
                    if (version == AlphaVersion.ROBUST) {
                        AlphaRobustMinerParameters robust = new AlphaRobustMinerParameters(version);
                        robust.setCausalThreshold(2.5);
                        robust.setNoiseThresholdLeastFreq(0.2);
                        robust.setNoiseThresholdMostFreq(0.05);
                        p = robust;
                    }
                    AlphaMiner<?, ?, ?> expected = AlphaMinerFactory.createAlphaMiner(context.plugin(), log,
                        new XEventNameClassifier(), p);
                    AlphaMiner<?, ?, ?> actual = FastAlphaMiner.create(context.plugin(), log, p);
                    Assert.assertEquals(version.toString(), hash(expected, version), hash(actual, version));
                }
            }
        }
    }
}
