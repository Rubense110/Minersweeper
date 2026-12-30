import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.minersweeper.javaservice.evaluation.conformance.ConformanceComputation;
import com.minersweeper.javaservice.evaluation.conformance.ConformanceMode;
import com.minersweeper.javaservice.evaluation.conformance.TokenReplayComputation;
import com.minersweeper.javaservice.evaluation.conformance.TokenReplayEngine;
import com.minersweeper.javaservice.evaluation.conformance.TokenReplayPrecisionComputation;
import com.minersweeper.javaservice.evaluation.conformance.TokenReplayPrecisionResult;
import com.minersweeper.javaservice.evaluation.conformance.TokenReplayResult;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.deckfour.xes.classification.XEventClass;
import org.deckfour.xes.classification.XEventNameClassifier;
import org.processmining.plugins.connectionfactories.logpetrinet.TransEvClassMapping;
import org.deckfour.xes.extension.std.XConceptExtension;
import org.deckfour.xes.factory.XFactory;
import org.deckfour.xes.factory.XFactoryRegistry;
import org.deckfour.xes.model.XEvent;
import org.deckfour.xes.model.XLog;
import org.deckfour.xes.model.XTrace;
import org.junit.Test;
import org.processmining.models.graphbased.directed.petrinet.Petrinet;
import org.processmining.models.graphbased.directed.petrinet.elements.Place;
import org.processmining.models.graphbased.directed.petrinet.elements.Transition;
import org.processmining.models.graphbased.directed.petrinet.impl.PetrinetFactory;
import org.processmining.models.semantics.petrinet.Marking;

public class TokenReplayComputationTest {
    @Test
    public void tokenReplayChoosesTheMatchingFinalForEachAlternativeTrace() throws Exception {
        Petrinet net = PetrinetFactory.newPetrinet("alternative-ends");
        Place start = net.addPlace("start");
        Place afterA = net.addPlace("afterA");
        Place endB = net.addPlace("endB");
        Place endC = net.addPlace("endC");
        Transition a = net.addTransition("A");
        Transition b = net.addTransition("B");
        Transition c = net.addTransition("C");
        net.addArc(start, a);
        net.addArc(a, afterA);
        net.addArc(afterA, b);
        net.addArc(afterA, c);
        net.addArc(b, endB);
        net.addArc(c, endC);
        Marking initial = new Marking();
        initial.add(start);
        Marking finalB = new Marking();
        finalB.add(endB);
        Marking finalC = new Marking();
        finalC.add(endC);
        XLog log = log("A", "B");
        log.add(log("A", "C").get(0));

        TokenReplayResult result = ConformanceComputation.withFinalMarkings(
            null, log, net, initial, Arrays.asList(finalB, finalC), ConformanceMode.REPLAY_TOKEN, null
        ).getTokenReplayResult();

        assertEquals(1.0, result.fitness(), 0.0);
        assertEquals(2L, result.fitTraceCount());
    }

    @Test
    public void tokenReplayReturnsPerfectFitnessForMatchingTrace() throws Exception {
        Model model = sequenceModel();

        TokenReplayResult result = computation(log("A", "B"), model).getTokenReplayResult();

        assertEquals(1.0, result.fitness(), 0.0);
        assertEquals(0L, result.missing());
        assertEquals(0L, result.remaining());
        assertEquals(1L, result.fitTraceCount());
    }

    @Test
    public void tokenReplayWalksThroughInvisibleTransitionsToEnableVisibleTransition() throws Exception {
        Petrinet net = PetrinetFactory.newPetrinet("hidden");
        Place p0 = net.addPlace("p0");
        Place p1 = net.addPlace("p1");
        Place p2 = net.addPlace("p2");
        Transition tau = net.addTransition("tau");
        tau.setInvisible(true);
        Transition visible = net.addTransition("A");
        net.addArc(p0, tau);
        net.addArc(tau, p1);
        net.addArc(p1, visible);
        net.addArc(visible, p2);

        Marking initial = new Marking();
        initial.add(p0);
        Marking fin = new Marking();
        fin.add(p2);

        TokenReplayResult result = computation(log("A"), new Model(net, initial, fin)).getTokenReplayResult();

        assertEquals(1.0, result.fitness(), 0.0);
        assertEquals(0L, result.missing());
        assertEquals(0L, result.remaining());
        assertEquals(2, result.transitionActivations().size());
    }

    @Test
    public void tokenReplayCountsMissingAndRemainingTokensForUnfitTrace() throws Exception {
        Model model = sequenceModel();

        TokenReplayResult result = computation(log("B"), model).getTokenReplayResult();

        assertTrue(result.fitness() < 1.0);
        assertTrue(result.missing() > 0L);
        assertTrue(result.remaining() > 0L);
        assertEquals(0L, result.fitTraceCount());
    }

    @Test
    public void tokenReplayGeneralisationUsesTokenReplayActivations() throws Exception {
        Model model = sequenceModel();

        double generalisation = computation(log("A", "B"), model).getGeneralisation();

        assertEquals(0.0, generalisation, 0.0);
    }

    @Test
    public void tokenReplayPrecisionIsPerfectForExactSequenceModel() throws Exception {
        Model model = sequenceModel();

        double precision = computation(log("A", "B"), model).getPrecision();

        assertEquals(1.0, precision, 0.0);
    }

    @Test
    public void tokenReplayPrecisionPenalizesEscapingEdges() throws Exception {
        Petrinet net = PetrinetFactory.newPetrinet("extra-branch");
        Place p0 = net.addPlace("p0");
        Place p1 = net.addPlace("p1");
        Place p2 = net.addPlace("p2");
        Transition a = net.addTransition("A");
        Transition b = net.addTransition("B");
        Transition c = net.addTransition("C");
        net.addArc(p0, a);
        net.addArc(a, p1);
        net.addArc(p1, b);
        net.addArc(b, p2);
        net.addArc(p1, c);
        net.addArc(c, p2);

        Marking initial = new Marking();
        initial.add(p0);
        Marking fin = new Marking();
        fin.add(p2);

        double precision = computation(log("A", "B"), new Model(net, initial, fin)).getPrecision();

        assertEquals(2.0 / 3.0, precision, 0.000001);
    }

    @Test
    public void tokenReplayPrecisionConsidersVisibleTransitionsReachableThroughInvisibleTransitions() throws Exception {
        Petrinet net = PetrinetFactory.newPetrinet("hidden-extra-branch");
        Place p0 = net.addPlace("p0");
        Place p1 = net.addPlace("p1");
        Place p2 = net.addPlace("p2");
        Transition tau = net.addTransition("tau");
        tau.setInvisible(true);
        Transition a = net.addTransition("A");
        Transition b = net.addTransition("B");
        net.addArc(p0, tau);
        net.addArc(tau, p1);
        net.addArc(p1, a);
        net.addArc(a, p2);
        net.addArc(p1, b);
        net.addArc(b, p2);

        Marking initial = new Marking();
        initial.add(p0);
        Marking fin = new Marking();
        fin.add(p2);

        double precision = computation(log("A"), new Model(net, initial, fin)).getPrecision();

        assertEquals(0.5, precision, 0.000001);
    }

    @Test
    public void customEngineOverrideOfReplayFitnessTraceIsRespected() {
        Model model = sequenceModel();
        XLog log = log("B");
        log.add(log("B").get(0));
        XEventNameClassifier classifier = new XEventNameClassifier();
        TransEvClassMapping mapping = new TransEvClassMapping(classifier, new XEventClass("DUMMY", 0));
        final int[] calls = {0};
        TokenReplayEngine custom = new TokenReplayEngine(model.net, model.initial, model.fin, classifier, mapping) {
            @Override
            public TraceReplay replayFitnessTrace(List<String> activities) {
                calls[0]++;
                return super.replayFitnessTrace(Arrays.asList("A", "B"));
            }
        };

        TokenReplayResult result = new TokenReplayComputation(log, custom, null).compute();

        assertEquals(1, calls[0]);
        assertEquals(1.0, result.fitness(), 0.0);
        assertEquals(2L, result.fitTraceCount());
        assertEquals(0L, result.missing());
        assertEquals(0L, result.remaining());
        assertEquals(2, result.transitionActivations().size());
        for (Integer count : result.transitionActivations().values()) {
            assertEquals(Integer.valueOf(2), count);
        }
    }

    @Test
    public void tokenReplayHandlesNullVisibleTransitionLabel() {
        Petrinet net = PetrinetFactory.newPetrinet("null-label");
        Place p0 = net.addPlace("p0");
        Place p1 = net.addPlace("p1");
        Transition a = net.addTransition("A");
        Transition nullLabel = net.addTransition(null);
        net.addArc(p0, a);
        net.addArc(a, p1);
        net.addArc(p0, nullLabel);
        net.addArc(nullLabel, p1);
        Marking initial = new Marking();
        initial.add(p0);
        Marking fin = new Marking();
        fin.add(p1);
        XLog log = log("A");
        XEventNameClassifier classifier = new XEventNameClassifier();
        TransEvClassMapping mapping = new TransEvClassMapping(classifier, new XEventClass("DUMMY", 0));

        TokenReplayEngine engine = new TokenReplayEngine(net, initial, fin, classifier, mapping);
        assertEquals(Collections.singleton("A"), engine.visibleActivitiesEventuallyEnabled(initial));
        TokenReplayResult fitness = new TokenReplayComputation(log, engine, null).compute();
        assertEquals(1.0, fitness.fitness(), 0.0);
        TokenReplayPrecisionResult fastPrecision = new TokenReplayPrecisionComputation(log, engine, null).compute();
        assertEquals(1.0, fastPrecision.precision(), 0.0);

        TokenReplayEngine custom = new TokenReplayEngine(net, initial, fin, classifier, mapping) {};
        TokenReplayPrecisionResult customPrecision = new TokenReplayPrecisionComputation(log, custom, null).compute();
        assertEquals(fastPrecision.precision(), customPrecision.precision(), 0.0);
    }

    @Test
    public void duplicateVisibleLabelsChooseEnabledOrShortestHiddenPath() throws Exception {
        Petrinet net = PetrinetFactory.newPetrinet("duplicate-labels");
        Place p0 = net.addPlace("p0");
        Place pL1 = net.addPlace("pL1");
        Place pL2 = net.addPlace("pL2");
        Place pS1 = net.addPlace("pS1");
        Place pDead = net.addPlace("pDead");
        Place pMid = net.addPlace("pMid");
        Place pEnd = net.addPlace("pEnd");

        Transition tauLong1 = net.addTransition("tauLong1");
        tauLong1.setInvisible(true);
        Transition tauLong2 = net.addTransition("tauLong2");
        tauLong2.setInvisible(true);
        Transition tauShort = net.addTransition("tauShort");
        tauShort.setInvisible(true);

        Transition aLong = net.addTransition("A");
        Transition aShort = net.addTransition("A");
        Transition aDead = net.addTransition("A");
        Transition aDirect = net.addTransition("A");

        net.addArc(p0, tauLong1);
        net.addArc(tauLong1, pL1);
        net.addArc(pL1, tauLong2);
        net.addArc(tauLong2, pL2);
        net.addArc(pL2, aLong);
        net.addArc(aLong, pEnd);

        net.addArc(p0, tauShort);
        net.addArc(tauShort, pS1);
        net.addArc(pS1, aShort);
        net.addArc(aShort, pMid);

        net.addArc(pDead, aDead);
        net.addArc(aDead, pEnd);

        net.addArc(pMid, aDirect);
        net.addArc(aDirect, pEnd);

        Marking initial = new Marking();
        initial.add(p0);
        Marking fin = new Marking();
        fin.add(pEnd);

        TokenReplayResult result = computation(log("A", "A"), new Model(net, initial, fin)).getTokenReplayResult();
        assertEquals(1.0, result.fitness(), 0.0);
        assertEquals(1L, result.fitTraceCount());
        assertEquals(Integer.valueOf(1), result.transitionActivations().get(tauShort));
        assertEquals(Integer.valueOf(1), result.transitionActivations().get(aShort));
        assertEquals(Integer.valueOf(1), result.transitionActivations().get(aDirect));
        assertNull(result.transitionActivations().get(aLong));
        assertNull(result.transitionActivations().get(tauLong1));

        // When no duplicate is reachable via hidden transitions, falls back to candidates[0] with missing tokens.
        TokenReplayResult emptyInit = computation(log("A"), new Model(net, new Marking(), fin)).getTokenReplayResult();
        assertEquals(0L, emptyInit.fitTraceCount());
        assertTrue(emptyInit.missing() > 0L);
    }

    private static ConformanceComputation computation(XLog log, Model model) {
        return new ConformanceComputation(
            null,
            log,
            model.net,
            model.initial,
            model.fin,
            ConformanceMode.REPLAY_TOKEN,
            null
        );
    }

    private static Model sequenceModel() {
        Petrinet net = PetrinetFactory.newPetrinet("sequence");
        Place p0 = net.addPlace("p0");
        Place p1 = net.addPlace("p1");
        Place p2 = net.addPlace("p2");
        Transition a = net.addTransition("A");
        Transition b = net.addTransition("B");
        net.addArc(p0, a);
        net.addArc(a, p1);
        net.addArc(p1, b);
        net.addArc(b, p2);

        Marking initial = new Marking();
        initial.add(p0);
        Marking fin = new Marking();
        fin.add(p2);
        return new Model(net, initial, fin);
    }

    private static XLog log(String... activities) {
        XFactory factory = XFactoryRegistry.instance().currentDefault();
        XLog log = factory.createLog();
        log.getClassifiers().add(new XEventNameClassifier());
        XTrace trace = factory.createTrace();
        XConceptExtension.instance().assignName(trace, "case-1");
        for (String activity : activities) {
            XEvent event = factory.createEvent();
            XConceptExtension.instance().assignName(event, activity);
            trace.add(event);
        }
        log.add(trace);
        return log;
    }

    private static class Model {
        final Petrinet net;
        final Marking initial;
        final Marking fin;

        Model(Petrinet net, Marking initial, Marking fin) {
            this.net = net;
            this.initial = initial;
            this.fin = fin;
        }
    }
}
