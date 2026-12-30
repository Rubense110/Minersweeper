package com.minersweeper.javaservice.evaluation.quality;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import com.minersweeper.javaservice.evaluation.reproducibility.CanonicalNetOrder;
import com.minersweeper.javaservice.evaluation.quality.ReachabilitySupport.*;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.processmining.models.graphbased.directed.petrinet.Petrinet;
import org.processmining.models.graphbased.directed.petrinet.PetrinetEdge;
import org.processmining.models.graphbased.directed.petrinet.PetrinetNode;
import org.processmining.models.graphbased.directed.petrinet.elements.Place;
import org.processmining.models.graphbased.directed.petrinet.elements.Transition;
import org.processmining.models.semantics.petrinet.Marking;

/** Bounded, unrepaired reachability diagnostics on the original discovered net. */
public final class ModelQualityAnalyzer {
    private static final int DEFAULT_MAX_STATES = 5000;
    private static final int DEFAULT_MAX_TOKENS_PER_PLACE = 10;
    // Scientific results are bounded by logical work, independent of CPU/GC load.
    private static final long DEFAULT_MAX_NANOS = 0L;

    private final int maxStates;
    private final int maxTokensPerPlace;
    private final long maxNanos;

    public ModelQualityAnalyzer() {
        this(DEFAULT_MAX_STATES, DEFAULT_MAX_TOKENS_PER_PLACE, DEFAULT_MAX_NANOS);
    }

    public ModelQualityAnalyzer(int maxStates, int maxTokensPerPlace, long maxNanos) {
        if (maxStates < 1 || maxTokensPerPlace < 1 || maxNanos < 0) {
            throw new IllegalArgumentException("State/token limits must be positive; deadline must be nonnegative");
        }
        this.maxStates = maxStates;
        this.maxTokensPerPlace = maxTokensPerPlace;
        this.maxNanos = maxNanos;
    }

    public static final class Result {
        public final List<String> defects;
        public final boolean multipleComponents;
        public final boolean inconclusive;
        public final int exploredStates;
        public String modelSemanticHash;
        public CanonicalNetOrder canonicalOrder;

        Result(List<String> defects, boolean multipleComponents, boolean inconclusive, int exploredStates) {
            this.defects = Collections.unmodifiableList(new ArrayList<String>(defects));
            this.multipleComponents = multipleComponents;
            this.inconclusive = inconclusive;
            this.exploredStates = exploredStates;
        }

        public List<String> violations() {
            LinkedHashSet<String> reasons = new LinkedHashSet<String>(defects);
            if (multipleComponents) reasons.add("MULTIPLE_COMPONENTS");
            if (inconclusive) reasons.add("QUALITY_CHECK_INCONCLUSIVE");
            return Collections.unmodifiableList(new ArrayList<String>(reasons));
        }
    }

    // IDs follow BFS insertion order, so the state array is also the queue.
    // Hash slots store ID + 1 to leave zero available for empty slots.
    private static final class StateGraph {
        int[][] states = new int[16][];
        int[] slots = new int[32];
        int[] starts = new int[17];
        int[] targets = new int[32];
        int size, edges;

        private int slot(int[] tokens) {
            int hash = Arrays.hashCode(tokens);
            int index = (hash ^ (hash >>> 16)) & (slots.length - 1);
            while (slots[index] != 0 && !Arrays.equals(states[slots[index] - 1], tokens)) {
                index = (index + 1) & (slots.length - 1);
            }
            return index;
        }

        int find(int[] tokens) {
            return slots[slot(tokens)] - 1;
        }

        int add(int[] tokens) {
            if (size == states.length) {
                states = Arrays.copyOf(states, size * 2);
                starts = Arrays.copyOf(starts, size * 2 + 1);
                slots = new int[size * 4];
                for (int i = 0; i < size; i++) slots[slot(states[i])] = i + 1;
            }
            slots[slot(tokens)] = size + 1;
            states[size] = tokens;
            return size++;
        }

        void edge(int target, boolean visible) {
            if (edges == targets.length) targets = Arrays.copyOf(targets, edges * 2);
            // Complement invisible targets, including state zero.
            targets[edges++] = visible ? target : ~target;
        }

        int target(int edge) {
            int value = targets[edge];
            return value < 0 ? ~value : value;
        }
    }

    public Result analyze(Petrinet net, Marking initial, List<Marking> finals) {
        Budget budget = new Budget(maxNanos);
        CanonicalNetOrder order = null;
        try (ExecutionChecks.Deadline ignored = maxNanos == 0L ? null : ExecutionChecks.within(maxNanos)) {
            if (net == null || initial == null || finals == null) throw new IllegalArgumentException("Net and markings required");
            order = new CanonicalNetOrder(net, initial, finals);
            Result result = analyzeBounded(net, initial, finals, budget, order);
            result.canonicalOrder = order;
            result.modelSemanticHash = order.semanticHash();
            return result;
        } catch (Inconclusive | ArithmeticException limit) {
            Result result = new Result(Collections.<String>emptyList(), budget.multipleComponents, true, budget.states);
            if (order != null) {
                result.canonicalOrder = order;
                result.modelSemanticHash = order.semanticHash();
            }
            return result;
        }
    }

    private Result analyzeBounded(Petrinet net, Marking initial, List<Marking> finals, Budget budget, CanonicalNetOrder order) {
        budget.check();
        if (net == null || initial == null || finals == null) {
            throw new IllegalArgumentException("Net and markings are required");
        }

        List<Place> places = order.places();
        List<Transition> transitions = order.transitions();
        Map<Place, Integer> placeIndex = new HashMap<Place, Integer>();
        for (int index = 0; index < places.size(); index++) {
            budget.check();
            placeIndex.put(places.get(index), Integer.valueOf(index));
        }
        boolean multipleComponents = hasMultipleComponents(net, places, transitions, budget);
        budget.multipleComponents = multipleComponents;
        LinkedHashSet<String> defects = new LinkedHashSet<String>();
        int visibleCount = 0;
        for (Transition transition : transitions) { budget.check(); if (!transition.isInvisible()) visibleCount++; }
        if (visibleCount == 0) defects.add("NO_VISIBLE_TRANSITIONS");
        if (finals.size() != 1) {
            defects.add("MULTIPLE_FINAL_MARKINGS");
        } else if (finals.get(0) != null && finals.get(0).baseSet().size() > 1) {
            defects.add("MULTI_PLACE_FINAL_MARKING");
        }
        if (!defects.isEmpty()) return new Result(new ArrayList<String>(defects), multipleComponents, false, 0);

        int[] start = markingVector(initial, places, placeIndex, budget);
        int[] fin = markingVector(finals.get(0), places, placeIndex, budget);
        if (exceedsTokenLimit(start, budget) || exceedsTokenLimit(fin, budget)) {
            return new Result(Collections.<String>emptyList(), multipleComponents, true, 0);
        }
        SparseNet topology = new SparseNet(net, places, transitions, budget);

        StateGraph graph = new StateGraph();
        graph.add(start);
        budget.states = graph.size;
        boolean[] fired = new boolean[transitions.size()];
        boolean limitExceeded = false;
        int[] next = new int[start.length];
        for (int source = 0; source < graph.size; source++) {
            budget.check();
            int[] state = graph.states[source];
            for (int t = 0; t < transitions.size(); t++) {
                budget.check();
                if (!topology.enabled(t, state)) continue;
                fired[t] = true;
                topology.fireInto(t, state, next);
                if (exceedsTokenLimit(next, budget)) {
                    limitExceeded = true;
                    continue;
                }
                // Logical charges stay identical even when storage is reused.
                budget.reserve(96L);
                int target = graph.find(next);
                if (target < 0) {
                    if (graph.size >= maxStates) throw new Inconclusive();
                    target = graph.add(next);
                    next = new int[start.length];
                    budget.states = graph.size;
                }
                graph.edge(target, !transitions.get(t).isInvisible());
            }
            graph.starts[source + 1] = graph.edges;
        }

        if (limitExceeded) {
            return new Result(Collections.<String>emptyList(), multipleComponents, true, graph.size);
        }
        int finalId = graph.find(fin);
        if (finalId < 0) defects.add("FINAL_NOT_REACHABLE");
        boolean[] canReachFinal = reverseReachability(graph, finalId, defects, budget);
        boolean visibleCompletion = false;
        for (int source = 0; source < graph.size; source++) {
            budget.check();
            for (int e = graph.starts[source]; e < graph.starts[source + 1]; e++) {
                budget.check();
                int target = graph.targets[e];
                if (target >= 0 && canReachFinal[target]) visibleCompletion = true;
            }
        }
        if (!visibleCompletion) defects.add("NO_NONTRIVIAL_COMPLETION");
        for (int t = 0; t < transitions.size(); t++) {
            budget.check();
            if (!fired[t]) {
                Transition transition = transitions.get(t);
                defects.add(transition.isInvisible() ? "DEAD_INVISIBLE_TRANSITION" : "DEAD_VISIBLE_TRANSITION");
            }
        }
        return new Result(new ArrayList<String>(defects), multipleComponents, false, graph.size);
    }

    private static boolean[] reverseReachability(StateGraph graph, int finalId,
        Set<String> defects, Budget budget) {
        int[] offsets = new int[graph.size + 1];
        for (int e = 0; e < graph.edges; e++) offsets[graph.target(e) + 1]++;
        for (int i = 0; i < graph.size; i++) {
            budget.check();
            offsets[i + 1] += offsets[i];
        }
        int[] queue = Arrays.copyOf(offsets, graph.size);
        int[] predecessors = new int[graph.edges];
        for (int source = 0; source < graph.size; source++) {
            budget.check();
            for (int e = graph.starts[source]; e < graph.starts[source + 1]; e++) {
                budget.reserve(8L);
                predecessors[queue[graph.target(e)]++] = source;
            }
        }
        boolean[] reached = new boolean[graph.size];
        int tail = 0;
        if (finalId >= 0) {
            reached[finalId] = true;
            queue[tail++] = finalId;
        }
        for (int head = 0; head < tail; head++) {
            budget.check();
            int target = queue[head];
            for (int i = offsets[target]; i < offsets[target + 1]; i++) {
                budget.check();
                int source = predecessors[i];
                if (!reached[source]) {
                    reached[source] = true;
                    queue[tail++] = source;
                }
            }
        }
        if (tail != graph.size) defects.add("NO_OPTION_TO_COMPLETE");
        return reached;
    }

    private int[] markingVector(Marking marking, List<Place> places, Map<Place, Integer> placeIndex, Budget budget) {
        if (marking == null) throw new IllegalArgumentException("Final marking is required");
        int[] tokens = new int[places.size()];
        for (Place place : marking.baseSet()) {
            budget.check();
            Integer index = placeIndex.get(place);
            if (index == null) throw new IllegalArgumentException("Marking contains a foreign place");
            tokens[index.intValue()] = marking.occurrences(place).intValue();
        }
        return tokens;
    }

    private boolean exceedsTokenLimit(int[] tokens, Budget budget) {
        for (int count : tokens) { budget.check(); if (count > maxTokensPerPlace || count < 0) return true; }
        return false;
    }

    private static boolean hasMultipleComponents(Petrinet net, List<Place> places, List<Transition> transitions, Budget budget) {
        Set<PetrinetNode> all = new LinkedHashSet<PetrinetNode>();
        all.addAll(places);
        all.addAll(transitions);
        if (all.isEmpty()) return false;
        Set<PetrinetNode> visited = new HashSet<PetrinetNode>();
        ArrayDeque<PetrinetNode> queue = new ArrayDeque<PetrinetNode>();
        queue.add(all.iterator().next());
        while (!queue.isEmpty()) {
            budget.check();
            PetrinetNode node = queue.removeFirst();
            if (!visited.add(node)) continue;
            for (PetrinetEdge<? extends PetrinetNode, ? extends PetrinetNode> edge : net.getInEdges(node)) {
                budget.check();
                queue.add(edge.getSource());
            }
            for (PetrinetEdge<? extends PetrinetNode, ? extends PetrinetNode> edge : net.getOutEdges(node)) {
                budget.check();
                queue.add(edge.getTarget());
            }
        }
        return visited.size() != all.size();
    }
}
