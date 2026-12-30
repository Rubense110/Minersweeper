package com.minersweeper.javaservice.evaluation.conformance;

import com.minersweeper.javaservice.evaluation.ExecutionChecks;
import com.minersweeper.javaservice.evaluation.reproducibility.CanonicalNetOrder;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.processmining.models.graphbased.directed.petrinet.Petrinet;
import org.processmining.models.graphbased.directed.petrinet.PetrinetEdge;
import org.processmining.models.graphbased.directed.petrinet.PetrinetNode;
import org.processmining.models.graphbased.directed.petrinet.elements.Arc;
import org.processmining.models.graphbased.directed.petrinet.elements.Place;
import org.processmining.models.graphbased.directed.petrinet.elements.Transition;
import org.processmining.models.semantics.petrinet.Marking;

/** Net topology compiled once and shared by fitness/final-marking/precision engines. */
public final class CompiledReplayNet {
    final List<Transition> transitions;
    final CanonicalNetOrder order;
    final Map<Transition, List<Arc>> inputs = new HashMap<Transition, List<Arc>>();
    final Map<Transition, List<Arc>> outputs = new HashMap<Transition, List<Arc>>();
    final Map<Transition, List<Place>> targets = new HashMap<Transition, List<Place>>();
    final Map<Place, List<Transition>> hiddenSuccessors = new HashMap<Place, List<Transition>>();
    final Map<Place, Integer> placeIndexes = new HashMap<Place, Integer>();

    // Primitive compiled topology for zero-boxing int[] marking replay.
    final int numPlaces;
    final int numTransitions;
    final Place[] placeArray;
    final Transition[] transitionArray;
    final boolean[] invisible;
    final int[][] inPlaces;
    final int[][] inWeights;
    final int[][] outPlaces;
    final int[][] outWeights;
    final long[] consumedTokens;
    final long[] producedTokens;
    final int[][] hiddenSuccessorIds;
    final int[] placesWithHiddenSuccessors;
    final Integer[] hiddenSourceKeys;
    final int[][] targetPlaceIds;
    final String[] transitionRankStrings;

    public CompiledReplayNet(Petrinet net) {
        this(net, new CanonicalNetOrder(net, null, Collections.<Marking>emptyList()));
    }

    public CompiledReplayNet(Petrinet net, Marking initial, List<Marking> finals) {
        this(net, new CanonicalNetOrder(net, initial, finals));
    }

    public CompiledReplayNet(Petrinet net, CanonicalNetOrder order) {
        this.order = order;
        List<Place> orderedPlaces = order.places();
        List<Transition> orderedTransitions = order.transitions();
        this.transitions = Collections.unmodifiableList(orderedTransitions);
        this.numPlaces = orderedPlaces.size();
        this.numTransitions = orderedTransitions.size();
        this.placeArray = orderedPlaces.toArray(new Place[numPlaces]);
        this.transitionArray = orderedTransitions.toArray(new Transition[numTransitions]);
        this.invisible = new boolean[numTransitions];
        this.transitionRankStrings = new String[numTransitions];

        Map<Transition, Integer> transitionIndexes = new HashMap<Transition, Integer>(numTransitions * 2 + 1);
        for (int i = 0; i < numTransitions; i++) {
            Transition t = transitionArray[i];
            transitionIndexes.put(t, Integer.valueOf(i));
            invisible[i] = t.isInvisible();
            transitionRankStrings[i] = Integer.toString(order.index(t));
        }

        for (int i = 0; i < numPlaces; i++) {
            placeIndexes.put(placeArray[i], Integer.valueOf(i));
        }

        hiddenSourceKeys = new Integer[numPlaces];
        int[] sources = new int[numPlaces];
        int sourceCount = 0;
        this.hiddenSuccessorIds = new int[numPlaces][];
        for (int p = 0; p < numPlaces; p++) {
            ExecutionChecks.check();
            Place place = placeArray[p];
            List<Transition> hidden = new ArrayList<Transition>();
            for (PetrinetEdge<? extends PetrinetNode, ? extends PetrinetNode> edge : net.getOutEdges(place)) {
                ExecutionChecks.check();
                if (edge.getTarget() instanceof Transition && ((Transition) edge.getTarget()).isInvisible()) {
                    hidden.add((Transition) edge.getTarget());
                }
            }
            Collections.sort(hidden, order.<Transition>comparator());
            hiddenSuccessors.put(place, Collections.unmodifiableList(hidden));
            int[] ids = new int[hidden.size()];
            for (int i = 0; i < ids.length; i++) {
                ids[i] = transitionIndexes.get(hidden.get(i)).intValue();
            }
            hiddenSuccessorIds[p] = ids;
            if (ids.length != 0) {
                sources[sourceCount++] = p;
                hiddenSourceKeys[p] = p;
            }
        }
        placesWithHiddenSuccessors = java.util.Arrays.copyOf(sources, sourceCount);

        this.inPlaces = new int[numTransitions][];
        this.inWeights = new int[numTransitions][];
        this.outPlaces = new int[numTransitions][];
        this.outWeights = new int[numTransitions][];
        this.consumedTokens = new long[numTransitions];
        this.producedTokens = new long[numTransitions];
        this.targetPlaceIds = new int[numTransitions][];

        for (int tIdx = 0; tIdx < numTransitions; tIdx++) {
            ExecutionChecks.check();
            Transition transition = transitionArray[tIdx];
            List<Arc> in = new ArrayList<Arc>();
            List<Arc> out = new ArrayList<Arc>();
            List<Place> places = new ArrayList<Place>();
            for (PetrinetEdge<? extends PetrinetNode, ? extends PetrinetNode> edge : net.getInEdges(transition)) {
                if (edge instanceof Arc && edge.getSource() instanceof Place) {
                    in.add((Arc) edge);
                }
            }
            for (PetrinetEdge<? extends PetrinetNode, ? extends PetrinetNode> edge : net.getOutEdges(transition)) {
                if (edge instanceof Arc && edge.getTarget() instanceof Place) {
                    out.add((Arc) edge);
                    places.add((Place) edge.getTarget());
                }
            }
            Collections.sort(places, order.<Place>comparator());
            Collections.sort(in, java.util.Comparator.comparingInt(a -> order.index(a.getSource())));
            Collections.sort(out, java.util.Comparator.comparingInt(a -> order.index(a.getTarget())));
            inputs.put(transition, Collections.unmodifiableList(in));
            outputs.put(transition, Collections.unmodifiableList(out));
            targets.put(transition, Collections.unmodifiableList(places));

            int[] ip = new int[in.size()];
            int[] iw = new int[in.size()];
            long cSum = 0L;
            for (int i = 0; i < ip.length; i++) {
                Arc arc = in.get(i);
                ip[i] = placeIndexes.get((Place) arc.getSource()).intValue();
                iw[i] = arc.getWeight();
                cSum += iw[i];
            }
            inPlaces[tIdx] = ip;
            inWeights[tIdx] = iw;
            consumedTokens[tIdx] = cSum;

            int[] op = new int[out.size()];
            int[] ow = new int[out.size()];
            long pSum = 0L;
            for (int i = 0; i < op.length; i++) {
                Arc arc = out.get(i);
                op[i] = placeIndexes.get((Place) arc.getTarget()).intValue();
                ow[i] = arc.getWeight();
                pSum += ow[i];
            }
            outPlaces[tIdx] = op;
            outWeights[tIdx] = ow;
            producedTokens[tIdx] = pSum;

            int[] tp = new int[places.size()];
            for (int i = 0; i < tp.length; i++) {
                tp[i] = placeIndexes.get(places.get(i)).intValue();
            }
            targetPlaceIds[tIdx] = tp;
        }
    }

    int[] toMarkingArray(Marking marking) {
        int[] vec = new int[numPlaces];
        if (marking != null) {
            for (Place place : marking.baseSet()) {
                Integer idx = placeIndexes.get(place);
                if (idx != null) {
                    vec[idx.intValue()] = marking.occurrences(place).intValue();
                }
            }
        }
        return vec;
    }

    Marking toMarking(int[] vec) {
        Marking marking = new Marking();
        for (int p = 0; p < numPlaces; p++) {
            int count = vec[p];
            if (count > 0) {
                marking.add(placeArray[p], Integer.valueOf(count));
            }
        }
        return marking;
    }
}
