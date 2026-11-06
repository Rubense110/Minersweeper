package com.minersweeper.javaservice.evaluation.conformance;

import java.util.HashSet;
import java.util.Set;
import org.processmining.models.graphbased.directed.petrinet.Petrinet;
import org.processmining.models.graphbased.directed.petrinet.elements.Place;
import org.processmining.models.graphbased.directed.petrinet.elements.Transition;

/** Structural formulas shared by the catalog, independent of replay/alignment. */
final class StructuralMetrics {
    private StructuralMetrics() {}

    /** Distinct visible activity labels; duplicate transitions and invisible routing do not add activities. */
    static double activities(Petrinet net) {
        Set<String> labels = new HashSet<String>();
        for (Transition transition : net.getTransitions()) {
            if (!transition.isInvisible()) labels.add(transition.getLabel());
        }
        return labels.size();
    }

    static double cyclomaticComplexity(Petrinet net) {
        double arcs = net.getEdges().size();
        double places = net.getPlaces().size();
        double transitions = net.getTransitions().size();
        return arcs - (places + transitions) + 2.0;
    }

    static double ratio(Petrinet net) {
        double places = net.getPlaces().size();
        double transitions = net.getTransitions().size();
        return transitions <= 0.0 ? 0.0 : places / transitions;
    }

    static double controlFlowComplexity(Petrinet net) {
        int complexity = 0;
        for (Place place : net.getPlaces()) {
            int outDegree = net.getOutEdges(place).size();
            if (outDegree > 1) complexity += outDegree;
        }
        for (Transition transition : net.getTransitions()) {
            if (net.getOutEdges(transition).size() > 1) complexity += 1;
        }
        return complexity;
    }

    static double branches(Petrinet net, boolean incoming) {
        int count = 0;
        for (Place place : net.getPlaces()) {
            if ((incoming ? net.getInEdges(place) : net.getOutEdges(place)).size() > 1) count++;
        }
        for (Transition transition : net.getTransitions()) {
            if ((incoming ? net.getInEdges(transition) : net.getOutEdges(transition)).size() > 1) count++;
        }
        return count;
    }

    static double simplicity(Petrinet net) {
        double totalArcDegree = 0.0;
        int nodeCount = 0;
        // Retain the original double accumulation order (places, then transitions).
        for (Place place : net.getPlaces()) {
            totalArcDegree += net.getInEdges(place).size() + net.getOutEdges(place).size();
            nodeCount++;
        }
        for (Transition transition : net.getTransitions()) {
            totalArcDegree += net.getInEdges(transition).size() + net.getOutEdges(transition).size();
            nodeCount++;
        }
        double meanArcDegree = nodeCount == 0 ? 0.0 : totalArcDegree / nodeCount;
        return 1.0 / (1.0 + Math.max(meanArcDegree - 2.0, 0.0));
    }
}
