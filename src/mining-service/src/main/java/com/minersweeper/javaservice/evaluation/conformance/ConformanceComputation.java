package com.minersweeper.javaservice.evaluation.conformance;

import com.minersweeper.javaservice.app.logging.TimingTrace;
import com.minersweeper.javaservice.evaluation.utils.MetricUtils;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.deckfour.xes.classification.XEventClass;
import org.deckfour.xes.classification.XEventClasses;
import org.deckfour.xes.classification.XEventClassifier;
import org.deckfour.xes.classification.XEventNameClassifier;
import org.deckfour.xes.info.XLogInfo;
import org.deckfour.xes.info.XLogInfoFactory;
import org.deckfour.xes.model.XLog;
import org.processmining.framework.plugin.PluginContext;
import org.processmining.models.graphbased.directed.petrinet.Petrinet;
import org.processmining.models.graphbased.directed.petrinet.elements.Transition;
import org.processmining.models.semantics.petrinet.Marking;
import org.processmining.plugins.etconformance.ETCAlgorithm;
import org.processmining.plugins.etconformance.ETCResults;
import org.processmining.plugins.astar.petrinet.PetrinetReplayerWithILP;
import org.processmining.plugins.astar.petrinet.PetrinetReplayerWithoutILP;
import org.processmining.plugins.connectionfactories.logpetrinet.TransEvClassMapping;
import org.processmining.plugins.petrinet.replayer.PNLogReplayer;
import org.processmining.plugins.petrinet.replayer.algorithms.costbasedcomplete.CostBasedCompleteParam;
import org.processmining.plugins.petrinet.replayresult.PNRepResult;
import org.processmining.plugins.petrinet.replayresult.StepTypes;
import org.processmining.plugins.pnalignanalysis.conformance.AlignmentPrecGen;
import org.processmining.plugins.pnalignanalysis.conformance.AlignmentPrecGenRes;
import org.processmining.plugins.replayer.replayresult.SyncReplayResult;

public class ConformanceComputation {
    private final PluginContext context;
    private final XLog log;
    private final Petrinet net;
    private final Marking initialMarking;
    private final Marking finalMarking;
    private final List<Marking> finalMarkings;
    private final ConformanceMode conformanceMode;
    private final TimingTrace timing;
    private final com.minersweeper.javaservice.evaluation.reproducibility.CanonicalNetOrder precomputedOrder;

    private XEventClassifier classifier;
    private XEventClasses eventClasses;
    private XEventClass dummyEventClass;
    private TransEvClassMapping mapping;
    private PNRepResult replayResult;
    private AlignmentPrecGenRes alignment;
    private TokenReplayEngine tokenReplayEngine;
    private CompiledReplayNet compiledReplayNet;
    private TokenReplayResult tokenReplayResult;
    private TokenReplayPrecisionResult tokenReplayPrecisionResult;
    private Double replayPrecision;
    private Double replayGeneralisation;

    public ConformanceComputation(
        PluginContext context,
        XLog log,
        Petrinet net,
        Marking initialMarking,
        Marking finalMarking,
        ConformanceMode conformanceMode,
        TimingTrace timing
    ) {
        this(context, log, net, initialMarking, Collections.singletonList(finalMarking),
            conformanceMode, timing, null);
    }

    public static ConformanceComputation withFinalMarkings(
        PluginContext context,
        XLog log,
        Petrinet net,
        Marking initialMarking,
        List<Marking> finalMarkings,
        ConformanceMode conformanceMode,
        TimingTrace timing
    ) {
        return new ConformanceComputation(context, log, net, initialMarking, finalMarkings,
            conformanceMode, timing, null);
    }

    public static ConformanceComputation withFinalMarkings(
        PluginContext context,
        XLog log,
        Petrinet net,
        Marking initialMarking,
        List<Marking> finalMarkings,
        ConformanceMode conformanceMode,
        TimingTrace timing,
        com.minersweeper.javaservice.evaluation.reproducibility.CanonicalNetOrder precomputedOrder
    ) {
        return new ConformanceComputation(context, log, net, initialMarking, finalMarkings,
            conformanceMode, timing, precomputedOrder);
    }

    private ConformanceComputation(
        PluginContext context,
        XLog log,
        Petrinet net,
        Marking initialMarking,
        List<Marking> finalMarkings,
        ConformanceMode conformanceMode,
        TimingTrace timing,
        com.minersweeper.javaservice.evaluation.reproducibility.CanonicalNetOrder precomputedOrder
    ) {
        if (finalMarkings == null || finalMarkings.isEmpty()) {
            throw new IllegalArgumentException("at least one final marking is required");
        }
        this.context = context;
        this.log = log;
        this.net = net;
        this.initialMarking = initialMarking;
        this.finalMarkings = Collections.unmodifiableList(new ArrayList<Marking>(finalMarkings));
        this.finalMarking = this.finalMarkings.get(0);
        this.conformanceMode = conformanceMode == null ? ConformanceMode.REPLAY_TOKEN : conformanceMode;
        this.timing = timing;
        this.precomputedOrder = precomputedOrder;
    }

    public Petrinet getNet() {
        return net;
    }

    public synchronized TransEvClassMapping getMapping() {
        if (mapping != null) {
            return mapping;
        }
        long mappingStartNs = TimingTrace.nowNs();

        TransEvClassMapping resolvedMapping = new TransEvClassMapping(getClassifier(), getDummyEventClass());
        for (Transition transition : net.getTransitions()) {
            XEventClass targetClass = null;
            if (!transition.isInvisible()) {
                targetClass = getEventClasses().getByIdentity(transition.getLabel());
                if (targetClass == null) {
                    targetClass = getEventClasses().getByIdentity(transition.getLabel() + "+complete");
                }
            }
            resolvedMapping.put(transition, targetClass != null ? targetClass : getDummyEventClass());
        }

        mapping = resolvedMapping;
        if (timing != null) {
            timing.markFromStart("mapping_ms", mappingStartNs);
        }
        return mapping;
    }

    public synchronized PNRepResult getReplayResult() throws Exception {
        if (replayResult != null) {
            return replayResult;
        }
        long replayStartNs = TimingTrace.nowNs();

        CostBasedCompleteParam replayParam = new CostBasedCompleteParam(
            getEventClasses().getClasses(),
            getDummyEventClass(),
            net.getTransitions(),
            1,
            1
        );
        replayParam.setInitialMarking(initialMarking);
        replayParam.setFinalMarkings(finalMarkings.toArray(new Marking[finalMarkings.size()]));
        replayParam.setCreateConn(false);
        replayParam.setGUIMode(false);
        replayParam.setNumThreads(1);

        PNLogReplayer replayer = new PNLogReplayer();
        if (conformanceMode.isAlignment()) {
            PetrinetReplayerWithILP replayAlgorithm = new PetrinetReplayerWithILP();
            replayResult = replayer.replayLog(context, net, log, getMapping(), replayAlgorithm, replayParam);
        } else {
            PetrinetReplayerWithoutILP replayAlgorithm = new PetrinetReplayerWithoutILP();
            replayResult = replayer.replayLog(context, net, log, getMapping(), replayAlgorithm, replayParam);
        }
        if (timing != null) {
            timing.markFromStart("replay_ms", replayStartNs);
        }
        return replayResult;
    }

    public synchronized double getFitness() throws Exception {
        if (conformanceMode.isReplayToken()) {
            return getTokenReplayResult().fitness();
        }
        if (conformanceMode.isReplay()) {
            return getReplayFitnessLikePm4py();
        }
        Map<String, Object> info = getReplayResult().getInfo();
        return MetricUtils.toDouble(info.get(PNRepResult.TRACEFITNESS), 0.0);
    }

    public synchronized double getPrecision() throws Exception {
        if (conformanceMode.isAlignment()) {
            return getAlignment().getPrecision();
        }
        if (conformanceMode.isReplayToken()) {
            return getTokenReplayPrecisionResult().precision();
        }
        return getReplayPrecision();
    }

    public synchronized double getGeneralisation() throws Exception {
        if (conformanceMode.isAlignment()) {
            return getAlignment().getGeneralization();
        }
        if (conformanceMode.isReplayToken()) {
            return getTokenReplayGeneralisation();
        }
        return getReplayGeneralisation();
    }

    public synchronized TokenReplayResult getTokenReplayResult() {
        if (tokenReplayResult != null) {
            return tokenReplayResult;
        }
        TokenReplayComputation computation = new TokenReplayComputation(
            log, net, initialMarking, finalMarkings, getClassifier(), getMapping(), timing,
            getCompiledReplayNet(), getTokenReplayEngine()
        );
        tokenReplayResult = computation.compute();
        return tokenReplayResult;
    }

    public synchronized TokenReplayPrecisionResult getTokenReplayPrecisionResult() {
        if (tokenReplayPrecisionResult != null) {
            return tokenReplayPrecisionResult;
        }
        TokenReplayPrecisionComputation computation = new TokenReplayPrecisionComputation(
            log,
            getTokenReplayEngine(),
            timing
        );
        tokenReplayPrecisionResult = computation.compute();
        return tokenReplayPrecisionResult;
    }

    private synchronized TokenReplayEngine getTokenReplayEngine() {
        if (tokenReplayEngine == null) {
            tokenReplayEngine = new TokenReplayEngine(
                net,
                initialMarking,
                finalMarking,
                getClassifier(),
                getMapping(),
                getCompiledReplayNet()
            );
        }
        return tokenReplayEngine;
    }

    private CompiledReplayNet getCompiledReplayNet() {
        if (compiledReplayNet == null) {
            compiledReplayNet = precomputedOrder != null
                ? new CompiledReplayNet(net, precomputedOrder)
                : new CompiledReplayNet(net, initialMarking, finalMarkings);
        }
        return compiledReplayNet;
    }

    public synchronized AlignmentPrecGenRes getAlignment() throws Exception {
        if (alignment != null) {
            return alignment;
        }
        long alignmentStartNs = TimingTrace.nowNs();

        AlignmentPrecGen alignmentPrecGen = new AlignmentPrecGen();
        alignment = alignmentPrecGen.measureConformanceAssumingCorrectAlignment(
            context,
            getMapping(),
            getReplayResult(),
            net,
            initialMarking,
            false
        );
        if (timing != null) {
            timing.markFromStart("alignment_ms", alignmentStartNs);
        }
        return alignment;
    }

    private synchronized double getReplayPrecision() throws Exception {
        if (replayPrecision != null) {
            return replayPrecision.doubleValue();
        }
        long replayPrecisionStartNs = TimingTrace.nowNs();

        ETCResults results = new ETCResults();
        ETCAlgorithm.exec(context, log, net, initialMarking, getMapping(), results);
        replayPrecision = Double.valueOf(results.getEtcp());

        if (timing != null) {
            timing.markFromStart("replay_precision_ms", replayPrecisionStartNs);
        }
        return replayPrecision.doubleValue();
    }

    private synchronized double getReplayGeneralisation() throws Exception {
        if (replayGeneralisation != null) {
            return replayGeneralisation.doubleValue();
        }
        long replayGeneralisationStartNs = TimingTrace.nowNs();

        Map<Transition, Integer> transitionActivations = new HashMap<Transition, Integer>();
        PNRepResult result = getReplayResult();
        for (SyncReplayResult replay : result) {
            List<Object> nodes = replay.getNodeInstance();
            List<StepTypes> stepTypes = replay.getStepTypes();
            if (nodes == null || stepTypes == null) {
                continue;
            }
            int multiplicity = replay.getTraceIndex() == null ? 1 : Math.max(1, replay.getTraceIndex().size());
            int limit = Math.min(nodes.size(), stepTypes.size());
            for (int i = 0; i < limit; i++) {
                StepTypes stepType = stepTypes.get(i);
                if (stepType == StepTypes.L) {
                    continue;
                }
                Object node = nodes.get(i);
                if (!(node instanceof Transition)) {
                    continue;
                }
                Transition transition = (Transition) node;
                Integer current = transitionActivations.get(transition);
                int updated = (current == null ? 0 : current.intValue()) + multiplicity;
                transitionActivations.put(transition, Integer.valueOf(updated));
            }
        }

        int transitionCount = net.getTransitions().size();
        if (transitionCount <= 0) {
            replayGeneralisation = Double.valueOf(1.0);
        } else {
            double penalty = stableActivationPenalty(transitionActivations);
            double value = 1.0 - (penalty / (double) transitionCount);
            replayGeneralisation = Double.valueOf(value);
        }

        if (timing != null) {
            timing.markFromStart("replay_generalisation_ms", replayGeneralisationStartNs);
        }
        return replayGeneralisation.doubleValue();
    }

    private synchronized double getTokenReplayGeneralisation() {
        if (replayGeneralisation != null) {
            return replayGeneralisation.doubleValue();
        }

        Map<Transition, Integer> transitionActivations = getTokenReplayResult().transitionActivations();
        int transitionCount = net.getTransitions().size();
        if (transitionCount <= 0) {
            replayGeneralisation = Double.valueOf(1.0);
        } else {
            double penalty = stableActivationPenalty(transitionActivations);
            double value = 1.0 - (penalty / (double) transitionCount);
            replayGeneralisation = Double.valueOf(value);
        }

        return replayGeneralisation.doubleValue();
    }

    private double stableActivationPenalty(Map<Transition, Integer> activations) {
        // Even automorphic nodes can exchange firing counts. Sum the multiset
        // in numeric order so floating-point rounding cannot follow UUID order.
        List<Integer> counts = new ArrayList<Integer>();
        for (Transition transition : net.getTransitions()) {
            com.minersweeper.javaservice.evaluation.ExecutionChecks.check();
            Integer count = activations.get(transition);
            counts.add(count == null ? 0 : count);
        }
        Collections.sort(counts);
        double penalty = 0.0;
        for (int count : counts) penalty += count <= 0 ? 1.0 : 1.0 / Math.sqrt((double) count);
        return penalty;
    }

    private synchronized double getReplayFitnessLikePm4py() throws Exception {
        Map<String, Object> info = getReplayResult().getInfo();
        double moveLogFitness = MetricUtils.toDouble(info.get(PNRepResult.MOVELOGFITNESS), Double.NaN);
        double moveModelFitness = MetricUtils.toDouble(info.get(PNRepResult.MOVEMODELFITNESS), Double.NaN);

        if (!Double.isNaN(moveLogFitness) && !Double.isNaN(moveModelFitness)) {
            // Legacy pm4py token fitness combines two complementary ratios.
            return (moveLogFitness + moveModelFitness) / 2.0;
        }
        if (!Double.isNaN(moveLogFitness)) {
            return moveLogFitness;
        }
        if (!Double.isNaN(moveModelFitness)) {
            return moveModelFitness;
        }
        return MetricUtils.toDouble(info.get(PNRepResult.TRACEFITNESS), 0.0);
    }

    private XEventClassifier getClassifier() {
        if (classifier == null) {
            classifier = new XEventNameClassifier();
        }
        return classifier;
    }

    private XEventClasses getEventClasses() {
        if (eventClasses == null) {
            if (conformanceMode.isReplayToken()) {
                eventClasses = LogReplayStatistics.forLog(log, getClassifier()).eventClasses;
            } else {
                synchronized (log) {
                    XLogInfo logInfo = XLogInfoFactory.createLogInfo(log, getClassifier());
                    eventClasses = logInfo.getEventClasses();
                }
            }
        }
        return eventClasses;
    }

    private XEventClass getDummyEventClass() {
        if (dummyEventClass == null) {
            dummyEventClass = new XEventClass("DUMMY", getEventClasses().size() + 1);
        }
        return dummyEventClass;
    }
}
