package com.minersweeper.javaservice.evaluation.conformance;

import com.minersweeper.javaservice.app.logging.TimingTrace;
import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import org.deckfour.xes.classification.XEventClassifier;
import org.deckfour.xes.model.XLog;
import org.processmining.models.graphbased.directed.petrinet.Petrinet;
import org.processmining.models.graphbased.directed.petrinet.elements.Transition;
import org.processmining.models.semantics.petrinet.Marking;
import org.processmining.plugins.connectionfactories.logpetrinet.TransEvClassMapping;

public class TokenReplayComputation {
    private final XLog log;
    private final TokenReplayEngine engine;
    private final List<TokenReplayEngine> finalEngines;
    private final TimingTrace timing;

    private TokenReplayResult result;

    public TokenReplayComputation(
        XLog log,
        Petrinet net,
        Marking initialMarking,
        Marking finalMarking,
        XEventClassifier classifier,
        TransEvClassMapping mapping,
        TimingTrace timing
    ) {
        this(log, new TokenReplayEngine(net, initialMarking, finalMarking, classifier, mapping), timing);
    }

    public TokenReplayComputation(XLog log, TokenReplayEngine engine, TimingTrace timing) {
        this.log = log;
        this.engine = engine;
        this.finalEngines = Collections.singletonList(engine);
        this.timing = timing;
    }

    public TokenReplayComputation(
        XLog log,
        Petrinet net,
        Marking initialMarking,
        List<Marking> finalMarkings,
        XEventClassifier classifier,
        TransEvClassMapping mapping,
        TimingTrace timing
    ) {
        this(log, net, initialMarking, finalMarkings, classifier, mapping, timing,
            new CompiledReplayNet(net, initialMarking, finalMarkings));
    }

    public TokenReplayComputation(XLog log, Petrinet net, Marking initialMarking,
        List<Marking> finalMarkings, XEventClassifier classifier, TransEvClassMapping mapping,
        TimingTrace timing, CompiledReplayNet compiled) {
        this(log, net, initialMarking, finalMarkings, classifier, mapping, timing, compiled, null);
    }

    TokenReplayComputation(XLog log, Petrinet net, Marking initialMarking,
        List<Marking> finalMarkings, XEventClassifier classifier, TransEvClassMapping mapping,
        TimingTrace timing, CompiledReplayNet compiled, TokenReplayEngine firstFinalEngine) {
        if (finalMarkings == null || finalMarkings.isEmpty()) {
            throw new IllegalArgumentException("at least one final marking is required");
        }
        this.log = log;
        this.finalEngines = new ArrayList<TokenReplayEngine>();
        List<Marking> orderedFinals = new ArrayList<Marking>(finalMarkings);
        Collections.sort(orderedFinals, java.util.Comparator.comparing(compiled.order::markingKey));
        for (Marking fin : orderedFinals) {
            this.finalEngines.add(firstFinalEngine != null && fin == finalMarkings.get(0)
                ? firstFinalEngine : new TokenReplayEngine(net, initialMarking, fin, classifier, mapping, compiled));
        }
        this.engine = firstFinalEngine == null ? this.finalEngines.get(0) : firstFinalEngine;
        this.timing = timing;
    }

    public synchronized TokenReplayResult compute() {
        if (result != null) {
            return result;
        }
        long tokenReplayStartNs = TimingTrace.nowNs();

        // Custom engines can override the public variant source.
        boolean indexed = engine.getClass() == TokenReplayEngine.class;
        LogReplayStatistics statistics = indexed ? engine.statistics(log) : null;
        int[][] candidates = indexed ? engine.candidates(statistics) : null;
        Iterator<Map.Entry<List<String>, Integer>> custom = indexed ? null
            : engine.variantsByActivitySequence(log).entrySet().iterator();
        TokenReplayEngine.IntTraceReplay[] buffers = new TokenReplayEngine.IntTraceReplay[finalEngines.size()];
        for (int i = 0; i < buffers.length; i++) buffers[i] = finalEngines.get(i).fitnessBuffer();
        CompiledReplayNet compiled = engine.compiled;
        int numTransitions = compiled.numTransitions;
        int[] totalActivations = new int[numTransitions];
        TokenReplayEngine.Counts totals = new TokenReplayEngine.Counts();
        long fitTraces = 0L;

        for (int variant = 0; indexed ? variant < statistics.variantCounts.length : custom.hasNext(); variant++) {
            ExecutionChecks.check();
            TokenReplayEngine.IntTraceReplay traceReplay;
            int multiplicity;
            if (indexed) {
                traceReplay = bestReplayInt(statistics.variantActivityIds[variant], candidates, buffers);
                multiplicity = statistics.variantCounts[variant];
            } else {
                Map.Entry<List<String>, Integer> entry = custom.next();
                traceReplay = engine.replayFitnessTraceInt(entry.getKey());
                multiplicity = entry.getValue();
            }
            totals.add(traceReplay.counts, multiplicity);
            if (traceReplay.fit) {
                fitTraces += multiplicity;
            }
            int[] traceActs = traceReplay.activations;
            if (traceActs != null) {
                for (int t = 0; t < numTransitions; t++) {
                    int count = traceActs[t];
                    if (count > 0) {
                        totalActivations[t] += count * multiplicity;
                    }
                }
            }
        }

        Map<Transition, Integer> activations = new LinkedHashMap<Transition, Integer>();
        for (int t = 0; t < numTransitions; t++) {
            if (totalActivations[t] > 0) {
                activations.put(compiled.transitionArray[t], Integer.valueOf(totalActivations[t]));
            }
        }

        result = new TokenReplayResult(
            totals.missing,
            totals.consumed,
            totals.remaining,
            totals.produced,
            log == null ? 0L : (long) log.size(),
            fitTraces,
            activations
        );
        if (timing != null) {
            timing.markFromStart("token_replay_ms", tokenReplayStartNs);
        }
        return result;
    }

    private TokenReplayEngine.IntTraceReplay bestReplayInt(int[] activities, int[][] candidates,
        TokenReplayEngine.IntTraceReplay[] buffers) {
        TokenReplayEngine.IntTraceReplay best = null;
        long bestPenalty = Long.MAX_VALUE;
        for (int i = 0, n = finalEngines.size(); i < n; i++) {
            TokenReplayEngine.IntTraceReplay candidate = buffers[i];
            finalEngines.get(i).replayFitnessInto(candidate, null, activities, candidates);
            long penalty = candidate.counts.missing + candidate.counts.remaining;
            if (best == null || penalty < bestPenalty
                || (penalty == bestPenalty && candidate.fit && !best.fit)) {
                best = candidate;
                bestPenalty = penalty;
            }
        }
        return best;
    }
}
