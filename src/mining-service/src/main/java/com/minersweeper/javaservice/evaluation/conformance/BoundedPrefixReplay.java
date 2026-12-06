package com.minersweeper.javaservice.evaluation.conformance;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import java.util.Iterator;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.deckfour.xes.classification.XEventClass;
import org.processmining.models.graphbased.directed.petrinet.Petrinet;
import org.processmining.models.graphbased.directed.petrinet.elements.Arc;
import org.processmining.models.graphbased.directed.petrinet.elements.Place;
import org.processmining.models.graphbased.directed.petrinet.elements.Transition;
import org.processmining.models.semantics.petrinet.Marking;
import org.processmining.plugins.connectionfactories.logpetrinet.TransEvClassMapping;

import com.minersweeper.javaservice.evaluation.conformance.TokenReplayEngine.Counts;
import com.minersweeper.javaservice.evaluation.conformance.TokenReplayEngine.TraceReplay;

/**
 * Prefix replay used to choose Heuristics final markings. The placement of
 * work checks, including checks on cached paths, is part of the work budget
 * that determines whether discovery falls back to the initial marking.
 */
public final class BoundedPrefixReplay {
    private static final int MAX_HIDDEN_RECURSION_DEPTH = 2;
    private static final long MAX_CACHE_BYTES = 4L * 1024L * 1024L;

    private final Marking initialMarking;
    private final TransEvClassMapping mapping;
    private final CompiledReplayNet compiled;
    private final Map<Place, Map<Place, HiddenPathNode>> hiddenTrees =
        new LinkedHashMap<Place, Map<Place, HiddenPathNode>>(16, 0.75f, true);
    private long hiddenTreeBytes;
    private Map<String, List<Transition>> visibleTransitionsByActivity;

    public BoundedPrefixReplay(Petrinet net, Marking initialMarking, TransEvClassMapping mapping) {
        this.initialMarking = initialMarking == null ? new Marking() : initialMarking;
        this.mapping = mapping;
        this.compiled = new CompiledReplayNet(net, this.initialMarking, Collections.singletonList(this.initialMarking));
    }

    public TraceReplay replay(List<String> activities) {
        ExecutionChecks.check();
        Marking marking = copyMarking(initialMarking);
        Counts counts = new Counts();
        Map<Transition, Integer> activations = new LinkedHashMap<Transition, Integer>();
        for (String activity : activities) {
            ExecutionChecks.check();
            List<Transition> candidates = transitionsForActivity(activity);
            if (candidates.isEmpty()) {
                counts.missing += 1L;
                return new TraceReplay(marking, counts, activations, false);
            }
            Transition transition = chooseTransition(candidates, marking);
            if (!isEnabled(transition, marking)) {
                HiddenReplay hidden = applyHiddenTransitions(transition, marking, new LinkedHashSet<Transition>(), 0);
                marking = hidden.marking;
                counts.add(hidden.counts, 1);
                mergeActivations(activations, hidden.activations, 1);
            }
            if (!isEnabled(transition, marking)) {
                return new TraceReplay(marking, counts, activations, false);
            }
            fire(transition, marking, counts, activations);
        }
        return new TraceReplay(marking, counts, activations, true);
    }

    private Transition chooseTransition(List<Transition> candidates, Marking marking) {
        for (Transition candidate : candidates) {
            ExecutionChecks.check();
            if (isEnabled(candidate, marking)) {
                return candidate;
            }
        }
        Transition best = candidates.get(0);
        int bestDistance = Integer.MAX_VALUE;
        for (Transition candidate : candidates) {
            ExecutionChecks.check();
            int distance = hiddenDistanceToEnable(candidate, marking);
            if (distance < bestDistance) {
                best = candidate;
                bestDistance = distance;
            }
        }
        return best;
    }

    private HiddenReplay applyHiddenTransitions(
        Transition target,
        Marking sourceMarking,
        Set<Transition> visitedTransitions,
        int recursionDepth
    ) {
        Marking marking = copyMarking(sourceMarking);
        Counts counts = new Counts();
        Map<Transition, Integer> activations = new LinkedHashMap<Transition, Integer>();
        if (recursionDepth >= MAX_HIDDEN_RECURSION_DEPTH || visitedTransitions.contains(target)) {
            return new HiddenReplay(marking, counts, activations);
        }
        visitedTransitions.add(target);

        boolean changed;
        do {
            changed = false;
            List<List<Transition>> paths = hiddenPathsToMissingPlaces(target, marking);
            for (List<Transition> path : paths) {
                ExecutionChecks.check();
                for (Transition hidden : path) {
                    ExecutionChecks.check();
                    if (hidden == target || visitedTransitions.contains(hidden)) {
                        continue;
                    }
                    if (!isEnabled(hidden, marking)) {
                        HiddenReplay nested = applyHiddenTransitions(
                            hidden,
                            marking,
                            visitedTransitions,
                            recursionDepth + 1
                        );
                        marking = nested.marking;
                        counts.add(nested.counts, 1);
                        mergeActivations(activations, nested.activations, 1);
                    }
                    if (isEnabled(hidden, marking)) {
                        fire(hidden, marking, counts, activations);
                        visitedTransitions.add(hidden);
                        changed = true;
                    }
                    if (isEnabled(target, marking)) {
                        return new HiddenReplay(marking, counts, activations);
                    }
                }
            }
        } while (changed && !isEnabled(target, marking));

        return new HiddenReplay(marking, counts, activations);
    }

    private List<List<Transition>> hiddenPathsToMissingPlaces(Transition target, Marking marking) {
        List<List<Transition>> paths = new ArrayList<List<Transition>>();
        Collection<Place> markedPlaces = marking.baseSet();
        List<Place> missingPlaces = missingInputPlaces(target, marking);

        for (Place from : sortedPlaces(markedPlaces)) {
            ExecutionChecks.check();
            Map<Place, HiddenPathNode> fromPaths = hiddenPathsFrom(from);
            for (Place to : sortedPlaces(missingPlaces)) {
                ExecutionChecks.check();
                List<Transition> path = materializePath(fromPaths.get(to));
                if (path != null && !path.isEmpty()) {
                    paths.add(path);
                }
            }
        }
        Collections.sort(paths, new TransitionPathComparator());
        return paths;
    }

    private int hiddenDistanceToEnable(Transition transition, Marking marking) {
        if (isEnabled(transition, marking)) {
            return 0;
        }
        int best = Integer.MAX_VALUE;
        for (List<Transition> path : hiddenPathsToMissingPlaces(transition, marking)) {
            ExecutionChecks.check();
            best = Math.min(best, path.size());
        }
        return best;
    }

    private Map<Place, HiddenPathNode> hiddenPathsFrom(Place source) {
        Map<Place, HiddenPathNode> cached = hiddenTrees.get(source);
        if (cached != null) return cached;
        Map<Place, HiddenPathNode> paths = new LinkedHashMap<Place, HiddenPathNode>();
        ArrayDeque<HiddenPathNode> queue = new ArrayDeque<HiddenPathNode>();
        Set<Place> visited = new HashSet<Place>();
        queue.add(new HiddenPathNode(source, null, null));
        visited.add(source);
        while (!queue.isEmpty()) {
            ExecutionChecks.check();
            HiddenPathNode state = queue.removeFirst();
            for (Transition hidden : compiled.hiddenSuccessors.get(state.place)) {
                ExecutionChecks.check();
                for (Place target : compiled.targets.get(hidden)) {
                    ExecutionChecks.check();
                    if (!visited.add(target)) continue;
                    HiddenPathNode next = new HiddenPathNode(target, state, hidden);
                    paths.put(target, next);
                    queue.addLast(next);
                }
            }
        }
        long bytes = 128L + 112L * paths.size();
        if (bytes <= MAX_CACHE_BYTES) {
            while (!hiddenTrees.isEmpty() && hiddenTreeBytes + bytes > MAX_CACHE_BYTES) {
                ExecutionChecks.check();
                Iterator<Map<Place, HiddenPathNode>> it = hiddenTrees.values().iterator();
                hiddenTreeBytes -= 128L + 112L * it.next().size(); it.remove();
            }
            hiddenTrees.put(source, paths); hiddenTreeBytes += bytes;
        }
        return paths;
    }

    private List<Transition> materializePath(HiddenPathNode node) {
        if (node == null) return null;
        List<Transition> path = new ArrayList<Transition>(node.depth);
        for (HiddenPathNode current = node; current.transition != null; current = current.parent) {
            ExecutionChecks.check(); path.add(current.transition);
        }
        Collections.reverse(path);
        return path;
    }

    private boolean isEnabled(Transition transition, Marking marking) {
        for (Arc arc : inputArcs(transition)) {
            ExecutionChecks.check();
            Place place = (Place) arc.getSource();
            if (marking.occurrences(place).intValue() < arc.getWeight()) {
                return false;
            }
        }
        return true;
    }

    private void fire(
        Transition transition,
        Marking marking,
        Counts counts,
        Map<Transition, Integer> activations
    ) {
        long consumed = consumedTokens(transition);
        long produced = producedTokens(transition);
        for (Arc arc : inputArcs(transition)) {
            ExecutionChecks.check();
            marking.add((Place) arc.getSource(), Integer.valueOf(-arc.getWeight()));
        }
        for (Arc arc : outputArcs(transition)) {
            ExecutionChecks.check();
            marking.add((Place) arc.getTarget(), Integer.valueOf(arc.getWeight()));
        }
        counts.consumed += consumed;
        counts.produced += produced;
        TokenReplayEngine.addActivation(activations, transition, 1);
    }

    private long consumedTokens(Transition transition) {
        long consumed = 0L;
        for (Arc arc : inputArcs(transition)) {
            ExecutionChecks.check();
            consumed += arc.getWeight();
        }
        return consumed;
    }

    private long producedTokens(Transition transition) {
        long produced = 0L;
        for (Arc arc : outputArcs(transition)) {
            ExecutionChecks.check();
            produced += arc.getWeight();
        }
        return produced;
    }

    private List<Arc> inputArcs(Transition transition) { return compiled.inputs.get(transition); }
    private List<Arc> outputArcs(Transition transition) { return compiled.outputs.get(transition); }

    private List<Place> missingInputPlaces(Transition transition, Marking marking) {
        List<Place> places = new ArrayList<Place>();
        for (Arc arc : inputArcs(transition)) {
            ExecutionChecks.check();
            Place place = (Place) arc.getSource();
            if (marking.occurrences(place).intValue() < arc.getWeight()) {
                places.add(place);
            }
        }
        return places;
    }

    private List<Transition> transitionsForActivity(String activity) {
        List<Transition> transitions = visibleTransitionsByActivity().get(activity);
        return transitions == null ? Collections.<Transition>emptyList() : transitions;
    }

    private Map<String, List<Transition>> visibleTransitionsByActivity() {
        if (visibleTransitionsByActivity != null) {
            return visibleTransitionsByActivity;
        }
        visibleTransitionsByActivity = new LinkedHashMap<String, List<Transition>>();
        for (Transition transition : compiled.transitions) {
            ExecutionChecks.check();
            if (transition.isInvisible()) {
                continue;
            }
            String activity = resolveActivity(transition);
            addTransitionForActivity(activity, transition);
            if (activity.endsWith("+complete")) {
                addTransitionForActivity(activity.substring(0, activity.length() - "+complete".length()), transition);
            }
        }
        return visibleTransitionsByActivity;
    }

    private String resolveActivity(Transition transition) {
        XEventClass eventClass = mapping.get(transition);
        String activity = eventClass == null ? transition.getLabel() : eventClass.getId();
        if (activity == null || "DUMMY".equals(activity)) {
            activity = transition.getLabel();
        }
        return activity;
    }

    private void addTransitionForActivity(String activity, Transition transition) {
        List<Transition> transitions = visibleTransitionsByActivity.get(activity);
        if (transitions == null) {
            transitions = new ArrayList<Transition>();
            visibleTransitionsByActivity.put(activity, transitions);
        }
        transitions.add(transition);
    }

    private Marking copyMarking(Marking source) {
        Marking copy = new Marking();
        if (source != null) {
            copy.addAll(source);
        }
        return copy;
    }

    private List<Place> sortedPlaces(Collection<Place> places) {
        List<Place> sorted = new ArrayList<Place>(places);
        Collections.sort(sorted, compiled.order.comparator());
        return sorted;
    }

    private void mergeActivations(
        Map<Transition, Integer> target,
        Map<Transition, Integer> source,
        int multiplicity
    ) {
        for (Map.Entry<Transition, Integer> entry : source.entrySet()) {
            ExecutionChecks.check();
            TokenReplayEngine.addActivation(target, entry.getKey(), entry.getValue().intValue() * multiplicity);
        }
    }

    private static class HiddenReplay {
        final Marking marking;
        final Counts counts;
        final Map<Transition, Integer> activations;

        HiddenReplay(Marking marking, Counts counts, Map<Transition, Integer> activations) {
            this.marking = marking;
            this.counts = counts;
            this.activations = activations;
        }
    }

    private static class HiddenPathNode {
        final Place place;
        final HiddenPathNode parent;
        final Transition transition;
        final int depth;
        HiddenPathNode(Place place, HiddenPathNode parent, Transition transition) {
            this.place = place; this.parent = parent; this.transition = transition;
            depth = parent == null ? 0 : parent.depth + 1;
        }
    }

    private class TransitionPathComparator implements java.util.Comparator<List<Transition>> {
        public int compare(List<Transition> left, List<Transition> right) {
            int sizeComparison = left.size() - right.size();
            if (sizeComparison != 0) {
                return sizeComparison;
            }
            return pathKey(left).compareTo(pathKey(right));
        }

        private String pathKey(List<Transition> path) {
            StringBuilder builder = new StringBuilder();
            for (Transition transition : path) {
                ExecutionChecks.check();
                if (builder.length() > 0) {
                    builder.append('|');
                }
                builder.append(compiled.order.index(transition));
            }
            return builder.toString();
        }
    }
}
