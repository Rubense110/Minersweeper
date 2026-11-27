package com.minersweeper.javaservice.evaluation.discovery.miners;

import com.minersweeper.javaservice.evaluation.conformance.BoundedPrefixReplay;
import com.minersweeper.javaservice.evaluation.conformance.LogReplayStatistics;
import com.minersweeper.javaservice.evaluation.conformance.TokenReplayEngine;
import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import com.minersweeper.javaservice.evaluation.reproducibility.CanonicalNetOrder;
import com.minersweeper.javaservice.evaluation.quality.ReachabilitySupport.*;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.deckfour.xes.classification.XEventClass;
import org.deckfour.xes.classification.XEventClasses;
import org.deckfour.xes.classification.XEventNameClassifier;
import org.deckfour.xes.model.XLog;
import org.processmining.models.graphbased.directed.petrinet.Petrinet;
import org.processmining.models.graphbased.directed.petrinet.PetrinetEdge;
import org.processmining.models.graphbased.directed.petrinet.PetrinetNode;
import org.processmining.models.graphbased.directed.petrinet.elements.Arc;
import org.processmining.models.graphbased.directed.petrinet.elements.Place;
import org.processmining.models.graphbased.directed.petrinet.elements.Transition;
import org.processmining.models.semantics.petrinet.Marking;
import org.processmining.plugins.connectionfactories.logpetrinet.TransEvClassMapping;

/** Assigns accepting semantics without changing the Petri net returned by ProM. */
final class HeuristicsFinalMarkingPolicy {
    private static final int MAX_STATES = 5000;
    private static final int MAX_TOKENS_PER_PLACE = 3;
    private final long maxPrefixWork;

    HeuristicsFinalMarkingPolicy() { this(4_000_000L); }
    HeuristicsFinalMarkingPolicy(long maxPrefixWork) {
        if (maxPrefixWork < 1L) throw new IllegalArgumentException("Prefix work must be positive");
        this.maxPrefixWork = maxPrefixWork;
    }

    static final class Result {
        final List<Marking> finalMarkings;
        final String source;

        Result(List<Marking> finalMarkings, String source) {
            this.finalMarkings = finalMarkings;
            this.source = source;
        }
    }

    Result choose(Petrinet net, Marking initial, XLog log) {
        SearchResult search = searchTerminalMarkings(net, initial);
        if (search.complete && !search.terminals.isEmpty()) {
            return new Result(search.terminals, "reachable_terminal");
        }
        Marking replayed;
        try {
            replayed = bestReachablePrefix(net, initial, log);
        } catch (ExecutionChecks.WorkLimitExceeded limit) {
            // Initial marking is always reachable; never invent an accepting state.
            replayed = copy(initial);
        }
        return new Result(Collections.singletonList(replayed), "replayed_prefix_fallback");
    }

    private SearchResult searchTerminalMarkings(Petrinet net, Marking initial) {
        Budget budget = new Budget(0L);
        try { return searchTerminalMarkings(net, initial, budget); }
        catch (Inconclusive | ArithmeticException limit) {
            return new SearchResult(false, Collections.<Marking>emptyList());
        }
    }

    private SearchResult searchTerminalMarkings(Petrinet net, Marking initial, Budget budget) {
        budget.check();
        final CanonicalNetOrder order = new CanonicalNetOrder(net, initial, Collections.<Marking>emptyList());
        List<Place> places = order.places();
        List<Transition> transitions = order.transitions();
        Map<Place, Integer> indexes = new LinkedHashMap<Place, Integer>();
        for (int i = 0; i < places.size(); i++) { budget.check(); indexes.put(places.get(i), Integer.valueOf(i)); }
        int[] start = new int[places.size()];
        for (Place place : initial.baseSet()) {
            budget.check();
            Integer index = indexes.get(place);
            if (index == null) return new SearchResult(false, Collections.<Marking>emptyList());
            start[index.intValue()] = initial.occurrences(place).intValue();
        }
        SparseNet topology = new SparseNet(net, places, transitions, budget);
        boolean[] sink = new boolean[places.size()];
        for (int i = 0; i < places.size(); i++) { budget.check(); sink[i] = net.getOutEdges(places.get(i)).isEmpty(); }

        ArrayDeque<int[]> queue = new ArrayDeque<int[]>();
        Map<StateKey, int[]> seen = new LinkedHashMap<StateKey, int[]>();
        queue.add(start);
        seen.put(new StateKey(start), start);
        List<Marking> terminals = new ArrayList<Marking>();

        while (!queue.isEmpty()) {
            budget.check();
            if (seen.size() > MAX_STATES)
                return new SearchResult(false, Collections.<Marking>emptyList());
            int[] state = queue.removeFirst();
            boolean enabledAny = false;
            for (int transition = 0; transition < transitions.size(); transition++) {
                budget.check();
                if (!topology.enabled(transition, state)) continue;
                enabledAny = true;
                int[] next = topology.fire(transition, state);
                boolean withinLimit = true;
                for (int count : next) { budget.check(); if (count > MAX_TOKENS_PER_PLACE) withinLimit = false; }
                if (!withinLimit) return new SearchResult(false, Collections.<Marking>emptyList());
                StateKey key = new StateKey(next);
                if (!seen.containsKey(key)) {
                    if (seen.size() >= MAX_STATES) throw new Inconclusive();
                    budget.reserve(96L); seen.put(key, next); queue.add(next);
                }
            }
            if (!enabledAny && onlySinkTokens(state, sink)) terminals.add(toMarking(state, places));
        }
        Collections.sort(terminals, new Comparator<Marking>() {
            @Override public int compare(Marking left, Marking right) {
                budget.check();
                return order.markingKey(left).compareTo(order.markingKey(right));
            }
        });
        return new SearchResult(true, terminals);
    }

    private boolean onlySinkTokens(int[] state, boolean[] sink) {
        for (int i = 0; i < state.length; i++) if (state[i] > 0 && !sink[i]) return false;
        return true;
    }

    private Marking toMarking(int[] state, List<Place> places) {
        Marking marking = new Marking();
        for (int i = 0; i < state.length; i++) if (state[i] > 0) marking.add(places.get(i), state[i]);
        return marking;
    }

    private Marking bestReachablePrefix(Petrinet net, Marking initial, XLog log) {
        if (log == null || log.isEmpty()) return copy(initial);
        XEventNameClassifier classifier = new XEventNameClassifier();
        LogReplayStatistics statistics = LogReplayStatistics.forLog(log, classifier);
        XEventClasses classes = statistics.eventClasses();
        XEventClass dummy = new XEventClass("DUMMY", classes.size() + 1);
        TransEvClassMapping mapping = new TransEvClassMapping(classifier, dummy);
        for (Transition transition : net.getTransitions()) {
            ExecutionChecks.check();
            XEventClass eventClass = classes.getByIdentity(transition.getLabel());
            if (eventClass == null) eventClass = classes.getByIdentity(transition.getLabel() + "+complete");
            mapping.put(transition, eventClass == null ? dummy : eventClass);
        }
        BoundedPrefixReplay engine = new BoundedPrefixReplay(net, initial, mapping);
        CanonicalNetOrder order = new CanonicalNetOrder(net, initial, Collections.<Marking>emptyList());
        // Prepare cached log statistics before counting replay work: cache hits
        // and concurrent first users must not consume different logical budgets.
        Map<List<String>, Integer> variants = statistics.variants();
        try (ExecutionChecks.Work work = ExecutionChecks.withinWork(maxPrefixWork)) {
            Map<String, Candidate> candidates = new LinkedHashMap<String, Candidate>();
            for (Map.Entry<List<String>, Integer> variant : variants.entrySet()) {
                ExecutionChecks.check();
                TokenReplayEngine.TraceReplay replay = engine.replay(variant.getKey());
                Marking marking = replay.marking();
                String key = order.markingKey(marking);
                Candidate candidate = candidates.get(key);
                if (candidate == null) {
                    candidate = new Candidate(copy(marking));
                    candidates.put(key, candidate);
                }
                if (replay.fit()) candidate.completed += variant.getValue().intValue();
                candidate.frequency += variant.getValue().intValue();
            }
            Candidate best = null;
            for (Candidate candidate : candidates.values()) {
                ExecutionChecks.check();
                if (best == null || candidate.completed > best.completed
                    || (candidate.completed == best.completed && candidate.frequency > best.frequency)
                    || (candidate.completed == best.completed && candidate.frequency == best.frequency
                        && order.markingKey(candidate.marking).compareTo(order.markingKey(best.marking)) < 0)) best = candidate;
            }
            return best == null ? copy(initial) : best.marking;
        }
    }

    private static Marking copy(Marking original) {
        Marking copy = new Marking();
        for (Place place : original.baseSet()) copy.add(place, original.occurrences(place).intValue());
        return copy;
    }

    private static final class SearchResult {
        final boolean complete;
        final List<Marking> terminals;
        SearchResult(boolean complete, List<Marking> terminals) {
            this.complete = complete;
            this.terminals = terminals;
        }
    }

    private static final class Candidate {
        final Marking marking;
        int completed;
        int frequency;
        Candidate(Marking marking) { this.marking = marking; }
    }
}
